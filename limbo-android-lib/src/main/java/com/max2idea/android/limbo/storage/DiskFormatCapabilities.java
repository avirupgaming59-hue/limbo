/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import com.max2idea.android.limbo.security.PathSecurity;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Authoritative QEMU disk-format capability matrix and header-level integrity inspector.
 *
 * <p>Covers genuine QEMU-supported formats: QCOW2, RAW, IMG (alias for RAW), VDI, and VMDK.
 * Honestly distinguishes which formats support internal snapshots, dynamic growth,
 * backing files, and safe resizing. Never fakes compatibility.
 */
public final class DiskFormatCapabilities {

    private static final byte[] QCOW2_MAGIC = new byte[]{'Q', 'F', 'I', (byte) 0xFB};
    private static final byte[] VMDK_KDMV_MAGIC = new byte[]{'K', 'D', 'M', 'V'};
    private static final byte[] VDI_SIG_LE = new byte[]{0x7F, 0x10, (byte) 0xDA, (byte) 0xBE};

    public static final class FormatSpec {
        public final String id;
        public final String qemuDriver;
        public final boolean supportsDynamicAllocation;
        public final boolean supportsFixedPreallocation;
        public final boolean supportsInternalSnapshots;
        public final boolean supportsBackingFiles;
        public final boolean supportsGrowResize;
        public final boolean supportsShrinkResize;
        public final boolean requiresQemuImgToCreate;
        public final String limitationNote;

        public FormatSpec(String id,
                          String qemuDriver,
                          boolean supportsDynamicAllocation,
                          boolean supportsFixedPreallocation,
                          boolean supportsInternalSnapshots,
                          boolean supportsBackingFiles,
                          boolean supportsGrowResize,
                          boolean supportsShrinkResize,
                          boolean requiresQemuImgToCreate,
                          String limitationNote) {
            this.id = id;
            this.qemuDriver = qemuDriver;
            this.supportsDynamicAllocation = supportsDynamicAllocation;
            this.supportsFixedPreallocation = supportsFixedPreallocation;
            this.supportsInternalSnapshots = supportsInternalSnapshots;
            this.supportsBackingFiles = supportsBackingFiles;
            this.supportsGrowResize = supportsGrowResize;
            this.supportsShrinkResize = supportsShrinkResize;
            this.requiresQemuImgToCreate = requiresQemuImgToCreate;
            this.limitationNote = limitationNote;
        }
    }

    public static final class IntegrityReport {
        public enum Status {
            OK,
            MISSING,
            EMPTY,
            ISO_NOT_DISK,
            UNSAFE_PATH,
            CORRUPTED_HEADER,
            FORMAT_MISMATCH
        }

        public final Status status;
        public final String detectedFormat;
        public final long sizeBytes;
        public final String message;

        public IntegrityReport(Status status, String detectedFormat, long sizeBytes, String message) {
            this.status = status;
            this.detectedFormat = detectedFormat == null ? "unknown" : detectedFormat;
            this.sizeBytes = sizeBytes;
            this.message = message == null ? "" : message;
        }

        public boolean isHealthy() {
            return status == Status.OK;
        }
    }

    private static final Map<String, FormatSpec> SPECS;

    static {
        Map<String, FormatSpec> map = new LinkedHashMap<>();
        map.put("qcow2", new FormatSpec(
                "qcow2", "qcow2",
                true, true, true, true, true, false, true,
                "Supports dynamic/preallocated allocation, backing chains, and genuine QEMU internal snapshots. Online/offline shrinking via qemu-img resize is not supported; convert to smaller image instead."
        ));
        map.put("raw", new FormatSpec(
                "raw", "raw",
                true, true, false, false, true, true, false,
                "Raw flat image. Supports sparse creation on POSIX filesystems or fixed allocation. Does NOT support internal snapshots or backing chains; use external backups or convert to qcow2."
        ));
        map.put("img", new FormatSpec(
                "img", "raw",
                true, true, false, false, true, true, false,
                "IMG is handled by QEMU using the 'raw' block driver. Does NOT support internal snapshots or backing chains."
        ));
        map.put("vdi", new FormatSpec(
                "vdi", "vdi",
                true, true, false, false, false, false, true,
                "VirtualBox VDI format. Requires qemu-img for creation. QEMU internal snapshots and in-place resize are NOT reliably supported on VDI; convert to qcow2 for snapshots/resize."
        ));
        map.put("vmdk", new FormatSpec(
                "vmdk", "vmdk",
                true, false, false, true, false, false, true,
                "VMware VMDK format. Requires qemu-img for creation. QEMU does NOT support internal snapshots or in-place resize on VMDK; convert to qcow2 for snapshots/resize."
        ));
        SPECS = Collections.unmodifiableMap(map);
    }

    private DiskFormatCapabilities() {
    }

    public static FormatSpec getSpec(String format) {
        if (format == null) return null;
        return SPECS.get(format.trim().toLowerCase(Locale.US));
    }

    public static Map<String, FormatSpec> getAllSpecs() {
        return SPECS;
    }

    public static boolean isSupportedFormat(String format) {
        return getSpec(format) != null;
    }

    public static String toQemuDriver(String format) {
        FormatSpec s = getSpec(format);
        if (s == null) {
            throw new IllegalArgumentException("Unsupported disk format: " + format);
        }
        return s.qemuDriver;
    }

