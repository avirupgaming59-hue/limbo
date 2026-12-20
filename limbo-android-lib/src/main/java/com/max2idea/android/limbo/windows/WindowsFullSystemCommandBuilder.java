/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.windows;

import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.linux.LinuxVmConfig;
import com.max2idea.android.limbo.qemu.QemuArgParser;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;
import com.max2idea.android.limbo.security.NetworkSecurityPolicy;

import java.util.ArrayList;
import java.util.List;

/**
 * Terminal-only full-system QEMU 9.x command builder for Windows ARM64 and x86-64 guests.
 *
 * <p>Extends the Phase 3 Linux architecture without modifying or replacing it. Reuses
 * {@link QemuArgParser}, {@link SshForwardConfig}, and {@link NetworkSecurityPolicy}.
 * Adds Windows-specific handling:
 * <ul>
 *   <li>Windows RTC localtime ({@code -rtc base=localtime})</li>
 *   <li>Dual UEFI {@code pflash} (AAVMF on ARM64, OVMF on x86-64) or legacy SeaBIOS</li>
 *   <li>Separate read-only Windows installer ISO ({@code cd0}) AND optional driver ISO ({@code cd1})</li>
 *   <li>Legacy-safe storage/NIC/USB selection ({@code pc} + {@code IDE} + {@code rtl8139}/{@code e1000} + EHCI)</li>
 *   <li>Strict honesty warnings when Windows requires graphical install or software TCG on Helio P35</li>
 * </ul>
 */
public final class WindowsFullSystemCommandBuilder {

    private WindowsFullSystemCommandBuilder() {
    }

    public static QemuCommandBuilder.BuildResult build(WindowsVmConfig config,
                                                       String qemuBinaryPathOrName,
                                                       String qmpSocketPath,
                                                       String serialSocketPath,
                                                       boolean kvmActuallyAvailable) {
        return build(config, qemuBinaryPathOrName, qmpSocketPath, serialSocketPath, kvmActuallyAvailable, false);
    }

