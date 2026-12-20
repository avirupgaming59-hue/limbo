/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.qemu;

import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.security.NetworkSecurityPolicy;
import com.max2idea.android.limbo.security.PathSecurity;
import com.max2idea.android.limbo.vm.VmProfile;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java modern QEMU 9.x command-line builder supporting:
 * - Headless serial virtualization (-display none / -nographic / isolated UART sockets)
 * - TCG-only mobile acceleration (no KVM dependency)
 * - VirtIO storage, network, RNG, and 9P shared folders
 * - AAVMF/OVMF/EDK2 UEFI firmware + direct kernel/initrd/append boot
 * - Loopback-only QMP & SLIRP host forwarding defaults
 */
public final class QemuCommandBuilder {

    public static final class BuildResult {
        public final List<String> args;
        public final List<String> warnings;
        public final List<String> errors;

        public BuildResult(List<String> args, List<String> warnings, List<String> errors) {
            this.args = args;
            this.warnings = warnings;
            this.errors = errors;
        }

        public String[] toArray() {
            return args.toArray(new String[0]);
        }

        public boolean isValid() {
            return errors.isEmpty();
        }
    }

    private QemuCommandBuilder() {
    }

    public static BuildResult build(VmProfile profile,
                                    String qemuBinaryName,
                                    String baseRomDir,
                                    String qmpSocketPath,
                                    String serialSocketPath,
                                    String stagedSharedFolderPath,
                                    boolean enableMttcg) {
        List<String> args = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        if (profile == null) {
            errors.add("VM profile is null");
            return new BuildResult(args, warnings, errors);
        }
        errors.addAll(profile.validate());
        if (!errors.isEmpty()) {
            return new BuildResult(args, warnings, errors);
        }

        String arch = normalizeArch(profile.architecture);
        args.add(qemuBinaryName != null ? qemuBinaryName : defaultQemuLibrary(arch));

        // Machine, CPU, SMP, RAM
        String machineType = profile.machineType;
        if (machineType != null && !machineType.isEmpty() && !"Default".equalsIgnoreCase(machineType)) {
            String machErr = validateMachineType(arch, machineType);
            if (machErr != null) {
                errors.add(machErr);
            } else {
                args.add("-machine");
                args.add(machineType);
            }
        } else if ("arm64".equals(arch)) {
            args.add("-machine");
            args.add("virt");
        }

        String cpuModel = profile.cpuModel;
        if (cpuModel != null && !cpuModel.isEmpty() && !"Default".equalsIgnoreCase(cpuModel)) {
            args.add("-cpu");
            args.add(cpuModel);
        } else if ("arm64".equals(arch)) {
            args.add("-cpu");
            args.add("cortex-a53");
        }

        if (profile.cpuCores > 1) {
            args.add("-smp");
            args.add(String.valueOf(profile.cpuCores));
        }

        args.add("-m");
        args.add(String.valueOf(profile.ramMB));

        // Headless serial console configuration
        if (profile.headless) {
            args.add("-display");
            args.add("none");
            args.add("-nographic");
            args.add("-monitor");
            args.add("none");
            args.add("-parallel");
            args.add("none");

            if ("tcp".equalsIgnoreCase(profile.serialMode)) {
                args.add("-serial");
                args.add(NetworkSecurityPolicy.buildSerialEndpoint(null, 5555, profile.lanAccessEnabled, false));
            } else if (serialSocketPath != null && !serialSocketPath.trim().isEmpty()) {
                args.add("-serial");
                args.add(NetworkSecurityPolicy.buildSerialEndpoint(serialSocketPath, 0, false, true));
            } else {
                args.add("-serial");
                args.add("stdio");
            }
        }

        // UEFI / Firmware validation and attachment
        if (profile.firmware != null && !profile.firmware.trim().isEmpty()) {
            String fwErr = validateFirmwareArch(arch, profile.firmware);
            if (fwErr != null) {
                errors.add(fwErr);
            } else {
                args.add("-bios");
                args.add(profile.firmware.trim());
            }
        }

        // Direct kernel boot
        if (profile.kernel != null && !profile.kernel.trim().isEmpty()) {
            args.add("-kernel");
            args.add(profile.kernel.trim());
        }
        if (profile.initrd != null && !profile.initrd.trim().isEmpty()) {
            args.add("-initrd");
            args.add(profile.initrd.trim());
        }
        String effectiveAppend = profile.kernelArgs != null ? profile.kernelArgs.trim() : "";
        if (profile.headless && profile.kernel != null && !profile.kernel.trim().isEmpty()
                && !effectiveAppend.contains("console=")) {
            String defaultConsole = defaultSerialConsoleParam(arch);
            effectiveAppend = effectiveAppend.isEmpty() ? defaultConsole : effectiveAppend + " " + defaultConsole;
        }
        if (!effectiveAppend.isEmpty()) {
            args.add("-append");
            args.add(effectiveAppend);
        }

        // Storage (VirtIO-blk default for modern profiles)
        String cache = (profile.diskCache != null && !profile.diskCache.isEmpty())
                ? profile.diskCache.toLowerCase() : "writeback";
        if ("unsafe".equals(cache)) {
            warnings.add("diskCache=unsafe enabled: risk of guest data loss on crash or power loss.");
        }
        for (int i = 0; i < profile.diskImages.size(); i++) {
            String diskPath = profile.diskImages.get(i);
            if (diskPath == null || diskPath.trim().isEmpty()) {
                continue;
            }
            if (!PathSecurity.isSafeBackingChainPath(diskPath) && !diskPath.startsWith("content://")) {
                errors.add("Unsafe disk path rejected: " + diskPath);
                continue;
            }
            String driveId = "hd" + i;
            StringBuilder driveArg = new StringBuilder();
            driveArg.append("if=none,id=").append(driveId).append(",file=").append(diskPath.trim());
            if (!"default".equals(cache)) {
                driveArg.append(",cache=").append(cache);
            }
            args.add("-drive");
            args.add(driveArg.toString());

            args.add("-device");
            args.add("arm64".equals(arch) && "virt".equalsIgnoreCase(profile.machineType)
                    ? "virtio-blk-device,drive=" + driveId
                    : "virtio-blk-pci,drive=" + driveId);
        }

        // VirtIO RNG entropy device
        if (profile.virtioRng) {
            args.add("-device");
            args.add("arm64".equals(arch) && "virt".equalsIgnoreCase(profile.machineType)
                    ? "virtio-rng-device"
                    : "virtio-rng-pci");
        }

        // VirtIO-9P shared folder (only accepts verified POSIX staged path, never raw content:// URI)
        if (stagedSharedFolderPath != null && !stagedSharedFolderPath.trim().isEmpty()) {
            if (stagedSharedFolderPath.startsWith("content://")) {
                errors.add("VirtIO-9P requires a staged POSIX directory, not a content:// URI.");
            } else {
                String fsdev = "local,id=fsdev0,path=" + stagedSharedFolderPath.trim()
                        + ",security_model=mapped-xattr"
                        + (profile.sharedFolderReadOnly ? ",readonly=on" : "");
                args.add("-fsdev");
                args.add(fsdev);
                args.add("-device");
                args.add("arm64".equals(arch) && "virt".equalsIgnoreCase(profile.machineType)
                        ? "virtio-9p-device,fsdev=fsdev0,mount_tag=hostshare"
                        : "virtio-9p-pci,fsdev=fsdev0,mount_tag=hostshare");
            }
        }

        // Network (SLIRP loopback-only hostfwd by default)
        if ("user".equalsIgnoreCase(profile.network)) {
            StringBuilder netdev = new StringBuilder("user,id=net0");
            if (profile.hostForwarding != null && !profile.hostForwarding.trim().isEmpty()) {
                try {
                    List<SshForwardConfig.ForwardRule> rules =
                            SshForwardConfig.parseAndValidate(profile.hostForwarding, profile.lanAccessEnabled);
                    for (SshForwardConfig.ForwardRule rule : rules) {
                        netdev.append(",").append(rule.toQemuHostFwdArg());
                    }
                } catch (IllegalArgumentException e) {
                    errors.add(e.getMessage());
                }
            }
            args.add("-netdev");
            args.add(netdev.toString());
            args.add("-device");
            args.add("arm64".equals(arch) && "virt".equalsIgnoreCase(profile.machineType)
                    ? "virtio-net-device,netdev=net0"
                    : "virtio-net-pci,netdev=net0");
        } else {
            args.add("-net");
            args.add("none");
        }

        // Per-VM isolated QMP socket
        if (profile.qmpEnabled && qmpSocketPath != null && !qmpSocketPath.trim().isEmpty()) {
            args.add("-qmp");
            args.add(NetworkSecurityPolicy.buildQmpEndpoint(qmpSocketPath, 0, false, true));
        }

        if (baseRomDir != null && !baseRomDir.trim().isEmpty()) {
            args.add("-L");
            args.add(baseRomDir.trim());
        }

        args.add("-overcommit");
        args.add("mem-lock=off");
        args.add("-rtc");
        args.add("base=localtime");
        args.add("-nodefaults");

        // Parse and append validated extra params
        if (profile.customQemuArgs != null && !profile.customQemuArgs.trim().isEmpty()) {
            QemuArgParser.ParseResult parsed = QemuArgParser.parse(profile.customQemuArgs, false);
            warnings.addAll(parsed.warnings);
            errors.addAll(parsed.errors);
            for (String tok : parsed.args) {
                if ("-enable-kvm".equalsIgnoreCase(tok)) {
                    warnings.add("-enable-kvm in custom args is overridden to TCG-only on unrooted Android.");
                    continue;
                }
                args.add(tok);
            }
        }

        // Always enforce TCG-only last so extra params cannot sneak in -enable-kvm on unrooted Android
        args.add("-accel");
        args.add(enableMttcg ? "tcg,thread=multi" : "tcg,thread=single");

        return new BuildResult(args, warnings, errors);
    }

