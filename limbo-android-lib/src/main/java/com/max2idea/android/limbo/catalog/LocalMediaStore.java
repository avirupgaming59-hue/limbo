/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import com.max2idea.android.limbo.security.PathSecurity;
import com.max2idea.android.limbo.storage.StorageManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Local installation-media metadata store and reuse registry.
 *
 * <p>Reuses {@link StorageManager} (FAT32 4 GiB - 1 boundary & free-space checks)
 * and {@link PathSecurity} (path traversal prevention). Supports both app-private
 * files and Android SAF document URIs without copying large ISO files unnecessarily.
 *
 * <p>Guarantees an unverified, incomplete, corrupted, or missing file is NEVER marked
 * as {@link DownloadState#VERIFIED_READY}.
 */
public class LocalMediaStore {

    public static final String INDEX_FILENAME = "media-index.json";
    public static final int INDEX_SCHEMA_VERSION = 1;

    public enum StorageType {
        APP_PRIVATE_FILE,
        SAF_DOCUMENT_URI
    }

    public enum DownloadState {
        NOT_DOWNLOADED,
        DOWNLOADING_PARTIAL,
        DOWNLOADED_UNVERIFIED,
        VERIFIED_READY,
        CORRUPTED,
        MISSING
    }

    public static final class LocalMediaRecord {
        public final String recordId;
        public final String osId;
        public final String version;
        public final OsCatalogModels.CpuArch architecture;
        public final OsCatalogModels.MediaType mediaType;
        public final String fileName;
        public final StorageType storageType;
        /** Absolute path inside app-private storage (for APP_PRIVATE_FILE). */
        public final String localFilePath;
        /** Persisted SAF content:// URI (for SAF_DOCUMENT_URI; avoids multi-GB copying). */
        public final String safDocumentUri;
        public final String partialFilePath;
        public final long bytesDownloaded;
        public final long expectedTotalBytes;
        public final boolean supportsRangeRequests;
        public final String eTag;
        public final String lastModified;
        public final String sourceUrl;
        public final String expectedSha256;
        public final String expectedSha512;
        public final String verifiedSha256;
        public final DownloadState state;
        public final MediaIntegrityVerifier.SignatureVerificationState signatureState;
        public final long updatedAtEpochMs;

        public LocalMediaRecord(String recordId,
                                String osId,
                                String version,
                                OsCatalogModels.CpuArch architecture,
                                OsCatalogModels.MediaType mediaType,
                                String fileName,
                                StorageType storageType,
                                String localFilePath,
                                String safDocumentUri,
                                String partialFilePath,
                                long bytesDownloaded,
                                long expectedTotalBytes,
                                boolean supportsRangeRequests,
                                String eTag,
                                String lastModified,
                                String sourceUrl,
                                String expectedSha256,
                                String expectedSha512,
                                String verifiedSha256,
                                DownloadState state,
                                MediaIntegrityVerifier.SignatureVerificationState signatureState,
                                long updatedAtEpochMs) {
            this.recordId = safeStr(recordId);
            this.osId = safeStr(osId).toLowerCase(Locale.US);
            this.version = safeStr(version);
            this.architecture = architecture == null ? OsCatalogModels.CpuArch.UNKNOWN : architecture;
            this.mediaType = mediaType == null ? OsCatalogModels.MediaType.OTHER_OFFICIAL_MEDIA : mediaType;
            this.fileName = safeStr(fileName);
            this.storageType = storageType == null ? StorageType.APP_PRIVATE_FILE : storageType;
            this.localFilePath = safeStr(localFilePath);
            this.safDocumentUri = safeStr(safDocumentUri);
            this.partialFilePath = safeStr(partialFilePath);
            this.bytesDownloaded = Math.max(0L, bytesDownloaded);
            this.expectedTotalBytes = Math.max(-1L, expectedTotalBytes);
            this.supportsRangeRequests = supportsRangeRequests;
            this.eTag = safeStr(eTag);
            this.lastModified = safeStr(lastModified);
            this.sourceUrl = safeStr(sourceUrl);
            this.expectedSha256 = safeHex(expectedSha256);
            this.expectedSha512 = safeHex(expectedSha512);
            this.verifiedSha256 = safeHex(verifiedSha256);
            this.state = enforceReadyInvariant(state, this.verifiedSha256, this.bytesDownloaded, this.expectedTotalBytes);
            this.signatureState = signatureState == null
                    ? MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE
                    : signatureState;
            this.updatedAtEpochMs = updatedAtEpochMs;
        }

        private static DownloadState enforceReadyInvariant(DownloadState requested,
                                                           String verifiedSha256,
                                                           long downloaded,
                                                           long expectedTotal) {
            if (requested == null) {
                return DownloadState.NOT_DOWNLOADED;
            }
            if (requested == DownloadState.VERIFIED_READY) {
                if (!MediaIntegrityVerifier.isValidSha256Hex(verifiedSha256)) {
                    return DownloadState.DOWNLOADED_UNVERIFIED;
                }
                if (expectedTotal > 0 && downloaded < expectedTotal) {
                    return DownloadState.DOWNLOADING_PARTIAL;
                }
            }
            return requested;
        }

        public boolean isReadyForInstall() {
            return state == DownloadState.VERIFIED_READY
                    && mediaType.isBootableInstallMedia()
                    && MediaIntegrityVerifier.isValidSha256Hex(verifiedSha256);
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("recordId", recordId);
            obj.put("osId", osId);
            obj.put("version", version);
            obj.put("architecture", architecture.name());
            obj.put("mediaType", mediaType.name());
            obj.put("fileName", fileName);
            obj.put("storageType", storageType.name());
            obj.put("localFilePath", localFilePath);
            obj.put("safDocumentUri", safDocumentUri);
            obj.put("partialFilePath", partialFilePath);
            obj.put("bytesDownloaded", bytesDownloaded);
            obj.put("expectedTotalBytes", expectedTotalBytes);
            obj.put("supportsRangeRequests", supportsRangeRequests);
            obj.put("eTag", eTag);
            obj.put("lastModified", lastModified);
            obj.put("sourceUrl", sourceUrl);
            obj.put("expectedSha256", expectedSha256);
            obj.put("expectedSha512", expectedSha512);
            obj.put("verifiedSha256", verifiedSha256);
            obj.put("state", state.name());
            obj.put("signatureState", signatureState.name());
            obj.put("updatedAtEpochMs", updatedAtEpochMs);
            return obj;
        }

        public static LocalMediaRecord fromJson(JSONObject obj) {
            return new LocalMediaRecord(
                    obj.optString("recordId", ""),
                    obj.optString("osId", ""),
                    obj.optString("version", ""),
                    OsCatalogModels.CpuArch.fromString(obj.optString("architecture", "UNKNOWN")),
                    OsCatalogModels.MediaType.fromString(obj.optString("mediaType", "OTHER_OFFICIAL_MEDIA")),
                    obj.optString("fileName", ""),
                    StorageType.valueOf(obj.optString("storageType", StorageType.APP_PRIVATE_FILE.name())),
                    obj.optString("localFilePath", ""),
                    obj.optString("safDocumentUri", ""),
                    obj.optString("partialFilePath", ""),
                    obj.optLong("bytesDownloaded", 0L),
                    obj.optLong("expectedTotalBytes", -1L),
                    obj.optBoolean("supportsRangeRequests", false),
                    obj.optString("eTag", ""),
                    obj.optString("lastModified", ""),
                    obj.optString("sourceUrl", ""),
                    obj.optString("expectedSha256", ""),
                    obj.optString("expectedSha512", ""),
                    obj.optString("verifiedSha256", ""),
                    DownloadState.valueOf(obj.optString("state", DownloadState.NOT_DOWNLOADED.name())),
                    MediaIntegrityVerifier.SignatureVerificationState.valueOf(
                            obj.optString("signatureState",
                                    MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE.name())),
                    obj.optLong("updatedAtEpochMs", 0L)
            );
        }
    }

    private final File mediaRootDir;
    private final File indexFile;
    private final Map<String, LocalMediaRecord> records = new LinkedHashMap<>();

    public LocalMediaStore(File mediaRootDir) throws IOException {
        if (mediaRootDir == null) {
            throw new IllegalArgumentException("mediaRootDir must not be null");
        }
        this.mediaRootDir = mediaRootDir;
        if (!mediaRootDir.exists() && !mediaRootDir.mkdirs()) {
            throw new IOException("Could not create media root directory: " + mediaRootDir.getAbsolutePath());
        }
        this.indexFile = PathSecurity.resolveContainedFile(mediaRootDir, INDEX_FILENAME);
    }

    public File getMediaRootDir() {
        return mediaRootDir;
    }

    /**
     * Resolves a contained destination path under {@code mediaRootDir}, protecting
     * against traversal and malicious filenames.
     */
    public File resolveSafeMediaFile(String rawFileName) throws IOException {
        String safeName = OfficialSourcePolicy.sanitizeMediaFilename(rawFileName);
        return PathSecurity.resolveContainedFile(mediaRootDir, safeName);
    }

    /**
     * Delegates FAT32 4 GiB - 1 and free-space checks directly to {@link StorageManager}.
     */
    public StorageManager.FitCheckResult checkStorageFit(long sizeBytes, String fsType, long freeBytes) {
        return StorageManager.checkFileFits(sizeBytes, fsType, freeBytes);
    }

    public synchronized void load() throws IOException, JSONException {
        records.clear();
        if (!indexFile.isFile()) {
            return;
        }
        String text = readFileUtf8(indexFile);
        if (text.trim().isEmpty()) {
            return;
        }
        JSONObject root = new JSONObject(text);
        int schema = root.optInt("schemaVersion", 1);
        if (schema > INDEX_SCHEMA_VERSION) {
            throw new JSONException("Unsupported media index schemaVersion: " + schema);
        }
        JSONArray arr = root.optJSONArray("records");
        if (arr == null) {
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj != null) {
                LocalMediaRecord rec = LocalMediaRecord.fromJson(obj);
                if (!rec.recordId.isEmpty()) {
                    records.put(rec.recordId, rec);
                }
            }
        }
    }

    public synchronized void save() throws IOException, JSONException {
        JSONObject root = new JSONObject();
        root.put("schemaVersion", INDEX_SCHEMA_VERSION);
        JSONArray arr = new JSONArray();
        for (LocalMediaRecord rec : records.values()) {
            arr.put(rec.toJson());
        }
        root.put("records", arr);
        writeAtomically(indexFile, root.toString(2));
    }

    public synchronized void putRecord(LocalMediaRecord record) {
        if (record == null || record.recordId.isEmpty()) {
            throw new IllegalArgumentException("record and recordId must not be empty");
        }
        records.put(record.recordId, record);
    }

    public synchronized LocalMediaRecord getRecord(String recordId) {
        return recordId == null ? null : records.get(recordId);
    }

    public synchronized List<LocalMediaRecord> getAllRecords() {
        return Collections.unmodifiableList(new ArrayList<>(records.values()));
    }

    /**
     * Checks whether a verified, bootable image matching OS/version/arch/mediaType
     * (and optionally SHA-256) already exists locally so it can be reused without re-downloading.
     */
    public synchronized LocalMediaRecord findReusableVerifiedMedia(String osId,
                                                                     String version,
                                                                     OsCatalogModels.CpuArch arch,
                                                                     OsCatalogModels.MediaType mediaType,
                                                                     String expectedSha256) {
        String idNeedle = safeStr(osId).toLowerCase(Locale.US);
        String verNeedle = safeStr(version).toLowerCase(Locale.US);
        String shaNeedle = safeHex(expectedSha256);

        for (LocalMediaRecord rec : records.values()) {
            if (!rec.isReadyForInstall()) {
                continue;
            }
            if (!rec.osId.equals(idNeedle) || !rec.version.toLowerCase(Locale.US).equals(verNeedle)) {
                continue;
            }
            if (!rec.architecture.matchesExactly(arch) || rec.mediaType != mediaType) {
                continue;
            }
            if (!shaNeedle.isEmpty() && !rec.verifiedSha256.equals(shaNeedle)) {
                continue;
            }
            if (rec.storageType == StorageType.APP_PRIVATE_FILE) {
                File f = new File(rec.localFilePath);
                if (!f.isFile()) {
                    continue;
                }
            } else if (rec.safDocumentUri.isEmpty()) {
                continue;
            }
            return rec;
        }
        return null;
    }

    /**
     * Detects duplicate verified media already stored on disk by SHA-256 checksum.
     */
    public synchronized LocalMediaRecord findDuplicateByChecksum(String sha256) {
        String needle = safeHex(sha256);
        if (!MediaIntegrityVerifier.isValidSha256Hex(needle)) {
            return null;
        }
        for (LocalMediaRecord rec : records.values()) {
            if (rec.isReadyForInstall() && needle.equals(rec.verifiedSha256)) {
                if (rec.storageType == StorageType.APP_PRIVATE_FILE) {
                    if (!new File(rec.localFilePath).isFile()) {
                        continue;
                    }
                }
                return rec;
            }
        }
        return null;
    }

    /**
     * Verifies a downloaded app-private file against official checksums and updates its record.
     * Never promotes an unverified or mismatched file to VERIFIED_READY.
     */
    public synchronized MediaIntegrityVerifier.ChecksumVerificationResult verifyAndCommitFile(
            String recordId,
            File file,
            String expectedSha256,
            String expectedSha512,
            OsCatalogModels.SignatureInfo signatureInfo) {
        LocalMediaRecord existing = records.get(recordId);
        if (existing == null) {
            throw new IllegalArgumentException("Unknown media recordId: " + recordId);
        }
        if (file == null || !file.isFile()) {
            records.put(recordId, copyWithState(existing, DownloadState.MISSING, "",
                    MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE));
            return MediaIntegrityVerifier.ChecksumVerificationResult.fail(
                    "", expectedSha256, "", MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE,
                    "File missing on disk");
        }
        MediaIntegrityVerifier.ChecksumVerificationResult res =
                MediaIntegrityVerifier.verifyFileChecksums(file, expectedSha256, expectedSha512, signatureInfo);
        if (res.verified) {
            String verified256 = "SHA-256".equals(res.algorithm) ? res.actualHex : existing.verifiedSha256;
            if (!MediaIntegrityVerifier.isValidSha256Hex(verified256)) {
                try {
                    verified256 = MediaIntegrityVerifier.computeFileDigest(file, "SHA-256");
                } catch (IOException ex) {
                    records.put(recordId, copyWithState(existing, DownloadState.CORRUPTED, "", res.signatureState));
                    return res;
                }
            }
            records.put(recordId, copyWithState(existing, DownloadState.VERIFIED_READY, verified256, res.signatureState));
        } else {
            DownloadState newState = res.actualHex.isEmpty()
                    ? DownloadState.DOWNLOADED_UNVERIFIED
                    : DownloadState.CORRUPTED;
            records.put(recordId, copyWithState(existing, newState, "", res.signatureState));
        }
        return res;
    }

    /**
     * Registers a user-selected Android SAF document URI reference directly without copying
     * large ISO files into app-private storage.
     */
    public synchronized LocalMediaRecord registerSafDocumentReference(String recordId,
                                                                        String osId,
                                                                        String version,
                                                                        OsCatalogModels.CpuArch arch,
                                                                        OsCatalogModels.MediaType mediaType,
                                                                        String displayName,
                                                                        String safDocumentUri,
                                                                        long knownSizeBytes,
                                                                        String expectedSha256) {
        if (safDocumentUri == null || !safDocumentUri.trim().startsWith("content://")) {
            throw new IllegalArgumentException("SAF reference must be a valid content:// URI");
        }
        String safeName = OfficialSourcePolicy.sanitizeMediaFilename(displayName);
        LocalMediaRecord rec = new LocalMediaRecord(
                recordId, osId, version, arch, mediaType, safeName,
                StorageType.SAF_DOCUMENT_URI, "", safDocumentUri.trim(), "",
                Math.max(0L, knownSizeBytes), knownSizeBytes, false,
                "", "", "", expectedSha256, "", "",
                DownloadState.DOWNLOADED_UNVERIFIED,
                MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE,
                System.currentTimeMillis()
        );
        records.put(recordId, rec);
        return rec;
    }

    private static LocalMediaRecord copyWithState(LocalMediaRecord src,
                                                  DownloadState newState,
                                                  String verifiedSha256,
                                                  MediaIntegrityVerifier.SignatureVerificationState sigState) {
        return new LocalMediaRecord(
                src.recordId, src.osId, src.version, src.architecture, src.mediaType,
                src.fileName, src.storageType, src.localFilePath, src.safDocumentUri,
                src.partialFilePath, src.bytesDownloaded, src.expectedTotalBytes,
                src.supportsRangeRequests, src.eTag, src.lastModified, src.sourceUrl,
                src.expectedSha256, src.expectedSha512, verifiedSha256,
                newState, sigState, System.currentTimeMillis()
        );
    }

    private static String readFileUtf8(File file) throws IOException {
        byte[] data = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int offset = 0;
            while (offset < data.length) {
                int read = in.read(data, offset, data.length - offset);
                if (read < 0) {
                    break;
                }
                offset += read;
            }
            return new String(data, 0, offset, StandardCharsets.UTF_8);
        }
    }

    private static void writeAtomically(File target, String content) throws IOException {
        File parent = target.getParentFile();
        File tmp = new File(parent, target.getName() + ".tmp." + System.currentTimeMillis());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        boolean ok = false;
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.flush();
            out.getFD().sync();
            ok = true;
        } finally {
            if (!ok && tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
        if (target.exists() && !target.delete()) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Failed to replace existing media index: " + target.getAbsolutePath());
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for media index: " + target.getAbsolutePath());
        }
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String safeHex(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US);
    }
}
