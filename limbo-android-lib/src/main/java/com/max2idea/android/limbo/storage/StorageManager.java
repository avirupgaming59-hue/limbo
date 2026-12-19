/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.OpenableColumns;
import android.util.Log;

import com.max2idea.android.limbo.security.PathSecurity;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Android 11+ scoped storage manager with dynamic removable SD discovery,
 * /proc/mounts filesystem detection (vfat/fat32/msdos vs exfat),
 * FAT32 4 GiB - 1 boundary enforcement, and safe atomic SAF imports.
 */
public final class StorageManager {

    private static final String TAG = "StorageManager";
    /** Maximum single file size on FAT32/vfat/msdos (4 GiB - 1 byte). */
    public static final long FAT32_MAX_FILE_SIZE = 4294967295L;
    private static final int COPY_BUFFER_SIZE = 64 * 1024;
    private static final String VMS_SUBDIR = "vms";

    private StorageManager() {
    }

    public static final class StorageVolumeInfo {
        public final File vmsDir;
        public final String mountPath;
        public final String filesystemType;
        public final long freeBytes;
        public final boolean removable;
        public final boolean fat32Limited;

        public StorageVolumeInfo(File vmsDir, String mountPath, String filesystemType,
                                 long freeBytes, boolean removable) {
            this.vmsDir = vmsDir;
            this.mountPath = mountPath;
            this.filesystemType = filesystemType == null ? "unknown" : filesystemType.toLowerCase(Locale.US);
            this.freeBytes = Math.max(0L, freeBytes);
            this.removable = removable;
            this.fat32Limited = isFat32Family(this.filesystemType);
        }
    }

    public static final class FitCheckResult {
        public final boolean ok;
        public final String reason;

        public FitCheckResult(boolean ok, String reason) {
            this.ok = ok;
            this.reason = reason;
        }

        public static FitCheckResult ok() {
            return new FitCheckResult(true, "OK");
        }

        public static FitCheckResult fail(String reason) {
            return new FitCheckResult(false, reason);
        }
    }

    public interface ImportProgressListener {
        void onProgress(long copiedBytes, long totalBytes);
    }

    public static File getPrimaryVmsDir(Context context) {
        File ext = context.getExternalFilesDir(null);
        File base = ext != null ? ext : context.getFilesDir();
        File vms = new File(base, VMS_SUBDIR);
        if (!vms.exists()) {
            //noinspection ResultOfMethodCallIgnored
            vms.mkdirs();
        }
        return vms;
    }

    public static List<StorageVolumeInfo> discoverStorageVolumes(Context context) {
        List<StorageVolumeInfo> result = new ArrayList<>();
        File[] extDirs = context.getExternalFilesDirs(null);
        String mounts = readProcMounts();
        if (extDirs != null) {
            for (int i = 0; i < extDirs.length; i++) {
                File dir = extDirs[i];
                if (dir == null) {
                    continue;
                }
                File vms = new File(dir, VMS_SUBDIR);
                if (!vms.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    vms.mkdirs();
                }
                String path = vms.getAbsolutePath();
                String fsType = parseMountFilesystem(mounts, path);
                long free = getFreeBytes(vms);
                boolean removable = i > 0;
                result.add(new StorageVolumeInfo(vms, path, fsType, free, removable));
            }
        }
        if (result.isEmpty()) {
            File vms = getPrimaryVmsDir(context);
            String path = vms.getAbsolutePath();
            String fsType = parseMountFilesystem(mounts, path);
            result.add(new StorageVolumeInfo(vms, path, fsType, getFreeBytes(vms), false));
        }
        return result;
    }

    public static boolean isFat32Family(String fsType) {
        if (fsType == null) {
            return false;
        }
        String f = fsType.trim().toLowerCase(Locale.US);
        return f.equals("vfat") || f.equals("fat32") || f.equals("fat") || f.equals("msdos");
    }

    /**
     * Pure-Java parser for /proc/mounts content. Selects the longest matching
     * mount point prefix for {@code targetPath} and returns its filesystem type.
     */
    public static String parseMountFilesystem(String mountsContent, String targetPath) {
        if (mountsContent == null || targetPath == null || targetPath.trim().isEmpty()) {
            return "unknown";
        }
        String normalizedTarget = targetPath.trim();
        String bestMount = "";
        String bestFs = "unknown";
        String[] lines = mountsContent.split("\\r?\\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] parts = trimmed.split("\\s+");
            if (parts.length < 3) {
                continue;
            }
            String mountPoint = parts[1].replace("\\040", " ");
            String fsType = parts[2].toLowerCase(Locale.US);
            boolean matches = normalizedTarget.equals(mountPoint)
                    || mountPoint.equals("/")
                    || normalizedTarget.startsWith(mountPoint.endsWith("/") ? mountPoint : mountPoint + "/");
            if (matches && mountPoint.length() >= bestMount.length()) {
                bestMount = mountPoint;
                bestFs = fsType;
            }
        }
        return bestFs;
    }

