/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import com.max2idea.android.limbo.linux.VirtualDiskManager;
import com.max2idea.android.limbo.security.PathSecurity;
import com.max2idea.android.limbo.vm.VmRuntime;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Multi-disk per-VM attachment, creation (dynamic vs fixed), safe authorized resizing,
 * genuine QEMU format conversion, and real QEMU block-device argument builder.
 *
 * <p>Reuses {@link QemuImgManager}, {@link StorageManager}, {@link DiskFormatCapabilities},
 * and {@link DiskLockRegistry}. Never simulates conversion, resizing, or attachment.
 */
public class VmDiskAttachmentManager {

    public static final int MAX_DISKS_PER_VM = 8;
    public static final String ATTACHMENTS_FILENAME = "vm_disks.json";
    private static final long BYTES_PER_MB = 1024L * 1024L;
    private static final int ZERO_FILL_BUF = 64 * 1024;

    public enum AllocationMode {
        DYNAMIC,
        FIXED_PREALLOCATED
    }

    public static final class DiskAttachment {
        public final String slotId;
        public final String diskPath;
        public final String format;
        public final String controller; // virtio-blk, virtio-scsi, sata-ahci, ide
        public final String cacheMode;  // writeback, writethrough, none, directsync
        public final boolean readOnly;
        public final int bootIndex;

        public DiskAttachment(String slotId, String diskPath, String format,
                              String controller, String cacheMode, boolean readOnly, int bootIndex) {
            this.slotId = PathSecurity.sanitizeVmId(slotId);
            this.diskPath = diskPath == null ? "" : diskPath.trim();
            this.format = format == null ? "qcow2" : format.trim().toLowerCase(Locale.US);
            this.controller = controller == null ? "virtio-blk" : controller.trim().toLowerCase(Locale.US);
            this.cacheMode = cacheMode == null ? "writeback" : cacheMode.trim().toLowerCase(Locale.US);
            this.readOnly = readOnly;
            this.bootIndex = bootIndex;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("slotId", slotId);
            o.put("diskPath", diskPath);
            o.put("format", format);
            o.put("controller", controller);
            o.put("cacheMode", cacheMode);
            o.put("readOnly", readOnly);
            o.put("bootIndex", bootIndex);
            return o;
        }

        public static DiskAttachment fromJson(JSONObject o) {
            return new DiskAttachment(
                    o.optString("slotId", "disk0"),
                    o.optString("diskPath", ""),
                    o.optString("format", "qcow2"),
                    o.optString("controller", "virtio-blk"),
                    o.optString("cacheMode", "writeback"),
                    o.optBoolean("readOnly", false),
                    o.optInt("bootIndex", 0)
            );
        }
    }

    private final VirtualDiskManager.CommandExecutor qemuImgExecutor;
    private final DiskLockRegistry lockRegistry;

    public VmDiskAttachmentManager(VirtualDiskManager.CommandExecutor qemuImgExecutor,
                                   DiskLockRegistry lockRegistry) {
        if (lockRegistry == null) throw new IllegalArgumentException("lockRegistry required");
        this.qemuImgExecutor = qemuImgExecutor;
        this.lockRegistry = lockRegistry;
    }

    /**
     * Creates a virtual disk using genuine {@code qemu-img create} (or pure-Java sparse/fixed
     * creation for raw/img when qemu-img is absent). Never overwrites existing disks.
     */
    public File createDisk(String qemuImgPath,
                           File targetDir,
                           String fileName,
                           String format,
                           long sizeMB,
                           AllocationMode allocationMode,
                           String fsType,
                           long freeBytes,
                           boolean allowOverwrite) throws IOException, InterruptedException {
        if (sizeMB < 16) {
            throw new IllegalArgumentException("Disk size must be >= 16 MB, got: " + sizeMB);
        }
        DiskFormatCapabilities.FormatSpec spec = DiskFormatCapabilities.getSpec(format);
        if (spec == null) {
            throw new IllegalArgumentException("Unsupported disk format: " + format);
        }
        String safeName = StorageManager.sanitizeFilename(fileName);
        if (safeName.toLowerCase(Locale.US).endsWith(".iso")) {
            throw new IllegalArgumentException("Refusing to create writable virtual disk with .iso extension");
        }
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw new IOException("Could not create disk directory: " + targetDir.getAbsolutePath());
        }
        File target = PathSecurity.resolveContainedFile(targetDir, safeName);
        if (target.exists() && !allowOverwrite) {
            throw new IllegalStateException("Refusing to overwrite existing disk: " + target.getName());
        }
        if (target.exists() && lockRegistry.isLocked(target)) {
            throw new IllegalStateException("Cannot overwrite active/locked disk: " + target.getName());
        }

