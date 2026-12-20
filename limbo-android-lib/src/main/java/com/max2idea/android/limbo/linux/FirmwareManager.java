/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;
import com.max2idea.android.limbo.security.PathSecurity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Validates BIOS/UEFI firmware images against guest architecture and provisions
 * independent per-VM persistent UEFI variable (NVRAM) files.
 */
public final class FirmwareManager {

    private static final int COPY_BUFFER = 64 * 1024;
    private static final long MIN_VALID_FIRMWARE_BYTES = 16;

    public static final class ValidationResult {
        public final boolean valid;
        public final String message;
        public final File codeFile;
        public final File varsFile;

        private ValidationResult(boolean valid, String message, File codeFile, File varsFile) {
            this.valid = valid;
            this.message = message;
            this.codeFile = codeFile;
            this.varsFile = varsFile;
        }

        public static ValidationResult ok(File codeFile, File varsFile, String message) {
            return new ValidationResult(true, message, codeFile, varsFile);
        }

        public static ValidationResult fail(String message) {
            return new ValidationResult(false, message, null, null);
        }
    }

    private FirmwareManager() {
    }

    /**
     * Validates firmware architecture match, file safety, existence, and non-empty contents.
     * Refuses to silently boot with an incompatible or missing UEFI image.
     */
    public static ValidationResult validate(LinuxVmConfig config) {
        if (config == null) {
            return ValidationResult.fail("LinuxVmConfig is null");
        }
        OsCatalogModels.CpuArch arch = config.guestArchitecture;
        LinuxVmConfig.FirmwareType type = config.firmwareType;

        if (arch == OsCatalogModels.CpuArch.ARM64 && type != LinuxVmConfig.FirmwareType.UEFI_AAVMF) {
            return ValidationResult.fail("ARM64 virt Linux requires UEFI_AAVMF firmware, got: " + type);
        }
        if (arch == OsCatalogModels.CpuArch.X86_64 && type == LinuxVmConfig.FirmwareType.UEFI_AAVMF) {
            return ValidationResult.fail("Incompatible firmware: UEFI_AAVMF cannot boot x86-64 guests");
        }

        // Legacy SeaBIOS for x86-64 uses QEMU's built-in BIOS unless custom path supplied
        if (type == LinuxVmConfig.FirmwareType.BIOS) {
            if (config.firmwareCodePath.isEmpty()) {
                return ValidationResult.ok(null, null, "Using built-in x86-64 SeaBIOS firmware");
            }
            if (!PathSecurity.isSafeBackingChainPath(config.firmwareCodePath)) {
                return ValidationResult.fail("Unsafe BIOS firmware path: " + config.firmwareCodePath);
            }
            File biosFile = new File(config.firmwareCodePath);
            if (!biosFile.isFile() || biosFile.length() < MIN_VALID_FIRMWARE_BYTES) {
                return ValidationResult.fail("BIOS firmware file missing or invalid: " + config.firmwareCodePath);
            }
            return ValidationResult.ok(biosFile, null, "Custom x86-64 BIOS validated");
        }

        // UEFI validation (AAVMF for ARM64, OVMF for x86-64)
        if (config.firmwareCodePath.isEmpty()) {
            return ValidationResult.fail("Missing UEFI firmware CODE file path for " + type);
        }
        if (!PathSecurity.isSafeBackingChainPath(config.firmwareCodePath)) {
            return ValidationResult.fail("Unsafe UEFI CODE path: " + config.firmwareCodePath);
        }
        String archMismatch = QemuCommandBuilder.validateFirmwareArch(
                arch == OsCatalogModels.CpuArch.ARM64 ? "arm64" : "x86_64",
                config.firmwareCodePath);
        if (archMismatch != null) {
            return ValidationResult.fail(archMismatch);
        }
        File codeFile = new File(config.firmwareCodePath);
        if (!codeFile.isFile() || !codeFile.canRead()) {
            return ValidationResult.fail("UEFI firmware CODE image not found or unreadable: " + config.firmwareCodePath);
        }
        if (codeFile.length() < MIN_VALID_FIRMWARE_BYTES) {
            return ValidationResult.fail("UEFI firmware CODE image appears truncated/empty: " + codeFile.length() + " bytes");
        }

        File varsFile = null;
        if (!config.firmwareVarsPath.isEmpty()) {
            if (!PathSecurity.isSafeBackingChainPath(config.firmwareVarsPath)) {
                return ValidationResult.fail("Unsafe UEFI VARS path: " + config.firmwareVarsPath);
            }
            String varsMismatch = QemuCommandBuilder.validateFirmwareArch(
                    arch == OsCatalogModels.CpuArch.ARM64 ? "arm64" : "x86_64",
                    config.firmwareVarsPath);
            if (varsMismatch != null) {
                return ValidationResult.fail(varsMismatch);
            }
            varsFile = new File(config.firmwareVarsPath);
            if (!varsFile.isFile() || !varsFile.canRead()) {
                return ValidationResult.fail("Persistent UEFI VARS file missing or unreadable: " + config.firmwareVarsPath);
            }
        }
        return ValidationResult.ok(codeFile, varsFile, "UEFI firmware validated (" + type + ")");
    }

    /**
     * Provisions an independent writable per-VM UEFI VARS copy from a read-only template.
     * NEVER overwrites an existing VM's persistent UEFI variables (preserves boot entries).
     */
    public static File ensurePerVmVarsFile(File templateVarsFile, File vmDir, String varsFileName) throws IOException {
        if (templateVarsFile == null || !templateVarsFile.isFile()) {
            throw new IOException("UEFI VARS template file not found: " + templateVarsFile);
        }
        if (vmDir == null) {
            throw new IllegalArgumentException("vmDir must not be null");
        }
        if (!vmDir.exists() && !vmDir.mkdirs()) {
            throw new IOException("Could not create VM directory for UEFI VARS: " + vmDir.getAbsolutePath());
        }
        String safeName = (varsFileName == null || varsFileName.trim().isEmpty())
                ? "uefi_vars.fd" : varsFileName.trim();
        File target = PathSecurity.resolveContainedFile(vmDir, safeName);
        if (target.isFile() && target.length() > 0) {
            return target; // Preserve existing guest boot variables
        }
        File tmp = PathSecurity.resolveContainedFile(vmDir, safeName + ".tmp");
        try (FileInputStream in = new FileInputStream(templateVarsFile);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[COPY_BUFFER];
            int read;
            while ((read = in.read(buf)) != -1) {
                out.write(buf, 0, read);
            }
            out.flush();
            out.getFD().sync();
        } catch (IOException ex) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw ex;
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for UEFI VARS file: " + target.getAbsolutePath());
        }
        return target;
    }
}