    public static QemuCommandBuilder.BuildResult build(WindowsVmConfig config,
                                                       String qemuBinaryPathOrName,
                                                       String qmpSocketPath,
                                                       String serialSocketPath,
                                                       boolean kvmActuallyAvailable,
                                                       boolean installedGuestBoot) {
        List<String> args = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        if (config == null) {
            errors.add("WindowsVmConfig is null");
            return new QemuCommandBuilder.BuildResult(args, warnings, errors);
        }

        WindowsOsCatalog.WindowsCatalogEntry cat = WindowsOsCatalog.findById(config.windowsOsId);
        errors.addAll(config.validate(cat, kvmActuallyAvailable, installedGuestBoot));
        if (!errors.isEmpty()) {
            return new QemuCommandBuilder.BuildResult(args, warnings, errors);
        }

        // Honest terminal-only compatibility warning (never silently claim GUI Windows works over serial)
        WindowsSerialConsoleSupport.ConsoleAssessment console =
                WindowsSerialConsoleSupport.assessTerminalCompatibility(cat);
        if (console.installStatus == WindowsSerialConsoleSupport.TerminalInstallStatus.TERMINAL_ONLY_INCOMPATIBLE) {
            warnings.add(console.explanation);
        } else if (config.emsSacRequested || console.installStatus == WindowsSerialConsoleSupport.TerminalInstallStatus.REQUIRES_EMS_SAC_OR_UNATTENDED) {
            warnings.add(console.explanation);
        }

        if (cat != null && cat.tpmRecommended) {
            warnings.add(cat.displayName + " recommends TPM 2.0; swtpm is not bundled in this Android build.");
        }
        if (cat != null && cat.secureBootRecommended && config.firmwareType.isUefi()) {
            warnings.add(cat.displayName + " recommends Secure Boot UEFI images; ensure signed OVMF/AAVMF firmware if required.");
        }

        boolean isArm64 = config.architecture == OsCatalogModels.CpuArch.ARM64;
        String binary = (qemuBinaryPathOrName != null && !qemuBinaryPathOrName.trim().isEmpty())
                ? qemuBinaryPathOrName.trim()
                : LinuxVmConfig.defaultQemuBinaryFor(config.architecture);
        args.add(binary);

        // Machine, CPU, SMP, RAM
        args.add("-machine");
        args.add(config.machineType);
        args.add("-cpu");
        args.add(config.cpuModel);
        if (config.cpuCores > 1) {
            args.add("-smp");
            args.add(String.valueOf(config.cpuCores));
        }
        args.add("-m");
        args.add(String.valueOf(config.ramMB));

        // Firmware (BIOS built-in OR UEFI dual pflash with persistent NVRAM vars)
        if (config.firmwareType.isUefi()) {
            if (config.firmwareCodePath.isEmpty()) {
                errors.add("UEFI firmware CODE path is required for " + config.firmwareType);
            } else {
                args.add("-drive");
                args.add("if=pflash,format=raw,readonly=on,file=" + config.firmwareCodePath);
            }
            if (!config.firmwareVarsPath.isEmpty()) {
                args.add("-drive");
                args.add("if=pflash,format=raw,file=" + config.firmwareVarsPath);
            } else {
                warnings.add("No persistent UEFI VARS file attached; Windows EFI boot entries may not persist across reboot.");
            }
        } else if (!config.firmwareCodePath.isEmpty()) {
            args.add("-bios");
            args.add(config.firmwareCodePath);
        }

        // Terminal-only headless display + serial UART redirection (COM1 / PL011)
        args.add("-display");
        args.add("none");
        args.add("-nographic");
        args.add("-monitor");
        args.add("none");
        args.add("-parallel");
        args.add("none");

        if ("tcp".equalsIgnoreCase(config.serialMode)) {
            args.add("-serial");
            args.add(NetworkSecurityPolicy.buildSerialEndpoint(null, 5556, config.lanAccessEnabled, false));
        } else if (serialSocketPath != null && !serialSocketPath.trim().isEmpty()) {
            args.add("-serial");
            args.add(NetworkSecurityPolicy.buildSerialEndpoint(serialSocketPath, 0, false, true));
        } else {
            args.add("-serial");
            args.add("stdio");
        }

        // Shared controllers for storage / optical media
        boolean needVirtioScsi = config.storageController == LinuxVmConfig.StorageController.VIRTIO_SCSI
                || (isArm64 && (config.installerIsoAttached || config.driverIsoAttached));
        if (needVirtioScsi) {
            args.add("-device");
            args.add(isArm64 ? "virtio-scsi-device,id=scsi0" : "virtio-scsi-pci,id=scsi0");
        }

        boolean needAhci = config.storageController == LinuxVmConfig.StorageController.SATA_AHCI
                && (isArm64 || "pc".equalsIgnoreCase(config.machineType));
        if (needAhci) {
            args.add("-device");
            args.add("ich9-ahci,id=ahci0");
        }

        // Writable Windows virtual disk (supports qcow2, raw, img->raw, vdi, vmdk)
        if (!config.diskPath.isEmpty()) {
            String fmt = "img".equals(config.diskFormat) ? "raw" : config.diskFormat;
            args.add("-drive");
            args.add("if=none,id=osdisk0,format=" + fmt + ",cache=writeback,file=" + config.diskPath);

            int diskBootIndex = config.bootOrder == LinuxVmConfig.BootOrder.ISO_FIRST ? 2 : 1;
            switch (config.storageController) {
                case VIRTIO_SCSI:
                    args.add("-device");
                    args.add("scsi-hd,bus=scsi0.0,drive=osdisk0,bootindex=" + diskBootIndex);
                    break;
                case SATA_AHCI:
                    args.add("-device");
                    args.add("ide-hd,drive=osdisk0,bootindex=" + diskBootIndex
                            + (needAhci ? ",bus=ahci0.0" : ",bus=ide.0"));
                    break;
                case IDE:
                    args.add("-device");
                    args.add("ide-hd,drive=osdisk0,bus=ide.0,bootindex=" + diskBootIndex);
                    break;
                case VIRTIO_BLK:
                default:
                    args.add("-device");
                    args.add((isArm64 ? "virtio-blk-device" : "virtio-blk-pci")
                            + ",drive=osdisk0,bootindex=" + diskBootIndex);
                    break;
            }
        }

        // Separate read-only Windows installation ISO (cd0)
        if (config.installerIsoAttached && !config.installerIsoPath.isEmpty()) {
            args.add("-drive");
            args.add("if=none,id=cd0,media=cdrom,readonly=on,file=" + config.installerIsoPath);
            int cdBootIndex = config.bootOrder == LinuxVmConfig.BootOrder.ISO_FIRST ? 1 : 2;
            args.add("-device");
            if (isArm64) {
                args.add("scsi-cd,bus=scsi0.0,drive=cd0,bootindex=" + cdBootIndex);
            } else {
                args.add("ide-cd,drive=cd0,bootindex=" + cdBootIndex);
            }
        }

        // Separate read-only driver ISO (cd1, e.g., user-provided virtio-win.iso)
        if (config.driverIsoAttached && !config.driverIsoPath.isEmpty()) {
            args.add("-drive");
            args.add("if=none,id=cd1,media=cdrom,readonly=on,file=" + config.driverIsoPath);
            args.add("-device");
            if (isArm64) {
                args.add("scsi-cd,bus=scsi0.0,drive=cd1");
            } else {
                args.add("ide-cd,drive=cd1");
            }
        }

        // Boot order hint for x86-64 BIOS/SeaBIOS/QEMU
        if (!isArm64) {
            args.add("-boot");
            args.add("order=" + config.bootOrder.qemuBootArg + ",menu=on");
        }

        // USB input controller (EHCI for legacy Win7/Vista/XP/2008; XHCI for modern Win 8+/ARM64)
        if (config.usbKeyboardEnabled || config.usbTabletEnabled) {
            boolean useLegacyEhci = !isArm64 && cat != null && cat.legacyUsbEhciRecommended;
            args.add("-device");
            args.add(useLegacyEhci ? "usb-ehci,id=usb0" : "qemu-xhci,id=usb0");
            if (config.usbKeyboardEnabled) {
                args.add("-device");
                args.add("usb-kbd,bus=usb0.0");
            }
            if (config.usbTabletEnabled) {
                args.add("-device");
                args.add("usb-tablet,bus=usb0.0");
            }
        }

        // Optional VirtIO RNG (only when explicitly enabled; avoids missing-driver Device Manager alerts)
        if (config.virtioRngEnabled) {
            args.add("-object");
            args.add("rng-random,filename=/dev/urandom,id=rng0");
            args.add("-device");
            args.add((isArm64 ? "virtio-rng-device" : "virtio-rng-pci") + ",rng=rng0");
            if (!config.driverIsoAttached) {
                warnings.add("virtio-rng enabled without driver ISO attached; guest may show an unknown device until drivers are installed.");
            }
        }

        // User-mode SLIRP networking (no root required) + optional isolation & loopback-only default hostfwd
        if (config.networkEnabled) {
            StringBuilder netdev = new StringBuilder("user,id=net0");
            if (config.networkIsolated) {
                netdev.append(",restrict=on");
            } else if (!config.hostForwarding.isEmpty()) {
                try {
                    List<SshForwardConfig.ForwardRule> rules =
                            SshForwardConfig.parseAndValidate(config.hostForwarding, config.lanAccessEnabled);
                    for (SshForwardConfig.ForwardRule rule : rules) {
                        netdev.append(",").append(rule.toQemuHostFwdArg());
                    }
                } catch (IllegalArgumentException ex) {
                    errors.add(ex.getMessage());
                }
            }
            args.add("-netdev");
            args.add(netdev.toString());
            args.add("-device");
            args.add(config.nicModel + ",netdev=net0");
            if (WindowsDriverManager.isVirtioNic(config.nicModel) && !config.driverIsoAttached) {
                warnings.add("VirtIO NIC selected without driver ISO attached; Windows may lack network connectivity until virtio-win drivers are loaded.");
            }
        } else {
            args.add("-net");
            args.add("none");
        }

        // Isolated per-VM QMP control socket
        if (qmpSocketPath != null && !qmpSocketPath.trim().isEmpty()) {
            args.add("-qmp");
            args.add(NetworkSecurityPolicy.buildQmpEndpoint(qmpSocketPath, 0, false, true));
        }

        // Windows expects localtime RTC
        args.add("-rtc");
        args.add("base=localtime");
        args.add("-overcommit");
        args.add("mem-lock=off");
        args.add("-nodefaults");

        // Validate and append extra QEMU args (rejects shell injection, traversal, protected overrides)
        if (!config.additionalQemuArgs.isEmpty()) {
            QemuArgParser.ParseResult parsed = QemuArgParser.parse(config.additionalQemuArgs, false);
            warnings.addAll(parsed.warnings);
            errors.addAll(parsed.errors);
            args.addAll(parsed.args);
        }

        // Enforce acceleration LAST so custom args cannot bypass TCG/KVM verification
        args.add("-accel");
        if (config.accelerationMode == LinuxVmConfig.AccelerationMode.KVM && kvmActuallyAvailable) {
            args.add(LinuxVmConfig.AccelerationMode.KVM.qemuAccelArg);
        } else {
            if (config.accelerationMode == LinuxVmConfig.AccelerationMode.KVM) {
                warnings.add("KVM unavailable; falling back to TCG software emulation.");
            }
            args.add(config.accelerationMode == LinuxVmConfig.AccelerationMode.TCG_MULTI
                    ? LinuxVmConfig.AccelerationMode.TCG_MULTI.qemuAccelArg
                    : LinuxVmConfig.AccelerationMode.TCG_SINGLE.qemuAccelArg);
        }

        if (!isArm64) {
            warnings.add("Windows x86-64 emulation on ARM64 Android (e.g., Helio P35 / OPPO CPH2269) uses software TCG and may be extremely slow.");
        }
        if (cat != null && config.ramMB < cat.minInstallResources.ramMB) {
            warnings.add("Configured RAM (" + config.ramMB + " MB) is below " + cat.displayName
                    + " recommended minimum (" + cat.minInstallResources.ramMB + " MB).");
        }

        return new QemuCommandBuilder.BuildResult(args, warnings, errors);
    }
}
