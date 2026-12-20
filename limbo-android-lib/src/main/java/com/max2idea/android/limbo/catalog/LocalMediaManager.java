/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.system.Os;
import android.system.StructStatVfs;

import com.max2idea.android.limbo.security.PathSecurity;

import org.json.JSONException;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Local installation-media lifecycle manager wrapping {@link LocalMediaStore}.
 *
 * <p>Strictly separated from VM writable disk storage ({@code QemuImgManager} /
 * {@code VmProfileStore}). Provides:
 * <ul>
 *   <li>Verified media reuse across multiple VM profiles without re-downloading.</li>
 *   <li>Per-record VM usage locks blocking deletion of media currently in use.</li>
 *   <li>Path-contained safe deletion of unused media inside {@code mediaRootDir}.</li>
 *   <li>Missing / size-mismatched / corrupted file reconciliation.</li>
 *   <li>Android 11+ SAF / SD-card destination support via {@link SafAccessFacade}
 *       without copying multi-GB ISOs unnecessarily.</li>
 * </ul>
 */
public class LocalMediaManager {

    /**
     * Injectable abstraction over Android SAF APIs so SAF edge cases (revoked permissions,
     * disconnected SD cards, write failures) are unit-testable without an emulator.
     */
    public interface SafAccessFacade {
        void takePersistableTreePermission(String treeUriString) throws SecurityException;

        boolean hasPersistedReadWritePermission(String treeUriString);

        boolean isTreeAccessible(String treeUriString);

        long getAvailableBytes(String treeUriString);

        /** Creates or opens a target document inside the persisted SAF tree and returns its URI. */
        String createTargetDocument(String treeUriString, String mimeType, String safeFileName) throws IOException;

        OutputStream openOutputStream(String documentUriString) throws IOException;
    }

    public static final class SafResult {
        public final boolean ok;
        public final String documentUri;
        public final String message;

        private SafResult(boolean ok, String documentUri, String message) {
            this.ok = ok;
            this.documentUri = documentUri == null ? "" : documentUri;
            this.message = message == null ? "" : message;
        }

        public static SafResult ok(String documentUri) {
            return new SafResult(true, documentUri, "OK");
        }

        public static SafResult fail(String message) {
            return new SafResult(false, "", message);
        }
    }

    public static final class DeleteResult {
        public final boolean deleted;
        public final String reason;

        private DeleteResult(boolean deleted, String reason) {
            this.deleted = deleted;
            this.reason = reason;
        }

        public static DeleteResult ok() {
            return new DeleteResult(true, "Deleted unused media");
        }

        public static DeleteResult refused(String reason) {
            return new DeleteResult(false, reason);
        }
    }

    public static final class ReconciliationReport {
        public final int totalChecked;
        public final int markedMissing;
        public final int markedCorrupted;
        public final int verifiedOk;

        public ReconciliationReport(int totalChecked, int markedMissing, int markedCorrupted, int verifiedOk) {
            this.totalChecked = totalChecked;
            this.markedMissing = markedMissing;
            this.markedCorrupted = markedCorrupted;
            this.verifiedOk = verifiedOk;
        }
    }

    private final LocalMediaStore store;
    private final SafAccessFacade safFacade;
    /** recordId -> set of vmIds currently referencing this installation media. */
    private final Map<String, Set<String>> activeUsageByRecord = new HashMap<>();

    public LocalMediaManager(LocalMediaStore store) {
        this(store, null);
    }

    public LocalMediaManager(LocalMediaStore store, SafAccessFacade safFacade) {
        if (store == null) {
            throw new IllegalArgumentException("store must not be null");
        }
        this.store = store;
        this.safFacade = safFacade;
    }

    public LocalMediaStore getStore() {
        return store;
    }

    /**
     * Marks a media record as actively in use by a VM/installer so it cannot be deleted.
     */
    public synchronized void acquireUsage(String recordId, String vmId) {
        if (recordId == null || recordId.trim().isEmpty() || vmId == null || vmId.trim().isEmpty()) {
            throw new IllegalArgumentException("recordId and vmId must not be empty");
        }
        String safeVm = PathSecurity.sanitizeVmId(vmId);
        activeUsageByRecord.computeIfAbsent(recordId, k -> new HashSet<>()).add(safeVm);
    }

    public synchronized void releaseUsage(String recordId, String vmId) {
        Set<String> users = activeUsageByRecord.get(recordId);
        if (users == null) {
            return;
        }
        users.remove(PathSecurity.sanitizeVmId(vmId));
        if (users.isEmpty()) {
            activeUsageByRecord.remove(recordId);
        }
    }

    public synchronized boolean isInUse(String recordId) {
        Set<String> users = activeUsageByRecord.get(recordId);
        return users != null && !users.isEmpty();
    }

    public synchronized Set<String> getActiveUsers(String recordId) {
        Set<String> users = activeUsageByRecord.get(recordId);
        return users == null ? Collections.emptySet() : Collections.unmodifiableSet(new HashSet<>(users));
    }