    /**
     * Detects disk image format from magic header bytes (falling back to extension for raw/img).
     */
    public static String detectFormat(File file) {
        if (file == null || !file.isFile() || file.length() <= 0) {
            return "unknown";
        }
        long len = file.length();
        try {
            if (len >= 4 && hasBytesAt(file, 0L, QCOW2_MAGIC)) {
                return "qcow2";
            }
            if (len >= 68 && hasBytesAt(file, 0x40L, VDI_SIG_LE)) {
                return "vdi";
            }
            if ((len >= 4 && hasBytesAt(file, 0L, VMDK_KDMV_MAGIC))
                    || (len >= 21 && hasBytesAt(file, 0L, "# Disk DescriptorFile".getBytes(StandardCharsets.US_ASCII)))) {
                return "vmdk";
            }
        } catch (IOException ex) {
            return "unknown";
        }
        String name = file.getName().toLowerCase(Locale.US);
        if (name.endsWith(".img")) return "img";
        if (name.endsWith(".raw")) return "raw";
        if (name.endsWith(".qcow2")) return "qcow2";
        if (name.endsWith(".vdi")) return "vdi";
        if (name.endsWith(".vmdk")) return "vmdk";
        return "raw";
    }

    /**
     * Inspects a disk file's path safety, existence, non-zero size, non-ISO extension,
     * and header magic consistency against the declared format.
     */
    public static IntegrityReport inspectImage(File file, String declaredFormat) {
        if (file == null || file.getPath().trim().isEmpty()) {
            return new IntegrityReport(IntegrityReport.Status.MISSING, "unknown", 0L, "Disk path is empty");
        }
        if (file.getName().toLowerCase(Locale.US).endsWith(".iso")) {
            return new IntegrityReport(IntegrityReport.Status.ISO_NOT_DISK, "iso", 0L,
                    "ISO optical media cannot be used as a writable virtual disk");
        }
        if (!PathSecurity.isSafeBackingChainPath(file.getAbsolutePath())) {
            return new IntegrityReport(IntegrityReport.Status.UNSAFE_PATH, "unknown", 0L,
                    "Unsafe disk image path rejected: " + file.getAbsolutePath());
        }
        if (!file.isFile()) {
            return new IntegrityReport(IntegrityReport.Status.MISSING, "unknown", 0L,
                    "Disk file not found: " + file.getAbsolutePath());
        }
        long len = file.length();
        if (len <= 0) {
            return new IntegrityReport(IntegrityReport.Status.EMPTY, "unknown", 0L,
                    "Disk file is empty (0 bytes)");
        }

        String targetFmt = (declaredFormat == null || declaredFormat.trim().isEmpty())
                ? detectFormat(file) : declaredFormat.trim().toLowerCase(Locale.US);
        if (!isSupportedFormat(targetFmt)) {
            return new IntegrityReport(IntegrityReport.Status.FORMAT_MISMATCH, targetFmt, len,
                    "Unsupported declared disk format: " + targetFmt);
        }

        try {
            if ("qcow2".equals(targetFmt)) {
                if (len < 8 || !hasBytesAt(file, 0L, QCOW2_MAGIC)) {
                    return new IntegrityReport(IntegrityReport.Status.CORRUPTED_HEADER, "unknown", len,
                            "QCOW2 header magic mismatch (expected QFI\\xfb)");
                }
                return new IntegrityReport(IntegrityReport.Status.OK, "qcow2", len, "QCOW2 header valid");
            }
            if ("vdi".equals(targetFmt)) {
                if (len < 68 || !hasBytesAt(file, 0x40L, VDI_SIG_LE)) {
                    return new IntegrityReport(IntegrityReport.Status.CORRUPTED_HEADER, "unknown", len,
                            "VDI signature mismatch at offset 0x40 (expected 0xBEDA107F)");
                }
                return new IntegrityReport(IntegrityReport.Status.OK, "vdi", len, "VDI header valid");
            }
            if ("vmdk".equals(targetFmt)) {
                boolean kdmv = len >= 4 && hasBytesAt(file, 0L, VMDK_KDMV_MAGIC);
                boolean desc = len >= 21 && hasBytesAt(file, 0L,
                        "# Disk DescriptorFile".getBytes(StandardCharsets.US_ASCII));
                if (!kdmv && !desc) {
                    return new IntegrityReport(IntegrityReport.Status.CORRUPTED_HEADER, "unknown", len,
                            "VMDK header invalid (expected KDMV or # Disk DescriptorFile)");
                }
                return new IntegrityReport(IntegrityReport.Status.OK, "vmdk", len, "VMDK header valid");
            }
            // RAW / IMG: warn if container magic strongly contradicts raw declaration
            if (len >= 4 && hasBytesAt(file, 0L, QCOW2_MAGIC)) {
                return new IntegrityReport(IntegrityReport.Status.FORMAT_MISMATCH, "qcow2", len,
                        "File contains QCOW2 header magic but is declared as " + targetFmt);
            }
            return new IntegrityReport(IntegrityReport.Status.OK, targetFmt, len, "Raw/IMG disk file readable");
        } catch (IOException ex) {
            return new IntegrityReport(IntegrityReport.Status.CORRUPTED_HEADER, "unknown", len,
                    "Failed reading disk header: " + ex.getMessage());
        }
    }

    private static boolean hasBytesAt(File file, long offset, byte[] expected) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(offset);
            byte[] buf = new byte[expected.length];
            raf.readFully(buf);
            return Arrays.equals(buf, expected);
        }
    }
}
