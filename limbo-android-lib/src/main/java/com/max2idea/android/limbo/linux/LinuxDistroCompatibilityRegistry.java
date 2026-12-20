/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

import com.max2idea.android.limbo.catalog.OsCatalogModels;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Compatibility registry for the 14 Phase 3 Linux distributions.
 *
 * <p>Strictly honest: NO distribution is marked {@code installationVerified} or
 * {@code installedBootVerified} without real execution evidence. Tracks architecture,
 * media availability, firmware, serial console compatibility, and installer caveats.
 */
public final class LinuxDistroCompatibilityRegistry {

    public enum SupportLevel {
        UNKNOWN,
        COMPATIBLE_UNTESTED,
        PARTIAL,
        REQUIRES_BOOT_PARAM,
        UNSUPPORTED,
        VERIFIED
    }

    public enum FirmwareRequirement {
        BIOS,
        UEFI_AAVMF,
        UEFI_OVMF,
        UEFI_OR_BIOS
    }

    public static final class DistroEntry {
        public final String osId;
        public final String displayName;
        public final List<OsCatalogModels.CpuArch> availableArchitectures;
        public final OsCatalogModels.MediaType mediaType;
        public final SupportLevel isoBootCompatibility;
        public final FirmwareRequirement arm64Firmware;
        public final FirmwareRequirement x86_64Firmware;
        public final SupportLevel serialConsoleCompatibility;
        public final String arm64KernelConsoleArg;
        public final String x86_64KernelConsoleArg;
        public final String installerLimitations;
        public final boolean installationVerified;
        public final boolean installedBootVerified;

        public DistroEntry(String osId,
                           String displayName,
                           List<OsCatalogModels.CpuArch> availableArchitectures,
                           OsCatalogModels.MediaType mediaType,
                           SupportLevel isoBootCompatibility,
                           FirmwareRequirement arm64Firmware,
                           FirmwareRequirement x86_64Firmware,
                           SupportLevel serialConsoleCompatibility,
                           String arm64KernelConsoleArg,
                           String x86_64KernelConsoleArg,
                           String installerLimitations,
                           boolean installationVerified,
                           boolean installedBootVerified) {
            this.osId = osId.toLowerCase(Locale.US);
            this.displayName = displayName;
            this.availableArchitectures = Collections.unmodifiableList(new ArrayList<>(availableArchitectures));
            this.mediaType = mediaType;
            this.isoBootCompatibility = isoBootCompatibility;
            this.arm64Firmware = arm64Firmware;
            this.x86_64Firmware = x86_64Firmware;
            this.serialConsoleCompatibility = serialConsoleCompatibility;
            this.arm64KernelConsoleArg = arm64KernelConsoleArg == null ? "" : arm64KernelConsoleArg;
            this.x86_64KernelConsoleArg = x86_64KernelConsoleArg == null ? "" : x86_64KernelConsoleArg;
            this.installerLimitations = installerLimitations == null ? "" : installerLimitations;
            this.installationVerified = installationVerified;
            this.installedBootVerified = installedBootVerified;
        }

        public boolean supportsArch(OsCatalogModels.CpuArch arch) {
            return arch != null && availableArchitectures.contains(arch);
        }

        public FirmwareRequirement firmwareFor(OsCatalogModels.CpuArch arch) {
            if (arch == OsCatalogModels.CpuArch.ARM64) {
                return arm64Firmware;
            }
            if (arch == OsCatalogModels.CpuArch.X86_64) {
                return x86_64Firmware;
            }
            return FirmwareRequirement.BIOS;
        }

        public String recommendedConsoleArg(OsCatalogModels.CpuArch arch) {
            return arch == OsCatalogModels.CpuArch.ARM64 ? arm64KernelConsoleArg : x86_64KernelConsoleArg;
        }
    }

    private static final Map<String, DistroEntry> ENTRIES;

