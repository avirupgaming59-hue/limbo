/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.StructStatVfs;

import com.max2idea.android.limbo.catalog.MediaIntegrityVerifier;
import com.max2idea.android.limbo.security.PathSecurity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android 11+ scoped-storage and SAF removable SD card disk-file manager.
 *
 * <p>Features:
 * <ul>
 *   <li>Persists user-selected SAF SD-card tree URIs across app restarts (via {@code saf_volumes.json}).</li>
 *   <li>Gracefully detects removed/disconnected SD cards and revoked permissions.</li>
 *   <li>Low-RAM 64 KiB streaming import/export with progress reporting, cooperative cancellation,
 *       FAT32 4 GiB-1 & free-space checks, atomic temp finalization, and SHA-256 verification.</li>
 *   <li>Safe create, rename, move, and delete operations contained strictly within allowed directories
 *       and guarded by {@link DiskLockRegistry}.</li>
 *   <li>Zero root, Shizuku, Termux, or unrelated private-app-data access.</li>
 * </ul>
 */
public class SafDiskStorageManager {

    private static final String VOLUMES_FILE = "saf_volumes.json";
    private static final int STREAM_BUF_BYTES = 64 * 1024; // Low-RAM friendly for Helio P35 / OPPO CPH2269

    public interface TransferProgressListener {
        void onProgress(long bytesTransferred, long totalBytes);
    }

    public interface SafDocumentBackend {
        void takePersistablePermission(String treeUri) throws SecurityException;

        boolean hasPersistedReadWritePermission(String treeUri);

        boolean isAccessible(String treeUri);

        long getAvailableBytes(String treeUri);

        long getDocumentSize(String documentUri);

        String createDocument(String treeUri, String mimeType, String safeFileName) throws IOException;

        InputStream openInputStream(String documentUri) throws IOException;

        OutputStream openOutputStream(String documentUri) throws IOException;

        boolean deleteDocument(String documentUri);
    }

    public static final class RegisteredSafVolume {
        public final String volumeId;
        public final String displayName;
        public final String treeUri;
        public final String filesystemHint;
        public final long addedAtMs;

        public RegisteredSafVolume(String volumeId, String displayName, String treeUri,
                                   String filesystemHint, long addedAtMs) {
            this.volumeId = PathSecurity.sanitizeVmId(volumeId);
            this.displayName = displayName == null ? this.volumeId : displayName.trim();
            this.treeUri = treeUri == null ? "" : treeUri.trim();
            this.filesystemHint = filesystemHint == null ? "unknown" : filesystemHint.toLowerCase(Locale.US);
            this.addedAtMs = addedAtMs;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("volumeId", volumeId);
            o.put("displayName", displayName);
            o.put("treeUri", treeUri);
            o.put("filesystemHint", filesystemHint);
            o.put("addedAtMs", addedAtMs);
            return o;
        }

        public static RegisteredSafVolume fromJson(JSONObject o) {
            return new RegisteredSafVolume(
                    o.optString("volumeId", "sd-volume"),
                    o.optString("displayName", "SD Card"),
                    o.optString("treeUri", ""),
                    o.optString("filesystemHint", "unknown"),
                    o.optLong("addedAtMs", 0L)
            );
        }
    }

    public static final class VolumeStatus {
        public final RegisteredSafVolume volume;
        public final boolean available;
        public final boolean permissionValid;
        public final long availableBytes;
        public final String message;

        public VolumeStatus(RegisteredSafVolume volume, boolean available,
                            boolean permissionValid, long availableBytes, String message) {
            this.volume = volume;
            this.available = available;
            this.permissionValid = permissionValid;
            this.availableBytes = availableBytes;
            this.message = message;
        }
    }

    public static final class TransferResult {
        public final boolean success;
        public final boolean cancelled;
        public final String destinationPathOrUri;
        public final long bytesTransferred;
        public final String sha256Hex;
        public final String message;

        public TransferResult(boolean success, boolean cancelled, String destinationPathOrUri,
                              long bytesTransferred, String sha256Hex, String message) {
            this.success = success;
            this.cancelled = cancelled;
            this.destinationPathOrUri = destinationPathOrUri == null ? "" : destinationPathOrUri;
            this.bytesTransferred = bytesTransferred;
            this.sha256Hex = sha256Hex == null ? "" : sha256Hex;
            this.message = message == null ? "" : message;
        }
    }