    public static String defaultSerialConsoleParam(String architecture) {
        String arch = normalizeArch(architecture);
        if ("arm64".equals(arch) || "arm".equals(arch)) {
            return "console=ttyAMA0,115200";
        }
        return "console=ttyS0,115200";
    }

    public static String validateMachineType(String architecture, String machineType) {
        String arch = normalizeArch(architecture);
        String m = machineType == null ? "" : machineType.trim().toLowerCase();
        if (m.isEmpty() || "default".equals(m)) {
            return null;
        }
        String base = m.contains(",") ? m.substring(0, m.indexOf(',')) : m;
        if ("arm64".equals(arch)) {
            if (!"virt".equals(base) && !base.startsWith("virt-")) {
                return "Unsupported machine type '" + machineType + "' for ARM64. Supported: virt.";
            }
            return null;
        }
        if ("x86_64".equals(arch) || "x86".equals(arch)) {
            if (!"pc".equals(base) && !"q35".equals(base) && !base.startsWith("pc-") && !base.startsWith("pc-q35-")) {
                return "Unsupported machine type '" + machineType + "' for " + arch + ". Supported: q35, pc.";
            }
            return null;
        }
        return null;
    }

    public static String validateFirmwareArch(String architecture, String firmwarePath) {
        String arch = normalizeArch(architecture);
        String lower = firmwarePath.toLowerCase();
        if (lower.contains("ovmf") && ("arm64".equals(arch) || "arm".equals(arch))) {
            return "Firmware mismatch: OVMF is x86/x86_64 firmware and cannot boot ARM64 guests. Use AAVMF/QEMU_EFI.fd.";
        }
        if (lower.contains("aavmf") && ("x86".equals(arch) || "x86_64".equals(arch))) {
            return "Firmware mismatch: AAVMF is ARM64 firmware and cannot boot x86/x86_64 guests. Use OVMF.";
        }
        return null;
    }

