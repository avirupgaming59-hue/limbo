/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.qemu.QemuArgParser;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;
import com.max2idea.android.limbo.security.NetworkSecurityPolicy;

import java.util.ArrayList;
import java.util.List;

/**
 * Terminal-only full-system QEMU 9.x command builder for genuine ARM64 and x86-64 Linux
 * ISO installation and installed-system boot.
 *
 * <p>Reuses {@link QemuArgParser}, {@link SshForwardConfig}, and {@link NetworkSecurityPolicy}.
 * Adds full-system features not present in legacy {@link QemuCommandBuilder}:
 * <ul>
 *   <li>Separate read-only ISO/CD-ROM attachment ({@code virtio-scsi} / {@code ide-cd})</li>
 *   <li>Persistent UEFI NVRAM via dual {@code pflash} drives (AAVMF for ARM64, OVMF for x86-64)</li>
 *   <li>Explicit {@code -boot order=d|c|cd} selection for installer vs installed disk boot</li>
 *   <li>Selectable storage controllers ({@code virtio-blk}, {@code virtio-scsi}, {@code sata-ahci}, {@code ide})</li>
 *   <li>Strict TCG fallback unless {@code kvmActuallyAvailable} is verified</li>
 * </ul>
 */
public final class LinuxFullSystemCommandBuilder {

    private LinuxFullSystemCommandBuilder() {
    }

    public static QemuCommandBuilder.BuildResult build(LinuxVmConfig config,
                                                       String qemuBinaryPathOrName,
                                                       String qmpSocketPath,
                                                       String serialSocketPath,
                                                       boolean kvmActuallyAvailable) {
        List<String> args = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        if (config == null) {
            errors.add("LinuxVmConfig is null");
            return new QemuCommandBuilder.BuildResult(args, warnings, errors);
        }
        errors.addAll(config.validate(kvmActuallyAvailable));
        if (!errors.isEmpty()) {
            return new QemuCommandBuilder.BuildResult(args, warnings, errors);
        }

        boolean isArm64 = config.guestArchitecture == OsCatalogModels.CpuArch.ARM64;
        String binary = (qemuBinaryPathOrName != null && !qemuBinaryPathOrName.trim().isEmpty())
                ? qemuBinaryPathOrName.trim()
                : LinuxVmConfig.defaultQemuBinaryFor(config.guestArchitecture);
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
                warnings.add("No persistent UEFI VARS file attached; guest EFI boot entries may not persist across reboot.");
            }
        } else if (!config.firmwareCodePath.isEmpty()) {
            args.add("-bios");
            args.add(config.firmwareCodePath);
        }

        // Terminal-only headless display + serial UART console
        args.add("-display");
        args.add("none");
        args.add("-nographic");
        args.add("-monitor");
        args.add("none");
        args.add("-parallel");
        args.add("none");

        if ("tcp".equalsIgnoreCase(config.serialMode)) {
            args.add("-serial");
            args.add(NetworkSecurityPolicy.buildSerialEndpoint(null, 5555, config.lanAccessEnabled, false));
        } else if (serialSocketPath != null && !serialSocketPath.trim().isEmpty()) {
            args.add("-serial");
            args.add(NetworkSecurityPolicy.buildSerialEndpoint(serialSocketPath, 0, false, true));
        } else {
            args.add("-serial");
            args.add("stdio");
        }

        // Shared SCSI controller if needed by disk or ARM64 virt CD-ROM
        boolean needVirtioScsi = config.storageController == LinuxVmConfig.StorageController.VIRTIO_SCSI
                || (isArm64 && config.isoAttached);
        if (needVirtioScsi) {
            args.add("-device");
            args.add(isArm64 ? "virtio-scsi-device,id=scsi0" : "virtio-scsi-pci,id=scsi0");
        }

        // Writable virtual disk attachment (never an ISO)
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
                    if (isArm64) {
                        args.add("-device");
                        args.add("ich9-ahci,id=ahci0");
                    }
                    args.add("-device");
                    args.add("ide-hd,drive=osdisk0,bootindex=" + diskBootIndex
                            + (isArm64 ? ",bus=ahci0.0" : ",bus=ide.0"));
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

        // Read-only installation ISO attachment (detached cleanly when booting installed guest)
        if (config.isoAttached && !config.isoPath.isEmpty()) {
            args.add("-drive");
            args.add("if=none,id=cd0,media=cdrom,readonly=on,file=" + config.isoPath);
            int cdBootIndex = config.bootOrder == LinuxVmConfig.BootOrder.ISO_FIRST ? 1 : 2;
            args.add("-device");
            if (isArm64) {
                args.add("scsi-cd,bus=scsi0.0,drive=cd0,bootindex=" + cdBootIndex);
            } else {
                args.add("ide-cd,drive=cd0,bootindex=" + cdBootIndex);
            }
        }

        // Boot order hint for BIOS/SeaBIOS/QEMU
        if (!isArm64) {
            args.add("-boot");
            args.add("order=" + config.bootOrder.qemuBootArg + ",menu=on");
        }

        // Entropy device (QEMU 9.x rng-random object + virtio-rng)
        args.add("-object");
        args.add("rng-random,filename=/dev/urandom,id=rng0");
        args.add("-device");
        args.add((isArm64 ? "virtio-rng-device" : "virtio-rng-pci") + ",rng=rng0");

        // User-mode SLIRP networking (no root required) + optional isolation & safe hostfwd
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
            args.add((isArm64 ? "virtio-net-device" : "virtio-net-pci") + ",netdev=net0");
        } else {
            args.add("-net");
            args.add("none");
        }

        // Isolated per-VM QMP control socket
        if (qmpSocketPath != null && !qmpSocketPath.trim().isEmpty()) {
            args.add("-qmp");
            args.add(NetworkSecurityPolicy.buildQmpEndpoint(qmpSocketPath, 0, false, true));
        }

        args.add("-overcommit");
        args.add("mem-lock=off");
        args.add("-rtc");
        args.add("base=utc");
        args.add("-nodefaults");

        // Validate and append extra QEMU args (rejects shell injection, protected overrides, traversal)
        if (!config.additionalQemuArgs.isEmpty()) {
            QemuArgParser.ParseResult parsed = QemuArgParser.parse(config.additionalQemuArgs, false);
            warnings.addAll(parsed.warnings);
            errors.addAll(parsed.errors);
            args.addAll(parsed.args);
        }

        // Acceleration enforced LAST so custom args cannot bypass TCG/KVM verification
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
            warnings.add("x86-64 emulation on ARM64 Android uses software TCG unless KVM is verified; performance is limited on low-end devices.");
        }

        return new QemuCommandBuilder.BuildResult(args, warnings, errors);
    }
}