    private final File internalDiskRoot;
    private final DiskLockRegistry lockRegistry;
    private final SafDocumentBackend safBackend;
    private final List<RegisteredSafVolume> volumes = new ArrayList<>();

    public SafDiskStorageManager(File internalDiskRoot,
                                 DiskLockRegistry lockRegistry,
                                 SafDocumentBackend safBackend) {
        if (internalDiskRoot == null) throw new IllegalArgumentException("internalDiskRoot required");
        if (lockRegistry == null) throw new IllegalArgumentException("lockRegistry required");
        this.internalDiskRoot = internalDiskRoot;
        this.lockRegistry = lockRegistry;
        this.safBackend = safBackend;
        if (!internalDiskRoot.exists()) {
            //noinspection ResultOfMethodCallIgnored
            internalDiskRoot.mkdirs();
        }
        loadVolumes();
    }

    public synchronized RegisteredSafVolume registerSafDirectory(String volumeId,
                                                                 String displayName,
                                                                 String treeUri,
                                                                 String filesystemHint)
            throws IOException, JSONException {
        if (safBackend == null) {
            throw new IllegalStateException("SAF backend is not configured");
        }
        if (treeUri == null || !treeUri.trim().startsWith("content://")) {
            throw new IllegalArgumentException("Invalid SAF tree URI: " + treeUri);
        }
        String uri = treeUri.trim();
        safBackend.takePersistablePermission(uri);
        if (!safBackend.hasPersistedReadWritePermission(uri)) {
            throw new SecurityException("SAF read/write permission was not granted for: " + uri);
        }
        RegisteredSafVolume vol = new RegisteredSafVolume(
                volumeId, displayName, uri, filesystemHint, System.currentTimeMillis());
        volumes.removeIf(v -> v.volumeId.equals(vol.volumeId) || v.treeUri.equals(vol.treeUri));
        volumes.add(vol);
        saveVolumes();
        return vol;
    }

    /**
     * Checks every persisted SD card / SAF volume across app restarts and reports
     * disconnected cards or revoked permissions gracefully without throwing.
     */
    public synchronized List<VolumeStatus> checkAllSafVolumes() {
        List<VolumeStatus> out = new ArrayList<>();
        for (RegisteredSafVolume vol : volumes) {
            if (safBackend == null) {
                out.add(new VolumeStatus(vol, false, false, -1L, "SAF backend unavailable"));
                continue;
            }
            boolean perm = safBackend.hasPersistedReadWritePermission(vol.treeUri);
            if (!perm) {
                out.add(new VolumeStatus(vol, false, false, -1L,
                        "Persisted SD card permission was revoked; re-select directory."));
                continue;
            }
            boolean acc = safBackend.isAccessible(vol.treeUri);
            if (!acc) {
                out.add(new VolumeStatus(vol, false, true, -1L,
                        "SD card volume appears disconnected or unavailable."));
                continue;
            }
            long avail = safBackend.getAvailableBytes(vol.treeUri);
            out.add(new VolumeStatus(vol, true, true, avail, "Available"));
        }
        return out;
    }

