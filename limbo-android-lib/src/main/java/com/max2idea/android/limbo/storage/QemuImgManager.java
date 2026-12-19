/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import android.content.Context;

import com.max2idea.android.limbo.security.PathSecurity;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Safe qemu-img argv builder and executor (no shell invocation).
 * Supports qcow2, raw, img, vdi, and vmdk with overwrite, FAT32,
 * backing-chain, and nativeLibraryDir executable validation.
 */
public final class QemuImgManager {

    private static final String QEMU_IMG_BINARY_NAME = "libqemu-img.so";
    private static final Set<String> SUPPORTED_FORMATS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList("qcow2", "raw", "img", "vdi", "vmdk")));

    private QemuImgManager() {
    }

    public static final class ExecResult {
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        public ExecResult(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
        }

        public boolean isSuccess() {
            return exitCode == 0;
        }
    }

    public static String normalizeFormat(String format) {
        if (format == null) {
            throw new IllegalArgumentException("Disk image format is required");
        }
        String f = format.trim().toLowerCase(Locale.US);
        if (!SUPPORTED_FORMATS.contains(f)) {
            throw new IllegalArgumentException("Unsupported disk image format: " + format);
        }
        return f.equals("img") ? "raw" : f;
    }

    public static File resolveQemuImgBinary(Context context) {
        String nativeLibDir = context.getApplicationInfo().nativeLibraryDir;
        if (nativeLibDir == null || nativeLibDir.trim().isEmpty()) {
            return null;
        }
        File bin = new File(nativeLibDir, QEMU_IMG_BINARY_NAME);
        if (bin.exists() && bin.canExecute()) {
            return bin;
        }
        File alt = new File(nativeLibDir, "qemu-img");
        return (alt.exists() && alt.canExecute()) ? alt : null;
    }

    public static void validateExecutableInNativeLibDir(File binary, File nativeLibDir) throws IOException {
        if (binary == null || nativeLibDir == null) {
            throw new SecurityException("qemu-img binary or nativeLibraryDir is null");
        }
        String canonicalLib = nativeLibDir.getCanonicalPath();
        String canonicalBin = binary.getCanonicalPath();
        String prefix = canonicalLib.endsWith(File.separator) ? canonicalLib : canonicalLib + File.separator;
        if (!canonicalBin.startsWith(prefix)) {
            throw new SecurityException("Refusing to execute qemu-img outside nativeLibraryDir: " + canonicalBin);
        }
        if (!binary.exists() || !binary.canExecute()) {
            throw new IOException("qemu-img binary not found or not executable: " + canonicalBin);
        }
    }

    public static void validateImagePath(String path) {
        if (!PathSecurity.isSafeBackingChainPath(path)) {
            throw new SecurityException("Unsafe image or backing-chain path rejected: " + path);
        }
    }

    public static String[] buildCreateArgv(String qemuImgPath, String format, String outputPath,
                                           String sizeSpec, String backingFilePath,
                                           String backingFormat, boolean allowOverwrite,
                                           String fsType, long freeBytes, long estimatedSizeBytes) {
        String fmt = normalizeFormat(format);
        validateImagePath(outputPath);
        if (sizeSpec == null || !sizeSpec.matches("^[1-9][0-9]*[KMGTPkmgtp]?$")) {
            throw new IllegalArgumentException("Invalid disk size spec: " + sizeSpec);
        }
        File outFile = new File(outputPath);
        if (outFile.exists() && !allowOverwrite) {
            throw new IllegalStateException("Refusing to overwrite existing disk image: " + outputPath);
        }
        if (estimatedSizeBytes >= 0) {
            StorageManager.FitCheckResult fit = StorageManager.checkFileFits(estimatedSizeBytes, fsType, freeBytes);
            if (!fit.ok) {
                throw new IllegalStateException(fit.reason);
            }
        }

        List<String> argv = new ArrayList<>();
        argv.add(qemuImgPath);
        argv.add("create");
        argv.add("-f");
        argv.add(fmt);
        if (backingFilePath != null && !backingFilePath.trim().isEmpty()) {
            validateImagePath(backingFilePath);
            argv.add("-b");
            argv.add(backingFilePath.trim());
            if (backingFormat != null && !backingFormat.trim().isEmpty()) {
                argv.add("-F");
                argv.add(normalizeFormat(backingFormat));
            }
        }
        argv.add(outputPath);
        argv.add(sizeSpec.toUpperCase(Locale.US));
        return argv.toArray(new String[0]);
    }

    public static String[] buildConvertArgv(String qemuImgPath, String inputFormat, String outputFormat,
                                            String inputPath, String outputPath, boolean compress,
                                            boolean allowOverwrite, String fsType,
                                            long freeBytes, long estimatedSizeBytes) {
        String inFmt = normalizeFormat(inputFormat);
        String outFmt = normalizeFormat(outputFormat);
        validateImagePath(inputPath);
        validateImagePath(outputPath);
        File outFile = new File(outputPath);
        if (outFile.exists() && !allowOverwrite) {
            throw new IllegalStateException("Refusing to overwrite existing destination image: " + outputPath);
        }
        if (estimatedSizeBytes >= 0) {
            StorageManager.FitCheckResult fit = StorageManager.checkFileFits(estimatedSizeBytes, fsType, freeBytes);
            if (!fit.ok) {
                throw new IllegalStateException(fit.reason);
            }
        }
        List<String> argv = new ArrayList<>();
        argv.add(qemuImgPath);
        argv.add("convert");
        if (compress && "qcow2".equals(outFmt)) {
            argv.add("-c");
        }
        argv.add("-f");
        argv.add(inFmt);
        argv.add("-O");
        argv.add(outFmt);
        argv.add(inputPath);
        argv.add(outputPath);
        return argv.toArray(new String[0]);
    }

    public static String[] buildResizeArgv(String qemuImgPath, String imagePath, String sizeDeltaOrTarget,
                                           boolean shrink) {
        validateImagePath(imagePath);
        if (sizeDeltaOrTarget == null || !sizeDeltaOrTarget.matches("^[+-]?[1-9][0-9]*[KMGTPkmgtp]?$")) {
            throw new IllegalArgumentException("Invalid resize argument: " + sizeDeltaOrTarget);
        }
        List<String> argv = new ArrayList<>();
        argv.add(qemuImgPath);
        argv.add("resize");
        if (shrink) {
            argv.add("--shrink");
        }
        argv.add(imagePath);
        argv.add(sizeDeltaOrTarget.toUpperCase(Locale.US));
        return argv.toArray(new String[0]);
    }

    public static String[] buildInfoArgv(String qemuImgPath, String imagePath, boolean jsonOutput) {
        validateImagePath(imagePath);
        List<String> argv = new ArrayList<>();
        argv.add(qemuImgPath);
        argv.add("info");
        if (jsonOutput) {
            argv.add("--output=json");
        }
        argv.add(imagePath);
        return argv.toArray(new String[0]);
    }

    public static String[] buildSnapshotListArgv(String qemuImgPath, String imagePath) {
        validateImagePath(imagePath);
        return new String[]{qemuImgPath, "snapshot", "-l", imagePath};
    }

    public static String[] buildSnapshotCreateArgv(String qemuImgPath, String imagePath, String tag) {
        validateImagePath(imagePath);
        validateSnapshotTag(tag);
        return new String[]{qemuImgPath, "snapshot", "-c", tag.trim(), imagePath};
    }

    public static String[] buildSnapshotApplyArgv(String qemuImgPath, String imagePath, String tag) {
        validateImagePath(imagePath);
        validateSnapshotTag(tag);
        return new String[]{qemuImgPath, "snapshot", "-a", tag.trim(), imagePath};
    }

    public static String[] buildSnapshotDeleteArgv(String qemuImgPath, String imagePath, String tag) {
        validateImagePath(imagePath);
        validateSnapshotTag(tag);
        return new String[]{qemuImgPath, "snapshot", "-d", tag.trim(), imagePath};
    }

    public static String[] buildCheckBackingChainArgv(String qemuImgPath, String imagePath) {
        validateImagePath(imagePath);
        return new String[]{qemuImgPath, "info", "--backing-chain", "--output=json", imagePath};
    }

    private static void validateSnapshotTag(String tag) {
        if (tag == null || !tag.trim().matches("^[a-zA-Z0-9._-]{1,64}$")) {
            throw new IllegalArgumentException("Invalid snapshot tag: " + tag);
        }
    }

    public static ExecResult execute(Context context, String[] argv) throws IOException, InterruptedException {
        if (argv == null || argv.length == 0) {
            throw new IllegalArgumentException("Empty qemu-img argv");
        }
        File nativeLibDir = new File(context.getApplicationInfo().nativeLibraryDir);
        validateExecutableInNativeLibDir(new File(argv[0]), nativeLibDir);

        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.redirectErrorStream(false);
        Process process = pb.start();

        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        try (BufferedReader outReader = new BufferedReader(new InputStreamReader(process.getInputStream()));
             BufferedReader errReader = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
            String line;
            while ((line = outReader.readLine()) != null) {
                stdout.append(line).append('\n');
            }
            while ((line = errReader.readLine()) != null) {
                stderr.append(line).append('\n');
            }
        }
        int exitCode = process.waitFor();
        return new ExecResult(exitCode, stdout.toString(), stderr.toString());
    }
}
