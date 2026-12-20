/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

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
import java.util.Locale;

/**
 * Virtual disk workflow manager wrapping {@link QemuImgManager} and {@link StorageManager}.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Supports QCOW2, RAW, and IMG formats (reusing {@link QemuImgManager}).</li>
 *   <li>Prevents overwriting existing user disks and refuses confusing ISOs with writable disks.</li>
 *   <li>Enforces VM stopped state before disk creation/modification.</li>
 *   <li>Stores per-disk metadata sidecar ({@code <disk>.meta.json}).</li>
 *   <li>Detects missing, zero-byte, or header-corrupted disks (e.g., bad QCOW2 magic).</li>
 * </ul>
 */
public class VirtualDiskManager {

    private static final byte[] QCOW2_MAGIC = new byte[]{'Q', 'F', 'I', (byte) 0xFB};
    private static final long BYTES_PER_MB = 1024L * 1024L;

    public interface CommandExecutor {
        QemuImgManager.ExecResult run(String[] argv) throws IOException, InterruptedException;
    }

    public static final class DiskMetadata {
        public final String vmId;
        public final String diskPath;
        public final String format;
        public final long virtualSizeMB;
        public final long createdAtMs;
        public final boolean createdViaQemuImg;

        public DiskMetadata(String vmId, String diskPath, String format,
                            long virtualSizeMB, long createdAtMs, boolean createdViaQemuImg) {
            this.vmId = PathSecurity.sanitizeVmId(vmId);
            this.diskPath = diskPath;
            this.format = format.toLowerCase(Locale.US);
            this.virtualSizeMB = virtualSizeMB;
            this.createdAtMs = createdAtMs;
            this.createdViaQemuImg = createdViaQemuImg;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("vmId", vmId);
            o.put("diskPath", diskPath);
            o.put("format", format);
            o.put("virtualSizeMB", virtualSizeMB);
            o.put("createdAtMs", createdAtMs);
            o.put("createdViaQemuImg", createdViaQemuImg);
            return o;
        }

        public static DiskMetadata fromJson(JSONObject o) {
            return new DiskMetadata(
                    o.optString("vmId", ""),
                    o.optString("diskPath", ""),
                    o.optString("format", "qcow2"),
                    o.optLong("virtualSizeMB", 0L),
                    o.optLong("createdAtMs", 0L),
                    o.optBoolean("createdViaQemuImg", false)
            );
        }
    }

    public static final class DiskHealth {
        public enum Status {
            OK, MISSING, EMPTY, CORRUPTED_HEADER, WRONG_TYPE_ISO
        }

        public final Status status;
        public final String message;
        public final long fileSizeBytes;

        public DiskHealth(Status status, String message, long fileSizeBytes) {
            this.status = status;
            this.message = message;
            this.fileSizeBytes = fileSizeBytes;
        }

        public boolean isHealthy() {
            return status == Status.OK;
        }
    }

    private final CommandExecutor qemuImgExecutor;

    public VirtualDiskManager() {
        this(null);
    }

    public VirtualDiskManager(CommandExecutor qemuImgExecutor) {
        this.qemuImgExecutor = qemuImgExecutor;
    }

    /**
     * Creates a new independent virtual disk for a VM (QCOW2, RAW, or IMG).
     * Refuses to overwrite existing disks, refuses unsafe paths, enforces FAT32/free-space checks,
     * and enforces that the VM is stopped before disk creation.
     */
    public DiskMetadata createDisk(String vmId,
                                   VmRuntime.State vmState,
                                   String qemuImgBinaryPath,
                                   File vmDir,
                                   String fileName,
                                   String format,
                                   long sizeMB,
                                   String fsType,
                                   long freeBytes) throws IOException, InterruptedException, JSONException {
        if (vmState != null && vmState != VmRuntime.State.STOPPED && vmState != VmRuntime.State.ERROR) {
            throw new IllegalStateException("VM must be stopped before creating or modifying virtual disks (state=" + vmState + ")");
        }
        if (sizeMB < 256) {
            throw new IllegalArgumentException("Virtual disk size must be >= 256 MB, got: " + sizeMB);
        }
        String fmt = normalizeLinuxDiskFormat(format);
        String safeName = StorageManager.sanitizeFilename(fileName);
        if (safeName.toLowerCase(Locale.US).endsWith(".iso")) {
            throw new IllegalArgumentException("Refusing to create a writable virtual disk with .iso extension: " + safeName);
        }
        if (!vmDir.exists() && !vmDir.mkdirs()) {
            throw new IOException("Failed creating VM directory: " + vmDir.getAbsolutePath());
        }
        File target = PathSecurity.resolveContainedFile(vmDir, safeName);
        if (target.exists()) {
            throw new IllegalStateException("Refusing to overwrite existing virtual disk: " + target.getAbsolutePath());
        }

        long rawBytes = sizeMB * BYTES_PER_MB;
        long preflightBytes = "qcow2".equals(fmt) ? Math.min(rawBytes, 16L * BYTES_PER_MB) : rawBytes;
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
            // Pure-Java sparse RAW/IMG creation when qemu-img binary is not present
            try (RandomAccessFile raf = new RandomAccessFile(target, "rw")) {
                raf.setLength(rawBytes);
            }
        } else {
            throw new IOException("QCOW2 disk creation requires an executable qemu-img binary (libqemu-img.so)");
        }