    /**
     * Streams a disk image from a SAF document URI into internal app storage with progress,
     * cancellation, FAT32/free-space checks, atomic temp finalization, and SHA-256 verification.
     */
    public TransferResult importDiskFromSaf(String sourceDocumentUri,
                                            File destDir,
                                            String desiredFileName,
                                            String fsType,
                                            long freeBytes,
                                            String expectedSha256,
                                            boolean allowOverwrite,
                                            AtomicBoolean cancelFlag,
                                            TransferProgressListener listener) {
        if (safBackend == null) {
            return new TransferResult(false, false, "", 0L, "", "SAF backend not configured");
        }
        if (sourceDocumentUri == null || !sourceDocumentUri.trim().startsWith("content://")) {
            return new TransferResult(false, false, "", 0L, "", "Invalid source SAF URI");
        }
        if (!isContainedInsideRoot(destDir)) {
            return new TransferResult(false, false, "", 0L, "",
                    "Refusing to write outside isolated app disk root");
        }
        String safeName = StorageManager.sanitizeFilename(desiredFileName);
        if (safeName.toLowerCase(Locale.US).endsWith(".iso")) {
            return new TransferResult(false, false, "", 0L, "",
                    "Refusing to import .iso optical image as a writable virtual disk");
        }
        File target;
        try {
            if (!destDir.exists() && !destDir.mkdirs()) {
                return new TransferResult(false, false, "", 0L, "", "Failed creating destination directory");
            }
            target = PathSecurity.resolveContainedFile(destDir, safeName);
        } catch (IOException | SecurityException ex) {
            return new TransferResult(false, false, "", 0L, "", ex.getMessage());
        }
        if (target.exists() && !allowOverwrite) {
            return new TransferResult(false, false, "", 0L, "",
                    "Refusing to overwrite existing disk file: " + target.getName());
        }
        if (target.exists() && lockRegistry.isLocked(target)) {
            return new TransferResult(false, false, "", 0L, "",
                    "Cannot overwrite active/locked disk: " + target.getName());
        }

        long totalBytes = safBackend.getDocumentSize(sourceDocumentUri.trim());
        if (totalBytes >= 0) {
            StorageManager.FitCheckResult fit = StorageManager.checkFileFits(totalBytes, fsType, freeBytes);
            if (!fit.ok) {
                return new TransferResult(false, false, "", 0L, "", fit.reason);
            }
        }

        File partFile = new File(destDir, safeName + ".import.part");
        long copied = 0L;
        boolean completed = false;
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (InputStream rawIn = safBackend.openInputStream(sourceDocumentUri.trim());
                 DigestInputStream in = new DigestInputStream(rawIn, sha);
                 FileOutputStream out = new FileOutputStream(partFile)) {
                byte[] buf = new byte[STREAM_BUF_BYTES];
                int r;
                while ((r = in.read(buf)) != -1) {
                    if (cancelFlag != null && cancelFlag.get()) {
                        return new TransferResult(false, true, "", copied, "", "Import cancelled by user");
                    }
                    copied += r;
                    if (StorageManager.isFat32Family(fsType) && copied > StorageManager.FAT32_MAX_FILE_SIZE) {
                        return new TransferResult(false, false, "", copied, "",
                                "Import exceeded FAT32 4 GiB - 1 file size limit");
                    }
                    out.write(buf, 0, r);
                    if (listener != null) {
                        listener.onProgress(copied, totalBytes);
                    }
                }
                out.flush();
                out.getFD().sync();
            }
            if (totalBytes >= 0 && copied != totalBytes) {
                return new TransferResult(false, false, "", copied, "",
                        "Incomplete import: expected " + totalBytes + " bytes, got " + copied);
            }
            String actualSha = bytesToHex(sha.digest());
            if (expectedSha256 != null && !expectedSha256.trim().isEmpty()
                    && !MediaIntegrityVerifier.constantTimeEqualsHex(expectedSha256, actualSha)) {
                return new TransferResult(false, false, "", copied, actualSha,
                        "Imported disk SHA-256 mismatch (expected " + expectedSha256 + ")");
            }
            if (target.exists() && allowOverwrite && !target.delete()) {
                return new TransferResult(false, false, "", copied, actualSha,
                        "Could not replace existing disk file: " + target.getName());
            }
            if (!partFile.renameTo(target)) {
                return new TransferResult(false, false, "", copied, actualSha,
                        "Atomic rename failed for imported disk");
            }
            completed = true;
            return new TransferResult(true, false, target.getAbsolutePath(), copied, actualSha,
                    "Imported and SHA-256 verified");
        } catch (IOException | NoSuchAlgorithmException ex) {
            return new TransferResult(false, false, "", copied, "", "Import failed: " + ex.getMessage());
        } finally {
            if (!completed && partFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
            }
        }
    }

    /**
     * Streams a local virtual disk out to a user-selected SAF SD-card directory with progress,
     * cancellation, FAT32/free-space checks, partial cleanup on error, and SHA-256 digest return.
     */
    public TransferResult exportDiskToSaf(File sourceDisk,
                                          String targetTreeUri,
                                          String exportFileName,
                                          String filesystemHint,
                                          String ownerId,
                                          AtomicBoolean cancelFlag,
                                          TransferProgressListener listener) {
        if (safBackend == null) {
            return new TransferResult(false, false, "", 0L, "", "SAF backend not configured");
        }
        if (sourceDisk == null || !sourceDisk.isFile() || !isContainedInsideRoot(sourceDisk.getParentFile())) {
            return new TransferResult(false, false, "", 0L, "",
                    "Source disk missing or outside isolated app storage");
        }
        if (!safBackend.hasPersistedReadWritePermission(targetTreeUri)) {
            return new TransferResult(false, false, "", 0L, "",
                    "Persisted SAF read/write permission missing or revoked");
        }
        if (!safBackend.isAccessible(targetTreeUri)) {
            return new TransferResult(false, false, "", 0L, "",
                    "Selected SD card directory is disconnected or unavailable");
        }

        long srcLen = sourceDisk.length();
        long avail = safBackend.getAvailableBytes(targetTreeUri);
        StorageManager.FitCheckResult fit = StorageManager.checkFileFits(srcLen, filesystemHint, avail);
        if (!fit.ok) {
            return new TransferResult(false, false, "", 0L, "", fit.reason);
        }

        String safeName = StorageManager.sanitizeFilename(exportFileName);
        String createdDocUri = "";
        long copied = 0L;
        boolean completed = false;
        boolean locked = false;
        try {
            lockRegistry.acquire(sourceDisk, ownerId, "export", DiskLockRegistry.LockMode.READ_ONLY);
            locked = true;
            createdDocUri = safBackend.createDocument(targetTreeUri, "application/octet-stream", safeName);
            if (createdDocUri == null || createdDocUri.trim().isEmpty()) {
                return new TransferResult(false, false, "", 0L, "",
                        "SAF provider failed creating export document");
            }
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream in = new DigestInputStream(new FileInputStream(sourceDisk), sha);
                 OutputStream out = safBackend.openOutputStream(createdDocUri)) {
                byte[] buf = new byte[STREAM_BUF_BYTES];
                int r;
                while ((r = in.read(buf)) != -1) {
                    if (cancelFlag != null && cancelFlag.get()) {
                        return new TransferResult(false, true, "", copied, "", "Export cancelled by user");
                    }
                    out.write(buf, 0, r);
                    copied += r;
                    if (listener != null) {
                        listener.onProgress(copied, srcLen);
                    }
                }
                out.flush();
            }
            if (copied != srcLen) {
                return new TransferResult(false, false, "", copied, "",
                        "Incomplete export: expected " + srcLen + " bytes, wrote " + copied);
            }
            String actualSha = bytesToHex(sha.digest());
            completed = true;
            return new TransferResult(true, false, createdDocUri, copied, actualSha,
                    "Exported to SAF storage (SHA-256: " + actualSha + ")");
        } catch (IOException | IllegalStateException | NoSuchAlgorithmException ex) {
            return new TransferResult(false, false, "", copied, "", "Export failed: " + ex.getMessage());
        } finally {
            if (locked) {
                lockRegistry.release(sourceDisk, ownerId, "export");
            }
            if (!completed && createdDocUri != null && !createdDocUri.isEmpty()) {
                safBackend.deleteDocument(createdDocUri);
            }
        }
    }

    public File renameDiskFile(File sourceDisk, String newFileName, boolean allowOverwrite) throws IOException {
        ensureSafeOwnedDisk(sourceDisk);
        if (lockRegistry.isLocked(sourceDisk)) {
            throw new IllegalStateException("Cannot rename active/locked disk: " + sourceDisk.getName());
        }
        String safeNew = StorageManager.sanitizeFilename(newFileName);
        if (safeNew.toLowerCase(Locale.US).endsWith(".iso")) {
            throw new IllegalArgumentException("Cannot rename writable virtual disk to .iso");
        }
        File target = PathSecurity.resolveContainedFile(sourceDisk.getParentFile(), safeNew);
        if (target.exists() && !allowOverwrite) {
            throw new IllegalStateException("Refusing to overwrite existing file: " + target.getName());
        }
        if (target.exists() && allowOverwrite && !target.delete()) {
            throw new IOException("Failed deleting target before rename: " + target.getName());
        }
        if (!sourceDisk.renameTo(target)) {
            throw new IOException("Failed renaming disk file to " + target.getName());
        }
        return target;
    }

    public File moveDiskFile(File sourceDisk, File targetDir, boolean allowOverwrite) throws IOException {
        ensureSafeOwnedDisk(sourceDisk);
        if (!isContainedInsideRoot(targetDir)) {
            throw new SecurityException("Refusing to move disk outside isolated app disk root");
        }
        if (lockRegistry.isLocked(sourceDisk)) {
            throw new IllegalStateException("Cannot move active/locked disk: " + sourceDisk.getName());
        }
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw new IOException("Could not create destination dir: " + targetDir.getAbsolutePath());
        }
        File target = PathSecurity.resolveContainedFile(targetDir, sourceDisk.getName());
        if (target.exists() && !allowOverwrite) {
            throw new IllegalStateException("Refusing to overwrite existing file in target dir: " + target.getName());
        }
        if (sourceDisk.renameTo(target)) {
            return target;
        }
        // Fallback: streaming copy + SHA-256 verification + atomic finalization before removing source
        String srcSha = MediaIntegrityVerifier.computeFileDigest(sourceDisk, "SHA-256");
        File tmp = new File(targetDir, sourceDisk.getName() + ".move.part");
        try (FileInputStream in = new FileInputStream(sourceDisk);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[STREAM_BUF_BYTES];
            int r;
            while ((r = in.read(buf)) != -1) {
                out.write(buf, 0, r);
            }
            out.flush();
            out.getFD().sync();
        } catch (IOException ex) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw ex;
        }
        String copySha = MediaIntegrityVerifier.computeFileDigest(tmp, "SHA-256");
        if (!MediaIntegrityVerifier.constantTimeEqualsHex(srcSha, copySha)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("SHA-256 mismatch during cross-directory move; source preserved");
        }
        if (target.exists() && allowOverwrite && !target.delete()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Failed removing existing destination before move");
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed during move; source preserved");
        }
        if (!sourceDisk.delete()) {
            throw new IOException("Moved file verified at destination, but failed deleting original: " + sourceDisk.getName());
        }
        return target;
    }

    public void deleteDiskFile(File diskFile) throws IOException {
        ensureSafeOwnedDisk(diskFile);
        if (lockRegistry.isLocked(diskFile)) {
            throw new IllegalStateException("Refusing to delete active/locked VM disk: " + diskFile.getName());
        }
        if (diskFile.exists() && !diskFile.delete()) {
            throw new IOException("Failed deleting disk file: " + diskFile.getName());
        }
    }

    private void ensureSafeOwnedDisk(File diskFile) throws IOException {
        if (diskFile == null || !diskFile.isFile()) {
            throw new IOException("Disk file not found: " + diskFile);
        }
        if (!isContainedInsideRoot(diskFile.getParentFile())) {
            throw new SecurityException("Refusing to access disk outside isolated app storage root: " + diskFile);
        }
    }

    private boolean isContainedInsideRoot(File dir) {
        if (dir == null) return false;
        try {
            String root = internalDiskRoot.getCanonicalPath();
            String cand = dir.getCanonicalPath();
            String prefix = root.endsWith(File.separator) ? root : root + File.separator;
            return cand.equals(root) || cand.startsWith(prefix);
        } catch (IOException ex) {
            return false;
        }
    }

    private void loadVolumes() {
        File file = new File(internalDiskRoot, VOLUMES_FILE);
        if (!file.isFile()) return;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) file.length()];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            JSONArray arr = new JSONArray(new String(buf, 0, off, StandardCharsets.UTF_8));
            volumes.clear();
            for (int i = 0; i < arr.length(); i++) {
                volumes.add(RegisteredSafVolume.fromJson(arr.getJSONObject(i)));
            }
        } catch (Exception ignore) {
        }
    }

    private void saveVolumes() throws IOException, JSONException {
        JSONArray arr = new JSONArray();
        for (RegisteredSafVolume v : volumes) {
            arr.put(v.toJson());
        }
        File target = new File(internalDiskRoot, VOLUMES_FILE);
        File tmp = new File(internalDiskRoot, VOLUMES_FILE + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(arr.toString(2).getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (target.exists()) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for " + VOLUMES_FILE);
        }
    }

    private static String bytesToHex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }

    /**
     * Real Android 11+ SAF implementation using ContentResolver + DocumentsContract.
     */
    public static final class AndroidSafDocumentBackend implements SafDocumentBackend {
        private final Context context;

        public AndroidSafDocumentBackend(Context context) {
            this.context = context.getApplicationContext();
        }

        @Override
        public void takePersistablePermission(String treeUri) throws SecurityException {
            Uri uri = Uri.parse(treeUri);
            int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            context.getContentResolver().takePersistableUriPermission(uri, flags);
        }

        @Override
        public boolean hasPersistedReadWritePermission(String treeUri) {
            for (UriPermission p : context.getContentResolver().getPersistedUriPermissions()) {
                if (p.getUri().toString().equals(treeUri) && p.isReadPermission() && p.isWritePermission()) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean isAccessible(String treeUri) {
            try {
                Uri tree = Uri.parse(treeUri);
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
                String[] proj = new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID};
                try (Cursor c = context.getContentResolver().query(doc, proj, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        return true;
                    }
                }
            } catch (Exception ignore) {
                // Fall back to direct descriptor probe for providers that disallow metadata query
            }
            try {
                Uri tree = Uri.parse(treeUri);
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
                try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(doc, "r")) {
                    return pfd != null;
                }
            } catch (Exception ex) {
                return false;
            }
        }

        @Override
        public long getAvailableBytes(String treeUri) {
            try {
                Uri tree = Uri.parse(treeUri);
                String authority = tree.getAuthority();
                if (authority != null && !authority.isEmpty()) {
                    String docId = DocumentsContract.getTreeDocumentId(tree);
                    String rootId = docId != null && docId.contains(":") ? docId.substring(0, docId.indexOf(':')) : docId;
                    Uri rootUri = DocumentsContract.buildRootsUri(authority);
                    String[] proj = new String[]{
                            DocumentsContract.Root.COLUMN_ROOT_ID,
                            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES
                    };
                    try (Cursor c = context.getContentResolver().query(rootUri, proj, null, null, null)) {
                        if (c != null) {
                            while (c.moveToNext()) {
                                String id = c.getString(0);
                                if (rootId != null && rootId.equals(id) && !c.isNull(1)) {
                                    long avail = c.getLong(1);
                                    if (avail >= 0L) {
                                        return avail;
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignore) {
                // Fall back to fstatvfs when provider does not expose Root.COLUMN_AVAILABLE_BYTES
            }
            try {
                Uri tree = Uri.parse(treeUri);
                Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
                try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(doc, "r")) {
                    if (pfd != null) {
                        StructStatVfs st = Os.fstatvfs(pfd.getFileDescriptor());
                        return st.f_bavail * st.f_bsize;
                    }
                }
            } catch (Exception ignore) {
            }
            return -1L;
        }

        @Override
        public long getDocumentSize(String documentUri) {
            Uri uri = Uri.parse(documentUri);
            try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(uri, "r")) {
                if (pfd != null) {
                    long statSize = pfd.getStatSize();
                    if (statSize >= 0L) {
                        return statSize;
                    }
                }
            } catch (Exception ignore) {
            }
            try (Cursor c = context.getContentResolver().query(
                    uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) {
                    return c.getLong(0);
                }
            } catch (Exception ignore) {
            }
            return -1L;
        }

        @Override
        public String createDocument(String treeUri, String mimeType, String safeFileName) throws IOException {
            try {
                Uri tree = Uri.parse(treeUri);
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
                Uri created = DocumentsContract.createDocument(context.getContentResolver(), parent, mimeType, safeFileName);
                return created == null ? "" : created.toString();
            } catch (Exception ex) {
                throw new IOException("SAF document creation failed: " + ex.getMessage(), ex);
            }
        }

        @Override
        public InputStream openInputStream(String documentUri) throws IOException {
            InputStream in = context.getContentResolver().openInputStream(Uri.parse(documentUri));
            if (in == null) throw new IOException("Null SAF InputStream");
            return in;
        }

        @Override
        public OutputStream openOutputStream(String documentUri) throws IOException {
            OutputStream out = context.getContentResolver().openOutputStream(Uri.parse(documentUri), "w");
            if (out == null) throw new IOException("Null SAF OutputStream");
            return out;
        }

        @Override
        public boolean deleteDocument(String documentUri) {
            try {
                return DocumentsContract.deleteDocument(context.getContentResolver(), Uri.parse(documentUri));
            } catch (Exception ex) {
                return false;
            }
        }
    }
}