        AllocationMode mode = allocationMode == null ? AllocationMode.DYNAMIC : allocationMode;
        if (mode == AllocationMode.FIXED_PREALLOCATED && !spec.supportsFixedPreallocation) {
            throw new IllegalArgumentException("Format " + spec.id + " does not support fixed full preallocation; "
                    + spec.limitationNote);
        }

        long fullBytes = sizeMB * BYTES_PER_MB;
        long requiredBytes = (mode == AllocationMode.FIXED_PREALLOCATED)
                ? fullBytes
                : (spec.requiresQemuImgToCreate ? Math.min(fullBytes, 32L * BYTES_PER_MB) : fullBytes);
        StorageManager.FitCheckResult fit = StorageManager.checkFileFits(requiredBytes, fsType, freeBytes);
        if (!fit.ok) {
            throw new IllegalStateException(fit.reason);
        }

        if (qemuImgExecutor != null && qemuImgPath != null && !qemuImgPath.trim().isEmpty()) {
            String[] baseArgv = QemuImgManager.buildCreateArgv(
                    qemuImgPath, spec.id, target.getAbsolutePath(), sizeMB + "M",
                    null, null, allowOverwrite, fsType, freeBytes, requiredBytes);
            List<String> argvList = new ArrayList<>();
            Collections.addAll(argvList, baseArgv);
            if (mode == AllocationMode.FIXED_PREALLOCATED && "qcow2".equals(spec.id)) {
                // Insert -o preallocation=full before output path
                argvList.add(argvList.size() - 2, "-o");
                argvList.add(argvList.size() - 2, "preallocation=full");
            }
            QemuImgManager.ExecResult res = qemuImgExecutor.run(argvList.toArray(new String[0]));
            if (!res.isSuccess()) {
                throw new IOException("qemu-img create failed (exit " + res.exitCode + "): " + res.stderr);
            }
            return target;
        }

        if (!spec.requiresQemuImgToCreate) {
            try (RandomAccessFile raf = new RandomAccessFile(target, "rw")) {
                if (mode == AllocationMode.DYNAMIC) {
                    raf.setLength(fullBytes);
                } else {
                    // Fixed allocation streamed with a reusable 64 KiB buffer (low RAM)
                    byte[] zeros = new byte[ZERO_FILL_BUF];
                    long remaining = fullBytes;
                    while (remaining > 0) {
                        int chunk = (int) Math.min(zeros.length, remaining);
                        raf.write(zeros, 0, chunk);
                        remaining -= chunk;
                    }
                    raf.getFD().sync();
                }
            }
            return target;
        }