    static {
        Map<String, DistroEntry> m = new LinkedHashMap<>();
        register(m, new DistroEntry(
                "debian", "Debian",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.NETINSTALL_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.REQUIRES_BOOT_PARAM,
                "console=ttyAMA0,115200", "console=ttyS0,115200",
                "Netinst ISO requires guest internet; serial console may need GRUB boot parameter selection.",
                false, false));

        register(m, new DistroEntry(
                "ubuntu", "Ubuntu",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.INSTALLER_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.COMPATIBLE_UNTESTED,
                "console=ttyAMA0,115200", "console=ttyS0,115200",
                "Use Server ISO for serial console; Desktop ISO expects graphical display and higher RAM (>=2 GB).",
                false, false));

        register(m, new DistroEntry(
                "kali", "Kali Linux",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.INSTALLER_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.REQUIRES_BOOT_PARAM,
                "console=ttyAMA0,115200", "console=ttyS0,115200",
                "Large installer ISO; text-mode serial install requires selecting serial console in boot menu.",
                false, false));

        register(m, new DistroEntry(
                "arch", "Arch Linux",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.LIVE_ISO,
                SupportLevel.PARTIAL,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.REQUIRES_BOOT_PARAM,
                "", "console=ttyS0,115200",
                "Official upstream ISO is x86_64 only (no ARM64 ISO). Boot menu defaults to VGA unless serial is selected.",
                false, false));

        register(m, new DistroEntry(
                "fedora", "Fedora",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.NETINSTALL_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OVMF,
                SupportLevel.REQUIRES_BOOT_PARAM,
                "console=ttyAMA0,115200 inst.text", "console=ttyS0,115200 inst.text",
                "Requires inst.text and serial console param; Anaconda needs >=1 GB RAM (tight on low-end Android).",
                false, false));

        register(m, new DistroEntry(
                "alpine", "Alpine Linux",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.INSTALLER_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.COMPATIBLE_UNTESTED,
                "console=ttyAMA0,115200", "console=ttyS0,115200",
                "Use alpine-virt ISO (never minirootfs tarball). Lightweight candidate (>=256 MB RAM); not yet device-verified.",
                false, false));

        register(m, new DistroEntry(
                "opensuse", "openSUSE",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.NETINSTALL_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OVMF,
                SupportLevel.REQUIRES_BOOT_PARAM,
                "console=ttyAMA0,115200 textmode=1", "console=ttyS0,115200 textmode=1",
                "YaST requires textmode=1 and serial console parameter; needs guest networking for NET ISO.",
                false, false));

        register(m, new DistroEntry(
                "manjaro", "Manjaro",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.LIVE_ISO,
                SupportLevel.PARTIAL,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.UNKNOWN,
                "", "console=ttyS0,115200",
                "Portal-only manual download; live desktop ISO oriented toward GUI installer (Calamares), poor fit for serial-only.",
                false, false));

        register(m, new DistroEntry(
                "gentoo", "Gentoo",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.INSTALLER_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.REQUIRES_BOOT_PARAM,
                "console=ttyAMA0,115200", "console=ttyS0,115200",
                "Minimal install CD ISO is CLI-friendly but manual; compiling packages under TCG is very slow.",
                false, false));

        register(m, new DistroEntry(
                "void", "Void Linux",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.LIVE_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.REQUIRES_BOOT_PARAM,
                "console=ttyAMA0,115200", "console=ttyS0,115200",
                "Use base live ISO (exclude ROOTFS tarball). Serial console may need explicit kernel cmdline.",
                false, false));

        register(m, new DistroEntry(
                "linuxmint", "Linux Mint",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.LIVE_ISO,
                SupportLevel.PARTIAL,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.UNKNOWN,
                "", "console=ttyS0,115200",
                "Portal-only manual download; x86_64 desktop GUI ISO (Ubiquity) is not designed for terminal-only install.",
                false, false));

        register(m, new DistroEntry(
                "rocky", "Rocky Linux",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.INSTALLER_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OVMF,
                SupportLevel.REQUIRES_BOOT_PARAM,
                "console=ttyAMA0,115200 inst.text", "console=ttyS0,115200 inst.text",
                "Requires inst.text + serial console argument; boot ISO needs guest network and >=1 GB RAM.",
                false, false));

        register(m, new DistroEntry(
                "almalinux", "AlmaLinux",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.INSTALLER_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OVMF,
                SupportLevel.REQUIRES_BOOT_PARAM,
                "console=ttyAMA0,115200 inst.text", "console=ttyS0,115200 inst.text",
                "Requires inst.text + serial console argument; boot ISO needs guest network and >=1 GB RAM.",
                false, false));

        register(m, new DistroEntry(
                "nixos", "NixOS",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                OsCatalogModels.MediaType.INSTALLER_ISO,
                SupportLevel.COMPATIBLE_UNTESTED,
                FirmwareRequirement.UEFI_AAVMF, FirmwareRequirement.UEFI_OR_BIOS,
                SupportLevel.COMPATIBLE_UNTESTED,
                "console=ttyAMA0,115200", "console=ttyS0,115200",
                "Minimal ISO is CLI-oriented; Nix evaluation/build requires substantial RAM and disk on low-end ARM64.",
                false, false));

        ENTRIES = Collections.unmodifiableMap(m);
    }

    private LinuxDistroCompatibilityRegistry() {
    }

    private static void register(Map<String, DistroEntry> map, DistroEntry entry) {
        map.put(entry.osId, entry);
    }

    public static DistroEntry get(String osId) {
        if (osId == null) {
            return null;
        }
        return ENTRIES.get(osId.trim().toLowerCase(Locale.US));
    }

    public static List<DistroEntry> getAll() {
        return Collections.unmodifiableList(new ArrayList<>(ENTRIES.values()));
    }
}