        DiskMetadata meta = new DiskMetadata(vmId, target.getAbsolutePath(), fmt, sizeMB,
                System.currentTimeMillis(), usedQemuImg);
        saveMetadata(target, meta);
        return meta;
    }

    /**
     * Checks disk existence, non-zero size, non-ISO extension, and QCOW2 magic header bytes.
     */
    public DiskHealth inspectDisk(String diskPath, String declaredFormat) {
        if (diskPath == null || diskPath.trim().isEmpty()) {
            return new DiskHealth(DiskHealth.Status.MISSING, "Virtual disk path is empty", 0L);
        }
        if (diskPath.toLowerCase(Locale.US).endsWith(".iso")) {
            return new DiskHealth(DiskHealth.Status.WRONG_TYPE_ISO,
                    "ISO installation image cannot be treated as a writable virtual disk", 0L);
        }
        File file = new File(diskPath);
        if (!file.isFile()) {
            return new DiskHealth(DiskHealth.Status.MISSING, "Virtual disk file not found: " + diskPath, 0L);
        }
        long len = file.length();
        if (len <= 0) {
            return new DiskHealth(DiskHealth.Status.EMPTY, "Virtual disk file is empty (0 bytes): " + diskPath, 0L);
        }
        if ("qcow2".equalsIgnoreCase(declaredFormat)) {
            if (len < 8) {
                return new DiskHealth(DiskHealth.Status.CORRUPTED_HEADER, "QCOW2 file truncated (< 8 bytes)", len);
            }
            byte[] magic = new byte[4];
            try (FileInputStream in = new FileInputStream(file)) {
                if (in.read(magic) != 4 || !matchesQcow2Magic(magic)) {
                    return new DiskHealth(DiskHealth.Status.CORRUPTED_HEADER,
                            "QCOW2 header magic mismatch (expected QFI\\xfb)", len);
                }
            } catch (IOException ex) {
                return new DiskHealth(DiskHealth.Status.CORRUPTED_HEADER,
                        "Failed reading disk header: " + ex.getMessage(), len);
            }
        }
        return new DiskHealth(DiskHealth.Status.OK, "Disk file healthy", len);
    }

    public DiskMetadata loadMetadata(File diskFile) {
        if (diskFile == null) return null;
        File metaFile = new File(diskFile.getParentFile(), diskFile.getName() + ".meta.json");
        if (!metaFile.isFile()) return null;
        try (FileInputStream in = new FileInputStream(metaFile)) {
            byte[] bytes = new byte[(int) metaFile.length()];
            int off = 0;
            while (off < bytes.length) {
                int r = in.read(bytes, off, bytes.length - off);
                if (r < 0) break;
                off += r;
            }
            return DiskMetadata.fromJson(new JSONObject(new String(bytes, 0, off, StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return null;
        }
    }

    private void saveMetadata(File diskFile, DiskMetadata meta) throws IOException, JSONException {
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

    private static String normalizeLinuxDiskFormat(String format) {
        if (format == null) throw new IllegalArgumentException("Disk format is required");
        String f = format.trim().toLowerCase(Locale.US);
        if ("qcow2".equals(f) || "raw".equals(f) || "img".equals(f)) {
            return f;
        }
        throw new IllegalArgumentException("Unsupported Linux disk format: " + format + " (expected qcow2, raw, or img)");
    }

    private static boolean matchesQcow2Magic(byte[] b) {
        for (int i = 0; i < QCOW2_MAGIC.length; i++) {
            if (b[i] != QCOW2_MAGIC[i]) return false;
        }
        return true;
    }
}