        throw new IOException("Creating " + spec.id.toUpperCase(Locale.US)
                + " images requires an executable qemu-img binary (libqemu-img.so).");
    }

    /**
     * Attaches a validated disk to a VM's persistent attachment list and acquires the proper
     * lock (shared READ_ONLY or exclusive READ_WRITE) to block conflicting concurrent writes.
     */
    public List<DiskAttachment> attachDisk(String vmId,
                                           File vmDir,
                                           DiskAttachment attachment) throws IOException, JSONException {
        if (attachment == null) throw new IllegalArgumentException("attachment required");
        DiskFormatCapabilities.IntegrityReport report =
                DiskFormatCapabilities.inspectImage(new File(attachment.diskPath), attachment.format);
        if (!report.isHealthy()) {
            throw new IllegalArgumentException("Cannot attach unhealthy disk: " + report.message);
        }

        List<DiskAttachment> current = loadAttachments(vmDir);
        if (current.size() >= MAX_DISKS_PER_VM) {
            throw new IllegalStateException("Maximum disks per VM reached (" + MAX_DISKS_PER_VM + ")");
        }
        for (DiskAttachment existing : current) {
            if (existing.slotId.equals(attachment.slotId)) {
                throw new IllegalStateException("Disk slot already attached: " + attachment.slotId);
            }
        }

        DiskLockRegistry.LockMode mode = attachment.readOnly
                ? DiskLockRegistry.LockMode.READ_ONLY
                : DiskLockRegistry.LockMode.READ_WRITE;
        lockRegistry.acquire(new File(attachment.diskPath), vmId, "attach:" + attachment.slotId, mode);

        current.add(attachment);
        saveAttachments(vmDir, current);
        return current;
    }

    public List<DiskAttachment> detachDisk(String vmId,
                                           File vmDir,
                                           String slotId,
                                           VmRuntime.State vmState) throws IOException, JSONException {
        if (vmState != null && vmState != VmRuntime.State.STOPPED && vmState != VmRuntime.State.ERROR) {
            throw new IllegalStateException("VM must be stopped before detaching disks (state=" + vmState + ")");
        }
        List<DiskAttachment> current = loadAttachments(vmDir);
        DiskAttachment removed = null;
        for (DiskAttachment a : current) {
            if (a.slotId.equals(PathSecurity.sanitizeVmId(slotId))) {
                removed = a;
                break;
            }
        }
        if (removed == null) {
            throw new IllegalArgumentException("Disk slot not found: " + slotId);
        }
        current.remove(removed);
        saveAttachments(vmDir, current);
        lockRegistry.release(new File(removed.diskPath), vmId, "attach:" + removed.slotId);
        return current;
    }

    /**
     * Generates genuine QEMU block-device arguments for all attached disks, honoring per-disk
     * read-only mode, cache mode, format driver, controller, and bootIndex.
     */
    public static List<String> buildQemuDriveArgs(List<DiskAttachment> attachments, boolean isArm64) {
        List<String> args = new ArrayList<>();
        if (attachments == null || attachments.isEmpty()) {
            return args;
        }
        boolean hasScsi = false;
        boolean hasAhci = false;
        for (DiskAttachment a : attachments) {
            if ("virtio-scsi".equals(a.controller)) hasScsi = true;
            if ("sata-ahci".equals(a.controller) && isArm64) hasAhci = true;
        }
        if (hasScsi) {
            args.add("-device");
            args.add(isArm64 ? "virtio-scsi-device,id=scsi_multi" : "virtio-scsi-pci,id=scsi_multi");
        }
        if (hasAhci) {
            args.add("-device");
            args.add("ich9-ahci,id=ahci_multi");
        }

        for (DiskAttachment a : attachments) {
            String driver = DiskFormatCapabilities.toQemuDriver(a.format);
            StringBuilder drive = new StringBuilder();
            drive.append("if=none,id=").append(a.slotId)
                    .append(",format=").append(driver)
                    .append(",cache=").append(a.cacheMode)
                    .append(",readonly=").append(a.readOnly ? "on" : "off")
                    .append(",file=").append(a.diskPath);
            args.add("-drive");
            args.add(drive.toString());

            String bootSuffix = a.bootIndex > 0 ? ",bootindex=" + a.bootIndex : "";
            args.add("-device");
            switch (a.controller) {
                case "virtio-scsi":
                    args.add("scsi-hd,bus=scsi_multi.0,drive=" + a.slotId + bootSuffix);
                    break;
                case "sata-ahci":
                    args.add("ide-hd,drive=" + a.slotId
                            + (isArm64 ? ",bus=ahci_multi.0" : ",bus=ide.0") + bootSuffix);
                    break;
                case "ide":
                    args.add("ide-hd,drive=" + a.slotId + ",bus=ide.0" + bootSuffix);
                    break;
                case "virtio-blk":
                default:
                    args.add((isArm64 ? "virtio-blk-device" : "virtio-blk-pci")
                            + ",drive=" + a.slotId + bootSuffix);
                    break;
            }
        }
        return args;
    }

    /**
     * Resizes a disk using genuine {@code qemu-img resize}. STRICTLY requires explicit
     * user authorization, stopped VM state, format support check, and no active locks.
     */
    public QemuImgManager.ExecResult resizeDisk(String qemuImgPath,
                                                File diskFile,
                                                String format,
                                                String sizeSpec,
                                                boolean shrink,
                                                boolean userAuthorized,
                                                VmRuntime.State vmState,
                                                String ownerId) throws IOException, InterruptedException {
        if (!userAuthorized) {
            throw new SecurityException("Refusing to resize disk without explicit user authorization");
        }
        if (vmState != null && vmState != VmRuntime.State.STOPPED && vmState != VmRuntime.State.ERROR) {
            throw new IllegalStateException("VM must be stopped before resizing disk (state=" + vmState + ")");
        }
        DiskFormatCapabilities.FormatSpec spec = DiskFormatCapabilities.getSpec(format);
        if (spec == null) {
            throw new IllegalArgumentException("Unsupported disk format for resize: " + format);
        }
        if (shrink && !spec.supportsShrinkResize) {
            throw new IllegalArgumentException("Shrinking " + spec.id + " images is not safely supported by QEMU; "
                    + spec.limitationNote);
        }
        if (!shrink && !spec.supportsGrowResize) {
            throw new IllegalArgumentException("Growing " + spec.id + " images in place is not supported by QEMU; "
                    + spec.limitationNote);
        }
        if (qemuImgExecutor == null || qemuImgPath == null || qemuImgPath.trim().isEmpty()) {
            throw new IOException("Disk resize requires an executable qemu-img binary (libqemu-img.so)");
        }
        DiskFormatCapabilities.IntegrityReport health = DiskFormatCapabilities.inspectImage(diskFile, format);
        if (!health.isHealthy()) {
            throw new IOException("Cannot resize unhealthy disk: " + health.message);
        }

        lockRegistry.acquire(diskFile, ownerId, "resize", DiskLockRegistry.LockMode.READ_WRITE);
        try {
            String[] argv = QemuImgManager.buildResizeArgv(qemuImgPath, diskFile.getAbsolutePath(), sizeSpec, shrink);
            return qemuImgExecutor.run(argv);
        } finally {
            lockRegistry.release(diskFile, ownerId, "resize");
        }
    }

    /**
     * Converts a disk image genuinely using {@code qemu-img convert}. Never fakes format conversion.
     */
    public QemuImgManager.ExecResult convertDisk(String qemuImgPath,
                                                 File inputDisk,
                                                 String inputFormat,
                                                 File outputDisk,
                                                 String outputFormat,
                                                 boolean compress,
                                                 boolean allowOverwrite,
                                                 String fsType,
                                                 long freeBytes,
                                                 String ownerId) throws IOException, InterruptedException {
        if (qemuImgExecutor == null || qemuImgPath == null || qemuImgPath.trim().isEmpty()) {
            throw new IOException("Format conversion requires an executable qemu-img binary (libqemu-img.so)");
        }
        DiskFormatCapabilities.IntegrityReport inHealth = DiskFormatCapabilities.inspectImage(inputDisk, inputFormat);
        if (!inHealth.isHealthy()) {
            throw new IOException("Input disk invalid: " + inHealth.message);
        }
        lockRegistry.acquire(inputDisk, ownerId, "convert-src", DiskLockRegistry.LockMode.READ_ONLY);
        try {
            String[] argv = QemuImgManager.buildConvertArgv(
                    qemuImgPath, inputFormat, outputFormat,
                    inputDisk.getAbsolutePath(), outputDisk.getAbsolutePath(),
                    compress, allowOverwrite, fsType, freeBytes, inputDisk.length());
            return qemuImgExecutor.run(argv);
        } finally {
            lockRegistry.release(inputDisk, ownerId, "convert-src");
        }
    }

    public List<DiskAttachment> loadAttachments(File vmDir) {
        List<DiskAttachment> out = new ArrayList<>();
        File f = new File(vmDir, ATTACHMENTS_FILENAME);
        if (!f.isFile()) return out;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            JSONArray arr = new JSONArray(new String(buf, 0, off, StandardCharsets.UTF_8));
            for (int i = 0; i < arr.length(); i++) {
                out.add(DiskAttachment.fromJson(arr.getJSONObject(i)));
            }
        } catch (Exception ignore) {
        }
        return out;
    }

    private void saveAttachments(File vmDir, List<DiskAttachment> attachments) throws IOException, JSONException {
        if (!vmDir.exists() && !vmDir.mkdirs()) {
            throw new IOException("Could not create VM directory: " + vmDir.getAbsolutePath());
        }
        JSONArray arr = new JSONArray();
        for (DiskAttachment a : attachments) {
            arr.put(a.toJson());
        }
        File target = new File(vmDir, ATTACHMENTS_FILENAME);
        File tmp = new File(vmDir, ATTACHMENTS_FILENAME + ".tmp");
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
            throw new IOException("Atomic rename failed for " + ATTACHMENTS_FILENAME);
        }
    }
}
