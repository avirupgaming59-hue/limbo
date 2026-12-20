/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.windows;

import com.max2idea.android.limbo.linux.VirtualDiskManager;
import com.max2idea.android.limbo.security.PathSecurity;
import com.max2idea.android.limbo.storage.QemuImgManager;
import com.max2idea.android.limbo.storage.StorageManager;
import com.max2idea.android.limbo.vm.VmRuntime;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Windows virtual disk manager supporting QCOW2, RAW, IMG, VDI, and VMDK images.
 *
 * <p>Reuses {@link QemuImgManager}, {@link StorageManager}, and {@link VirtualDiskManager}
 * while adding VDI/VMDK support, user-provided disk validation, and atomic backup/restore.
 * Never confuses installation ISO files with writable virtual disks.
 */
public class WindowsDiskManager {

    public static final Set<String> SUPPORTED_WINDOWS_FORMATS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("qcow2", "raw", "img", "vdi", "vmdk")));

    private static final byte[] QCOW2_MAGIC = new byte[]{'Q', 'F', 'I', (byte) 0xFB};
    private static final byte[] VMDK_KDMV_MAGIC = new byte[]{'K', 'D', 'M', 'V'};
    private static final byte[] VDI_SIG_LE = new byte[]{0x7F, 0x10, (byte) 0xDA, (byte) 0xBE};
    private static final long BYTES_PER_MB = 1024L * 1024L;
    private static final int COPY_BUF = 64 * 1024;

    private final VirtualDiskManager.CommandExecutor qemuImgExecutor;

    public WindowsDiskManager() {
        this(null);
    }

    public WindowsDiskManager(VirtualDiskManager.CommandExecutor qemuImgExecutor) {
        this.qemuImgExecutor = qemuImgExecutor;
    }

    /**
     * Creates an independent Windows virtual disk (qcow2, raw, img, vdi, or vmdk).
     * Refuses to overwrite existing disks, refuses .iso extensions, requires VM stopped,
     * and enforces FAT32/free-space checks.
     */
    public VirtualDiskManager.DiskMetadata createDisk(String vmId,
                                                      VmRuntime.State vmState,
                                                      String qemuImgBinaryPath,
                                                      File vmDir,
                                                      String fileName,
                                                      String format,
                                                      long sizeMB,
                                                      String fsType,
                                                      long freeBytes)
            throws IOException, InterruptedException, JSONException {
        if (vmState != null && vmState != VmRuntime.State.STOPPED && vmState != VmRuntime.State.ERROR) {
            throw new IllegalStateException("VM must be stopped before creating Windows virtual disk (state=" + vmState + ")");
        }
        if (sizeMB < 512) {
            throw new IllegalArgumentException("Windows virtual disk must be >= 512 MB, got: " + sizeMB);
        }
        String fmt = normalizeFormat(format);
        String safeName = StorageManager.sanitizeFilename(fileName);
        if (safeName.toLowerCase(Locale.US).endsWith(".iso")) {
            throw new IllegalArgumentException("Refusing to confuse an ISO image with a writable virtual disk: " + safeName);
        }
        if (!vmDir.exists() && !vmDir.mkdirs()) {
            throw new IOException("Could not create Windows VM directory: " + vmDir.getAbsolutePath());
        }
        File target = PathSecurity.resolveContainedFile(vmDir, safeName);
        if (target.exists()) {
            throw new IllegalStateException("Refusing to overwrite existing Windows virtual disk: " + target.getAbsolutePath());
        }

        long rawBytes = sizeMB * BYTES_PER_MB;
        boolean sparseFormat = "qcow2".equals(fmt) || "vdi".equals(fmt) || "vmdk".equals(fmt);
        long preflightBytes = sparseFormat ? Math.min(rawBytes, 32L * BYTES_PER_MB) : rawBytes;
        StorageManager.FitCheckResult fit = StorageManager.checkFileFits(preflightBytes, fsType, freeBytes);
        if (!fit.ok) {
            throw new IllegalStateException(fit.reason);
        }

        boolean usedQemuImg = false;
        if (qemuImgExecutor != null && qemuImgBinaryPath != null && !qemuImgBinaryPath.trim().isEmpty()) {
            String[] argv = QemuImgManager.buildCreateArgv(
                    qemuImgBinaryPath, fmt, target.getAbsolutePath(),
                    sizeMB + "M", null, null, false,
                    fsType, freeBytes, preflightBytes);
            QemuImgManager.ExecResult res = qemuImgExecutor.run(argv);
            if (!res.isSuccess()) {
                throw new IOException("qemu-img create failed (exit " + res.exitCode + "): " + res.stderr);
            }
            usedQemuImg = true;
        } else if ("raw".equals(fmt) || "img".equals(fmt)) {
            try (RandomAccessFile raf = new RandomAccessFile(target, "rw")) {
                raf.setLength(rawBytes);
            }
        } else {
            throw new IOException("Creating " + fmt.toUpperCase(Locale.US)
                    + " disk images requires an executable qemu-img binary (libqemu-img.so)");
        }

        VirtualDiskManager.DiskMetadata meta = new VirtualDiskManager.DiskMetadata(
                vmId, target.getAbsolutePath(), fmt, sizeMB, System.currentTimeMillis(), usedQemuImg);
        saveMetadata(target, meta);
        return meta;
    }

    /**
     * Validates an existing user-provided or created Windows virtual disk image
     * (rejects missing, empty, .iso, and corrupted qcow2/vdi/vmdk headers).
     */
    public VirtualDiskManager.DiskHealth inspectDisk(String diskPath, String declaredFormat) {
        if (diskPath == null || diskPath.trim().isEmpty()) {
            return new VirtualDiskManager.DiskHealth(
                    VirtualDiskManager.DiskHealth.Status.MISSING, "Virtual disk path is empty", 0L);
        }
        if (diskPath.toLowerCase(Locale.US).endsWith(".iso")) {
            return new VirtualDiskManager.DiskHealth(
                    VirtualDiskManager.DiskHealth.Status.WRONG_TYPE_ISO,
                    "Windows installation ISO cannot be used as a writable virtual disk", 0L);
        }
        if (!PathSecurity.isSafeBackingChainPath(diskPath)) {
            return new VirtualDiskManager.DiskHealth(
                    VirtualDiskManager.DiskHealth.Status.CORRUPTED_HEADER,
                    "Unsafe virtual disk path rejected: " + diskPath, 0L);
        }
        File file = new File(diskPath);
        if (!file.isFile()) {
            return new VirtualDiskManager.DiskHealth(
                    VirtualDiskManager.DiskHealth.Status.MISSING, "Virtual disk not found: " + diskPath, 0L);
        }
        long len = file.length();
        if (len <= 0) {
            return new VirtualDiskManager.DiskHealth(
                    VirtualDiskManager.DiskHealth.Status.EMPTY, "Virtual disk is empty (0 bytes)", 0L);
        }

        String fmt = declaredFormat == null ? inferFormatFromExtension(diskPath) : declaredFormat.trim().toLowerCase(Locale.US);
        try {
            if ("qcow2".equals(fmt)) {
                if (len < 8 || !hasHeaderBytes(file, 0L, QCOW2_MAGIC)) {
                    return new VirtualDiskManager.DiskHealth(
                            VirtualDiskManager.DiskHealth.Status.CORRUPTED_HEADER,
                            "QCOW2 header magic mismatch (expected QFI\\xfb)", len);
                }
            } else if ("vdi".equals(fmt)) {
                if (len < 68 || !hasHeaderBytes(file, 0x40L, VDI_SIG_LE)) {
                    return new VirtualDiskManager.DiskHealth(
                            VirtualDiskManager.DiskHealth.Status.CORRUPTED_HEADER,
                            "VDI signature mismatch at offset 0x40 (expected 0xBEDA107F)", len);
                }
            } else if ("vmdk".equals(fmt)) {
                boolean isBinary = len >= 4 && hasHeaderBytes(file, 0L, VMDK_KDMV_MAGIC);
                boolean isDescriptor = len >= 21 && hasAsciiPrefix(file, "# Disk DescriptorFile");
                if (!isBinary && !isDescriptor) {
                    return new VirtualDiskManager.DiskHealth(
                            VirtualDiskManager.DiskHealth.Status.CORRUPTED_HEADER,
                            "VMDK header invalid (expected KDMV or # Disk DescriptorFile)", len);
                }
            }
        } catch (IOException ex) {
            return new VirtualDiskManager.DiskHealth(
                    VirtualDiskManager.DiskHealth.Status.CORRUPTED_HEADER,
                    "Failed inspecting disk header: " + ex.getMessage(), len);
        }
        return new VirtualDiskManager.DiskHealth(
                VirtualDiskManager.DiskHealth.Status.OK, "Windows virtual disk healthy (" + fmt + ")", len);
    }

    /**
     * Safely backs up a stopped VM's virtual disk atomically using a temp file + fsync + rename.
     */
    public File backupDisk(File sourceDisk,
                           VmRuntime.State vmState,
                           File backupDir,
                           String backupFileName,
                           boolean allowOverwrite) throws IOException {
        if (vmState != null && vmState != VmRuntime.State.STOPPED && vmState != VmRuntime.State.ERROR) {
            throw new IllegalStateException("VM must be stopped before backing up its virtual disk (state=" + vmState + ")");
        }
        VirtualDiskManager.DiskHealth health = inspectDisk(
                sourceDisk == null ? "" : sourceDisk.getAbsolutePath(),
                sourceDisk == null ? "" : inferFormatFromExtension(sourceDisk.getName()));
        if (!health.isHealthy()) {
            throw new IOException("Cannot back up unhealthy disk: " + health.message);
        }
        if (!backupDir.exists() && !backupDir.mkdirs()) {
            throw new IOException("Could not create backup directory: " + backupDir.getAbsolutePath());
        }
        String safeName = StorageManager.sanitizeFilename(backupFileName);
        if (safeName.toLowerCase(Locale.US).endsWith(".iso")) {
            throw new IllegalArgumentException("Backup file must not use .iso extension");
        }
        File target = PathSecurity.resolveContainedFile(backupDir, safeName);
        if (target.exists() && !allowOverwrite) {
            throw new IllegalStateException("Refusing to overwrite existing backup file: " + target.getAbsolutePath());
        }
        return atomicCopyFile(sourceDisk, target);
    }

    /**
     * Safely restores a backed-up virtual disk image atomically and verifies the restored image health.
     */
    public VirtualDiskManager.DiskHealth restoreDisk(File backupFile,
                                                     VmRuntime.State vmState,
                                                     File destinationDisk,
                                                     String declaredFormat,
                                                     boolean allowOverwrite) throws IOException {
        if (vmState != null && vmState != VmRuntime.State.STOPPED && vmState != VmRuntime.State.ERROR) {
            throw new IllegalStateException("VM must be stopped before restoring a virtual disk (state=" + vmState + ")");
        }
        VirtualDiskManager.DiskHealth backupHealth = inspectDisk(
                backupFile == null ? "" : backupFile.getAbsolutePath(), declaredFormat);
        if (!backupHealth.isHealthy()) {
            throw new IOException("Backup image failed validation: " + backupHealth.message);
        }
        if (destinationDisk.exists() && !allowOverwrite) {
            throw new IllegalStateException("Refusing to overwrite existing VM disk during restore: " + destinationDisk.getAbsolutePath());
        }
        File parent = destinationDisk.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Could not create destination directory: " + parent.getAbsolutePath());
        }
        File restored = atomicCopyFile(backupFile, destinationDisk);
        if (restored.length() != backupFile.length()) {
            throw new IOException("Restored disk byte count mismatch: expected "
                    + backupFile.length() + ", got " + restored.length());
        }
        return inspectDisk(restored.getAbsolutePath(), declaredFormat);
    }

    public static String normalizeFormat(String format) {
        if (format == null) throw new IllegalArgumentException("Disk format is required");
        String f = format.trim().toLowerCase(Locale.US);
        if (!SUPPORTED_WINDOWS_FORMATS.contains(f)) {
            throw new IllegalArgumentException("Unsupported Windows disk format: " + format
                    + " (supported: qcow2, raw, img, vdi, vmdk)");
        }
        return f;
    }

    public static String inferFormatFromExtension(String path) {
        if (path == null) return "qcow2";
        String lower = path.toLowerCase(Locale.US);
        if (lower.endsWith(".vdi")) return "vdi";
        if (lower.endsWith(".vmdk")) return "vmdk";
        if (lower.endsWith(".raw")) return "raw";
        if (lower.endsWith(".img")) return "img";
        return "qcow2";
    }

    private static File atomicCopyFile(File src, File dst) throws IOException {
        File tmp = new File(dst.getParentFile(), dst.getName() + ".tmp");
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[COPY_BUF];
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
        if (dst.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
        }
        if (!tmp.renameTo(dst)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for " + dst.getAbsolutePath());
        }
        return dst;
    }

    private static void saveMetadata(File diskFile, VirtualDiskManager.DiskMetadata meta)
            throws IOException, JSONException {
        File metaFile = new File(diskFile.getParentFile(), diskFile.getName() + ".meta.json");
        File tmp = new File(diskFile.getParentFile(), diskFile.getName() + ".meta.json.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(meta.toJson().toString(2).getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (metaFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            metaFile.delete();
        }
        if (!tmp.renameTo(metaFile)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for disk metadata: " + metaFile.getAbsolutePath());
        }
    }

    private static boolean hasHeaderBytes(File file, long offset, byte[] expected) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(offset);
            byte[] buf = new byte[expected.length];
            raf.readFully(buf);
            return Arrays.equals(buf, expected);
        }
    }

    private static boolean hasAsciiPrefix(File file, String prefix) throws IOException {
        byte[] expected = prefix.getBytes(StandardCharsets.US_ASCII);
        return hasHeaderBytes(file, 0L, expected);
    }
}