    public static FitCheckResult checkFileFits(long sizeBytes, String fsType, long freeBytes) {
        if (sizeBytes < 0) {
            return FitCheckResult.fail("File size is invalid (" + sizeBytes + ")");
        }
        if (isFat32Family(fsType) && sizeBytes > FAT32_MAX_FILE_SIZE) {
            return FitCheckResult.fail(
                    "File size (" + sizeBytes + " bytes) exceeds FAT32 limit (" + FAT32_MAX_FILE_SIZE
                            + " bytes). Use exFAT, internal storage, or split qcow2 images.");
        }
        if (freeBytes >= 0 && sizeBytes > freeBytes) {
            return FitCheckResult.fail(
                    "Insufficient free space: need " + sizeBytes + " bytes, available " + freeBytes + " bytes.");
        }
        return FitCheckResult.ok();
    }

    public static long getFreeBytes(File dir) {
        try {
            File target = dir;
            while (target != null && !target.exists()) {
                target = target.getParentFile();
            }
            if (target == null) {
                return -1L;
            }
            StatFs statFs = new StatFs(target.getAbsolutePath());
            return statFs.getAvailableBytes();
        } catch (Exception e) {
            Log.w(TAG, "Unable to query free bytes for " + dir + ": " + e.getMessage());
            return -1L;
        }
    }

    /**
     * Streams a SAF URI into {@code destDir/safeFileName} with PFD cleanup,
     * FAT32 + free-space enforcement, exact byte verification, partial-file
     * deletion on error, and atomic rename finalization.
     */
    public static File importFromSafUri(Context context, Uri sourceUri, File destDir,
                                        String requestedFileName, boolean allowOverwrite,
                                        ImportProgressListener listener) throws IOException {
        if (context == null || sourceUri == null || destDir == null) {
            throw new IllegalArgumentException("Context, sourceUri, and destDir are required");
        }
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("Could not create destination directory: " + destDir.getAbsolutePath());
        }

        String displayName = requestedFileName;
        long declaredSize = -1L;
        try (Cursor cursor = context.getContentResolver().query(
                sourceUri,
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if ((displayName == null || displayName.trim().isEmpty()) && nameIdx >= 0) {
                    displayName = cursor.getString(nameIdx);
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    declaredSize = cursor.getLong(sizeIdx);
                }
            }
        }

        String safeName = sanitizeFilename(displayName);
        File targetFile = PathSecurity.resolveContainedFile(destDir, safeName);
        if (targetFile.exists() && !allowOverwrite) {
            throw new IOException("Destination already exists: " + targetFile.getName());
        }

        String fsType = parseMountFilesystem(readProcMounts(), destDir.getAbsolutePath());
        long freeBytes = getFreeBytes(destDir);
        if (declaredSize >= 0) {
            FitCheckResult fit = checkFileFits(declaredSize, fsType, freeBytes);
            if (!fit.ok) {
                throw new IOException(fit.reason);
            }
        }

        File partFile = new File(destDir, safeName + ".part." + System.currentTimeMillis());
        long totalCopied = 0L;
        boolean completed = false;

        try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(sourceUri, "r")) {
            if (pfd == null) {
                throw new IOException("ContentResolver returned null ParcelFileDescriptor");
            }
            if (declaredSize < 0 && pfd.getStatSize() >= 0) {
                declaredSize = pfd.getStatSize();
                FitCheckResult fit = checkFileFits(declaredSize, fsType, freeBytes);
                if (!fit.ok) {
                    throw new IOException(fit.reason);
                }
            }

            try (InputStream in = new FileInputStream(pfd.getFileDescriptor());
                 FileOutputStream out = new FileOutputStream(partFile)) {
                byte[] buffer = new byte[COPY_BUFFER_SIZE];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    totalCopied += read;
                    if (isFat32Family(fsType) && totalCopied > FAT32_MAX_FILE_SIZE) {
                        throw new IOException("Copied stream exceeded FAT32 4 GiB - 1 file size limit.");
                    }
                    out.write(buffer, 0, read);
                    if (listener != null) {
                        listener.onProgress(totalCopied, declaredSize);
                    }
                }
                out.flush();
                out.getFD().sync();
            }

            if (declaredSize >= 0 && totalCopied != declaredSize) {
                throw new IOException("Incomplete SAF import: expected " + declaredSize
                        + " bytes, copied " + totalCopied + " bytes.");
            }
            if (targetFile.exists() && allowOverwrite && !targetFile.delete()) {
                throw new IOException("Could not replace existing file: " + targetFile.getAbsolutePath());
            }
            if (!partFile.renameTo(targetFile)) {
                throw new IOException("Atomic rename failed: " + partFile.getName() + " -> " + targetFile.getName());
            }
            completed = true;
            return targetFile;
        } finally {
            if (!completed && partFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
            }
        }
    }

    public static String sanitizeFilename(String rawName) {
        if (rawName == null || rawName.trim().isEmpty()) {
            return "imported-disk.img";
        }
        String base = new File(rawName.trim()).getName();
        base = base.replaceAll("[^a-zA-Z0-9._-]", "_");
        while (base.contains("..")) {
            base = base.replace("..", "_");
        }
        if (base.startsWith(".") || base.isEmpty()) {
            base = "imported-" + base;
        }
        return base;
    }

    private static String readProcMounts() {
        StringBuilder sb = new StringBuilder();
        File mounts = new File("/proc/mounts");
        if (!mounts.exists() || !mounts.canRead()) {
            return "";
        }
        try (BufferedReader reader = new BufferedReader(new FileReader(mounts))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        } catch (IOException e) {
            Log.w(TAG, "Unable to read /proc/mounts: " + e.getMessage());
        }
        return sb.toString();
    }
}