    public static boolean isUefiFirmwarePath(String firmwarePath) {
        if (firmwarePath == null) return false;
        String lower = firmwarePath.toLowerCase();
        return lower.contains("aavmf") || lower.contains("ovmf") || lower.contains("qemu_efi") || lower.contains("edk2");
    }

    /**
     * Validates both firmware architecture match and actual file presence/readability on disk.
     */
    public static String validateFirmwareFile(String architecture, String firmwarePath) {
        if (firmwarePath == null || firmwarePath.trim().isEmpty()) {
            return "Firmware path is empty.";
        }
        if (!PathSecurity.isSafeBackingChainPath(firmwarePath)) {
            return "Unsafe firmware path rejected: " + firmwarePath;
        }
        String archErr = validateFirmwareArch(architecture, firmwarePath);
        if (archErr != null) {
            return archErr;
        }
        java.io.File f = new java.io.File(firmwarePath.trim());
        if (!f.isFile() || !f.canRead() || f.length() < 16L) {
            return "Firmware image missing, unreadable, or truncated: " + firmwarePath;
        }
        return null;
    }

    private static String normalizeArch(String architecture) {
        if (architecture == null) {
            return "arm64";
        }
        String a = architecture.trim().toLowerCase();
        if (a.contains("aarch64") || a.contains("arm64")) {
            return "arm64";
        }
        if (a.contains("arm")) {
            return "arm";
        }
        if (a.contains("x86_64") || a.contains("amd64")) {
            return "x86_64";
        }
        if (a.contains("i386") || a.contains("x86")) {
            return "x86";
        }
        return a;
    }

    private static String defaultQemuLibrary(String arch) {
        switch (arch) {
            case "arm64":
                return "libqemu-system-aarch64.so";
            case "arm":
                return "libqemu-system-arm.so";
            case "x86":
                return "libqemu-system-i386.so";
            case "x86_64":
            default:
                return "libqemu-system-x86_64.so";
        }
    }
}