    /**
     * Finds and validates reusable verified installation media for a VM profile.
     * Optionally re-computes the SHA-256 checksum on disk to guarantee zero tampering.
     */
    public synchronized LocalMediaStore.LocalMediaRecord findOrValidateReusableMedia(
            String osId,
            String version,
            OsCatalogModels.CpuArch arch,
            OsCatalogModels.MediaType mediaType,
            String expectedSha256,
            boolean rehashOnDisk) {
        LocalMediaStore.LocalMediaRecord candidate =
                store.findReusableVerifiedMedia(osId, version, arch, mediaType, expectedSha256);
        if (candidate == null) {
            return null;
        }
        if (candidate.storageType == LocalMediaStore.StorageType.APP_PRIVATE_FILE) {
            File file = new File(candidate.localFilePath);
            if (!file.isFile()) {
                updateRecordState(candidate, LocalMediaStore.DownloadState.MISSING, "");
                return null;
            }
            if (candidate.expectedTotalBytes > 0 && file.length() != candidate.expectedTotalBytes) {
                updateRecordState(candidate, LocalMediaStore.DownloadState.CORRUPTED, "");
                return null;
            }
            if (rehashOnDisk) {
                MediaIntegrityVerifier.ChecksumVerificationResult res =
                        MediaIntegrityVerifier.verifyFileChecksums(file, candidate.verifiedSha256, "", null);
                if (!res.verified) {
                    updateRecordState(candidate, LocalMediaStore.DownloadState.CORRUPTED, "");
                    return null;
                }
            }
        } else if (safFacade != null) {
            if (!safFacade.hasPersistedReadWritePermission(candidate.safDocumentUri)
                    || !safFacade.isTreeAccessible(candidate.safDocumentUri)) {
                updateRecordState(candidate, LocalMediaStore.DownloadState.MISSING, "");
                return null;
            }
        }
        return candidate;
    }

    /**
     * Safely deletes an unused installation media file contained within {@code mediaRootDir}.
     * Refuses deletion if the record is in use by any VM, or if the path escapes {@code mediaRootDir}.
     */
    public synchronized DeleteResult deleteUnusedMedia(String recordId) {
        LocalMediaStore.LocalMediaRecord rec = store.getRecord(recordId);
        if (rec == null) {
            return DeleteResult.refused("Unknown media recordId: " + recordId);
        }
        if (isInUse(recordId)) {
            return DeleteResult.refused("Media is currently in use by VM(s): " + getActiveUsers(recordId));
        }
        if (rec.storageType == LocalMediaStore.StorageType.APP_PRIVATE_FILE && !rec.localFilePath.isEmpty()) {
            try {
                File target = new File(rec.localFilePath).getCanonicalFile();
                File root = store.getMediaRootDir().getCanonicalFile();
                String prefix = root.getPath().endsWith(File.separator) ? root.getPath() : root.getPath() + File.separator;
                if (!target.getPath().startsWith(prefix)) {
                    return DeleteResult.refused("Refusing to delete file outside media root directory");
                }
                if (target.exists() && !target.delete()) {
                    return DeleteResult.refused("Failed deleting file on disk: " + target.getName());
                }
            } catch (IOException ex) {
                return DeleteResult.refused("Path verification failed: " + ex.getMessage());
            }
        }
        updateRecordState(rec, LocalMediaStore.DownloadState.NOT_DOWNLOADED, "");
        return DeleteResult.ok();
    }

    /**
     * Reconciles all tracked records against disk/SAF availability and declared file sizes.
     */
    public synchronized ReconciliationReport reconcileAll() {
        List<LocalMediaStore.LocalMediaRecord> all = store.getAllRecords();
        int missing = 0;
        int corrupted = 0;
        int ok = 0;
        for (LocalMediaStore.LocalMediaRecord rec : all) {
            if (rec.state != LocalMediaStore.DownloadState.VERIFIED_READY
                    && rec.state != LocalMediaStore.DownloadState.DOWNLOADED_UNVERIFIED) {
                continue;
            }
            if (rec.storageType == LocalMediaStore.StorageType.APP_PRIVATE_FILE) {
                File f = new File(rec.localFilePath);
                if (!f.isFile()) {
                    updateRecordState(rec, LocalMediaStore.DownloadState.MISSING, "");
                    missing++;
                } else if (rec.expectedTotalBytes > 0 && f.length() != rec.expectedTotalBytes) {
                    updateRecordState(rec, LocalMediaStore.DownloadState.CORRUPTED, "");
                    corrupted++;
                } else {
                    ok++;
                }
            } else {
                if (rec.safDocumentUri.isEmpty()) {
                    updateRecordState(rec, LocalMediaStore.DownloadState.MISSING, "");
                    missing++;
                } else if (safFacade != null && !safFacade.isTreeAccessible(rec.safDocumentUri)) {
                    updateRecordState(rec, LocalMediaStore.DownloadState.MISSING, "");
                    missing++;
                } else {
                    ok++;
                }
            }
        }
        return new ReconciliationReport(all.size(), missing, corrupted, ok);
    }

    /**
     * Validates a user-selected Android 11+ SAF / SD-card destination tree and checks available space.
     * Never copies existing large ISO files into internal storage.
     */
    public SafResult prepareSafDestination(String treeUriString, String rawFileName, long requiredBytes) {
        if (safFacade == null) {
            return SafResult.fail("SAF storage backend not configured");
        }
        if (treeUriString == null || !treeUriString.trim().startsWith("content://")) {
            return SafResult.fail("Invalid SAF tree URI");
        }
        String tree = treeUriString.trim();
        if (!safFacade.hasPersistedReadWritePermission(tree)) {
            return SafResult.fail("Persisted SAF read/write permission was revoked or not granted");
        }
        if (!safFacade.isTreeAccessible(tree)) {
            return SafResult.fail("Selected SD-card or SAF location is currently unavailable/disconnected");
        }
        long avail = safFacade.getAvailableBytes(tree);
        if (requiredBytes > 0 && avail >= 0 && requiredBytes > avail) {
            return SafResult.fail("Insufficient free space on SAF destination: need "
                    + requiredBytes + " bytes, available " + avail + " bytes");
        }
        String safeName;
        try {
            safeName = OfficialSourcePolicy.sanitizeMediaFilename(rawFileName);
        } catch (SecurityException ex) {
            return SafResult.fail("Unsafe destination filename: " + ex.getMessage());
        }
        try {
            String docUri = safFacade.createTargetDocument(tree, "application/octet-stream", safeName);
            if (docUri == null || docUri.trim().isEmpty()) {
                return SafResult.fail("SAF provider failed to create destination document");
            }
            return SafResult.ok(docUri.trim());
        } catch (IOException ex) {
            return SafResult.fail("SAF write initialization failed: " + ex.getMessage());
        }
    }

    private void updateRecordState(LocalMediaStore.LocalMediaRecord src,
                                   LocalMediaStore.DownloadState newState,
                                   String verifiedSha256) {
        LocalMediaStore.LocalMediaRecord updated = new LocalMediaStore.LocalMediaRecord(
                src.recordId, src.osId, src.version, src.architecture, src.mediaType,
                src.fileName, src.storageType,
                newState == LocalMediaStore.DownloadState.NOT_DOWNLOADED ? "" : src.localFilePath,
                src.safDocumentUri, src.partialFilePath,
                newState == LocalMediaStore.DownloadState.NOT_DOWNLOADED ? 0L : src.bytesDownloaded,
                src.expectedTotalBytes, src.supportsRangeRequests, src.eTag, src.lastModified,
                src.sourceUrl, src.expectedSha256, src.expectedSha512, verifiedSha256,
                newState, src.signatureState, System.currentTimeMillis()
        );
        store.putRecord(updated);
        try {
            store.save();
        } catch (IOException | JSONException ignore) {
        }
    }

    /**
     * Default Android 11+ SAF implementation using {@link android.content.ContentResolver}
     * and {@link DocumentsContract}.
     */
    public static final class AndroidSafAccessFacade implements SafAccessFacade {
        private final Context context;

        public AndroidSafAccessFacade(Context context) {
            this.context = context.getApplicationContext();
        }

        @Override
        public void takePersistableTreePermission(String treeUriString) throws SecurityException {
            Uri uri = Uri.parse(treeUriString);
            int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            context.getContentResolver().takePersistableUriPermission(uri, flags);
        }

        @Override
        public boolean hasPersistedReadWritePermission(String treeUriString) {
            List<UriPermission> perms = context.getContentResolver().getPersistedUriPermissions();
            for (UriPermission p : perms) {
                if (p.getUri().toString().equals(treeUriString)
                        && p.isReadPermission() && p.isWritePermission()) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean isTreeAccessible(String treeUriString) {
            try {
                Uri tree = Uri.parse(treeUriString);
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(
                        tree, DocumentsContract.getTreeDocumentId(tree));
                try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(doc, "r")) {
                    return pfd != null;
                }
            } catch (Exception ex) {
                return false;
            }
        }

        @Override
        public long getAvailableBytes(String treeUriString) {
            try {
                Uri tree = Uri.parse(treeUriString);
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(
                        tree, DocumentsContract.getTreeDocumentId(tree));
                try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(doc, "r")) {
                    if (pfd != null) {
                        StructStatVfs stat = Os.fstatvfs(pfd.getFileDescriptor());
                        return stat.f_bavail * stat.f_bsize;
                    }
                }
            } catch (Exception ignore) {
            }
            return -1L;
        }

        @Override
        public String createTargetDocument(String treeUriString, String mimeType, String safeFileName) throws IOException {
            try {
                Uri tree = Uri.parse(treeUriString);
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(
                        tree, DocumentsContract.getTreeDocumentId(tree));
                Uri created = DocumentsContract.createDocument(context.getContentResolver(), parent, mimeType, safeFileName);
                return created == null ? "" : created.toString();
            } catch (Exception ex) {
                throw new IOException("Failed creating SAF document: " + ex.getMessage(), ex);
            }
        }

        @Override
        public OutputStream openOutputStream(String documentUriString) throws IOException {
            OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(documentUriString), "w");
            if (out == null) {
                throw new IOException("ContentResolver returned null OutputStream");
            }
            return out;
        }
    }
}
