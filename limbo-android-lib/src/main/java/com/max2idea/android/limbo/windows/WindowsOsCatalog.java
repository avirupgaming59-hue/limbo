/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.windows;

import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.linux.LinuxVmConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Honest compatibility catalog for official Windows Client, Windows Server, and
 * Windows PE families.
 *
 * <p>Policy guarantees:
 * <ul>
 *   <li>NO invented direct ISO download URLs or fabricated checksums.</li>
 *   <li>NO unauthorized images, modified installers, or activation bypasses.</li>
 *   <li>Honest verification flags: every entry starts unverified for live boot,
 *       installation completion, installed-system boot, and physical Android hardware.</li>
 *   <li>Explicit terminal-only compatibility classification: standard Windows client
 *       installers require graphical interaction and are NEVER falsely claimed to be
 *       installable through a serial terminal alone.</li>
 * </ul>
 */
public final class WindowsOsCatalog {

    public enum WindowsFamily {
        CLIENT,
        SERVER,
        PREINSTALLATION
    }

    public enum FirmwareRequirement {
        UEFI_ONLY,
        UEFI_OR_BIOS,
        BIOS_ONLY;

        public boolean allows(LinuxVmConfig.FirmwareType type) {
            if (type == null) return false;
            switch (this) {
                case UEFI_ONLY:
                    return type.isUefi();
                case BIOS_ONLY:
                    return type == LinuxVmConfig.FirmwareType.BIOS;
                case UEFI_OR_BIOS:
                default:
                    return true;
            }
        }
    }

    public enum ConsoleCompatibility {
        /** Standard Windows GUI installer/desktop requires graphical output; incompatible with terminal-only mode. */
        GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE,
        /** Windows Server supports EMS/SAC after boot/unattended configuration; interactive GUI installer still expects display. */
        EMS_SAC_REQUIRES_CONFIG,
        /** WinPE can expose limited serial/debug console when specifically authored with EMS/serial support. */
        WINPE_SERIAL_LIMITED
    }

    public enum VerificationStatus {
        IMPLEMENTED,
        UNTESTED,
        INCOMPATIBLE_TERMINAL_ONLY
    }

    public enum MediaSourcePolicy {
        /** Legitimate official Microsoft web portal exists, but direct static ISO URLs are dynamic/session-gated. */
        OFFICIAL_PORTAL_OR_USER_ISO,
        /** End-of-life or evaluation media must be supplied by the licensed user. */
        USER_PROVIDED_MEDIA_ONLY
    }

    public static final class ResourceSpec {
        public final int ramMB;
        public final long diskMB;
        public final int cpuCores;

        public ResourceSpec(int ramMB, long diskMB, int cpuCores) {
            this.ramMB = ramMB;
            this.diskMB = diskMB;
            this.cpuCores = cpuCores;
        }
    }

    public static final class WindowsCatalogEntry {
        public final String osId;
        public final String displayName;
        public final WindowsFamily family;
        public final String edition;
        public final String version;
        public final List<OsCatalogModels.CpuArch> supportedArchitectures;
        public final MediaSourcePolicy mediaSourcePolicy;
        public final String officialPortalUrl;
        public final boolean eol;
        public final FirmwareRequirement firmwareRequirement;
        public final ResourceSpec minInstallResources;
        public final ResourceSpec recommendedResources;
        public final String recommendedMachineArm64;
        public final String recommendedMachineX86_64;
        public final LinuxVmConfig.StorageController defaultStorageController;
        public final List<LinuxVmConfig.StorageController> compatibleStorageControllers;
        public final String defaultNicModelX86_64;
        public final List<String> compatibleNicModelsX86_64;
        public final boolean virtioStorageRequiresDriver;
        public final boolean tpmRecommended;
        public final boolean secureBootRecommended;
        public final boolean legacyUsbEhciRecommended;
        public final ConsoleCompatibility consoleCompatibility;
        public final VerificationStatus installationCompatibility;
        public final boolean installerBootVerified;
        public final boolean installationVerified;
        public final boolean installedBootVerified;
        public final boolean deviceVerified;
        public final String driverRequirementsNote;
        public final String notes;

        public WindowsCatalogEntry(String osId,
                                   String displayName,
                                   WindowsFamily family,
                                   String edition,
                                   String version,
                                   List<OsCatalogModels.CpuArch> supportedArchitectures,
                                   MediaSourcePolicy mediaSourcePolicy,
                                   String officialPortalUrl,
                                   boolean eol,
                                   FirmwareRequirement firmwareRequirement,
                                   ResourceSpec minInstallResources,
                                   ResourceSpec recommendedResources,
                                   String recommendedMachineArm64,
                                   String recommendedMachineX86_64,
                                   LinuxVmConfig.StorageController defaultStorageController,
                                   List<LinuxVmConfig.StorageController> compatibleStorageControllers,
                                   String defaultNicModelX86_64,
                                   List<String> compatibleNicModelsX86_64,
                                   boolean virtioStorageRequiresDriver,
                                   boolean tpmRecommended,
                                   boolean secureBootRecommended,
                                   boolean legacyUsbEhciRecommended,
                                   ConsoleCompatibility consoleCompatibility,
                                   VerificationStatus installationCompatibility,
                                   String driverRequirementsNote,
                                   String notes) {
            this.osId = osId.toLowerCase(Locale.US);
            this.displayName = displayName;
            this.family = family;
            this.edition = edition;
            this.version = version;
            this.supportedArchitectures = Collections.unmodifiableList(new ArrayList<>(supportedArchitectures));
            this.mediaSourcePolicy = mediaSourcePolicy;
            this.officialPortalUrl = officialPortalUrl == null ? "" : officialPortalUrl;
            this.eol = eol;
            this.firmwareRequirement = firmwareRequirement;
            this.minInstallResources = minInstallResources;
            this.recommendedResources = recommendedResources;
            this.recommendedMachineArm64 = recommendedMachineArm64 == null ? "" : recommendedMachineArm64;
            this.recommendedMachineX86_64 = recommendedMachineX86_64 == null ? "q35" : recommendedMachineX86_64;
            this.defaultStorageController = defaultStorageController;
            this.compatibleStorageControllers = Collections.unmodifiableList(new ArrayList<>(compatibleStorageControllers));
            this.defaultNicModelX86_64 = defaultNicModelX86_64;
            this.compatibleNicModelsX86_64 = Collections.unmodifiableList(new ArrayList<>(compatibleNicModelsX86_64));
            this.virtioStorageRequiresDriver = virtioStorageRequiresDriver;
            this.tpmRecommended = tpmRecommended;
            this.secureBootRecommended = secureBootRecommended;
            this.legacyUsbEhciRecommended = legacyUsbEhciRecommended;
            this.consoleCompatibility = consoleCompatibility;
            this.installationCompatibility = installationCompatibility;
            // Strictly honest baseline: nothing verified until real QEMU boot/install/device runs occur.
            this.installerBootVerified = false;
            this.installationVerified = false;
            this.installedBootVerified = false;
            this.deviceVerified = false;
            this.driverRequirementsNote = driverRequirementsNote;
            this.notes = notes;
        }

        public boolean supportsArch(OsCatalogModels.CpuArch arch) {
            return arch != null && supportedArchitectures.contains(arch);
        }

        public boolean isLegacyGuest() {
            return osId.equals("windows-xp")
                    || osId.equals("windows-vista")
                    || osId.equals("windows-server-2008");
        }

        public boolean isTerminalOnlyCompatible() {
            return consoleCompatibility != ConsoleCompatibility.GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE;
        }

        public String recommendedMachineFor(OsCatalogModels.CpuArch arch) {
            if (arch == OsCatalogModels.CpuArch.ARM64) {
                return recommendedMachineArm64.isEmpty() ? "virt" : recommendedMachineArm64;
            }
            return recommendedMachineX86_64;
        }

        public OsCatalogModels.OsMediaEntry toOsMediaEntry(OsCatalogModels.CpuArch arch) {
            OsCatalogModels.BootMode bootMode = firmwareRequirement == FirmwareRequirement.UEFI_ONLY
                    ? OsCatalogModels.BootMode.UEFI
                    : (firmwareRequirement == FirmwareRequirement.BIOS_ONLY
                    ? OsCatalogModels.BootMode.LEGACY_BIOS
                    : OsCatalogModels.BootMode.UEFI_OR_BIOS);
            OsCatalogModels.CompatibilityMatrix compat = new OsCatalogModels.CompatibilityMatrix(
                    false,
                    supportsArch(arch) ? OsCatalogModels.CompatibilityLevel.COMPATIBLE_UNTESTED : OsCatalogModels.CompatibilityLevel.INCOMPATIBLE,
                    OsCatalogModels.CompatibilityLevel.COMPATIBLE_UNTESTED,
                    OsCatalogModels.CompatibilityLevel.COMPATIBLE_UNTESTED,
                    isTerminalOnlyCompatible()
                            ? OsCatalogModels.CompatibilityLevel.PARTIAL
                            : OsCatalogModels.CompatibilityLevel.INCOMPATIBLE,
                    false,
                    recommendedMachineFor(arch),
                    arch == OsCatalogModels.CpuArch.ARM64 ? "cortex-a57" : "qemu64",
                    firmwareRequirement == FirmwareRequirement.UEFI_ONLY
                            ? (arch == OsCatalogModels.CpuArch.ARM64 ? "UEFI_AAVMF" : "UEFI_OVMF")
                            : (firmwareRequirement == FirmwareRequirement.BIOS_ONLY ? "BIOS" : "UEFI_OR_BIOS"),
                    notes
            );
            return new OsCatalogModels.OsMediaEntry(
                    osId,
                    displayName,
                    OsCatalogModels.OsFamily.WINDOWS,
                    version,
                    eol ? "eol" : "stable",
                    arch,
                    OsCatalogModels.MediaType.INSTALLER_ISO,
                    "", // Never invent direct Microsoft ISO URLs
                    officialPortalUrl.isEmpty() ? "" : "microsoft.com",
                    officialPortalUrl,
                    Collections.emptyList(),
                    "",
                    -1L,
                    "",
                    "",
                    null,
                    bootMode,
                    new OsCatalogModels.ResourceRequirements(
                            minInstallResources.ramMB,
                            minInstallResources.diskMB,
                            minInstallResources.cpuCores),
                    "",
                    eol,
                    officialPortalUrl.isEmpty()
                            ? OsCatalogModels.SourceVerificationStatus.LICENSE_RESTRICTED
                            : OsCatalogModels.SourceVerificationStatus.OFFICIAL_PORTAL_ONLY,
                    officialPortalUrl.isEmpty()
                            ? OsCatalogModels.MediaAvailabilityStatus.UNAVAILABLE
                            : OsCatalogModels.MediaAvailabilityStatus.PORTAL_ONLY_MANUAL,
                    compat,
                    true,
                    driverRequirementsNote + " " + notes
            );
        }
    }

    private static final Map<String, WindowsCatalogEntry> ENTRIES;

    static {
        Map<String, WindowsCatalogEntry> map = new LinkedHashMap<>();

        // --- Windows Client (7 required) ---
        add(map, new WindowsCatalogEntry(
                "windows-11", "Windows 11", WindowsFamily.CLIENT, "Home / Pro / Enterprise", "24H2+",
                Arrays.asList(OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86_64),
                MediaSourcePolicy.OFFICIAL_PORTAL_OR_USER_ISO,
                "https://www.microsoft.com/software-download/windows11", false,
                FirmwareRequirement.UEFI_ONLY,
                new ResourceSpec(4096, 65536L, 2), new ResourceSpec(4096, 65536L, 4),
                "virt", "q35",
                LinuxVmConfig.StorageController.SATA_AHCI,
                Arrays.asList(LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.VIRTIO_SCSI,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000e", Arrays.asList("e1000e", "e1000", "virtio-net-pci"),
                true, true, true, false,
                ConsoleCompatibility.GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE,
                VerificationStatus.INCOMPATIBLE_TERMINAL_ONLY,
                "VirtIO storage/network require matching signed virtio-win ISO drivers (ARM64/x64); SATA AHCI & e1000e avoid missing-storage-driver failures during install.",
                "Standard Windows 11 installer requires GUI, UEFI, TPM 2.0, and Secure Boot. Not installable through serial terminal alone; 4 GB RAM exceeds low-end OPPO CPH2269 practical headroom."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-10", "Windows 10", WindowsFamily.CLIENT, "Home / Pro / Enterprise", "22H2",
                Arrays.asList(OsCatalogModels.CpuArch.X86_64, OsCatalogModels.CpuArch.ARM64, OsCatalogModels.CpuArch.X86),
                MediaSourcePolicy.OFFICIAL_PORTAL_OR_USER_ISO,
                "https://www.microsoft.com/software-download/windows10ISO", false,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(2048, 32768L, 1), new ResourceSpec(4096, 65536L, 2),
                "virt", "q35",
                LinuxVmConfig.StorageController.SATA_AHCI,
                Arrays.asList(LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.VIRTIO_SCSI,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000e", Arrays.asList("e1000e", "e1000", "rtl8139", "virtio-net-pci"),
                true, false, false, false,
                ConsoleCompatibility.GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE,
                VerificationStatus.INCOMPATIBLE_TERMINAL_ONLY,
                "VirtIO storage/network require virtio-win drivers; SATA AHCI + e1000e work with inbox drivers on x86-64.",
                "Standard Windows 10 desktop installer requires graphical output; incompatible with terminal-only install. ARM64 requires UEFI_AAVMF and compatible ARM64 drivers."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-8.1", "Windows 8.1", WindowsFamily.CLIENT, "Core / Pro", "8.1",
                Arrays.asList(OsCatalogModels.CpuArch.X86_64, OsCatalogModels.CpuArch.X86),
                MediaSourcePolicy.USER_PROVIDED_MEDIA_ONLY,
                "https://www.microsoft.com/software-download/windows8ISO", true,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(2048, 20480L, 1), new ResourceSpec(2048, 40960L, 2),
                "", "q35",
                LinuxVmConfig.StorageController.SATA_AHCI,
                Arrays.asList(LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000", Arrays.asList("e1000", "rtl8139", "virtio-net-pci"),
                true, false, false, false,
                ConsoleCompatibility.GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE,
                VerificationStatus.INCOMPATIBLE_TERMINAL_ONLY,
                "Legacy virtio-win driver package required for VirtIO storage/NIC.",
                "EOL client release; requires user-provided licensed ISO and graphical installer."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-8", "Windows 8", WindowsFamily.CLIENT, "Core / Pro", "8.0",
                Arrays.asList(OsCatalogModels.CpuArch.X86_64, OsCatalogModels.CpuArch.X86),
                MediaSourcePolicy.USER_PROVIDED_MEDIA_ONLY,
                "", true,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(2048, 20480L, 1), new ResourceSpec(2048, 40960L, 2),
                "", "pc",
                LinuxVmConfig.StorageController.IDE,
                Arrays.asList(LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000", Arrays.asList("e1000", "rtl8139", "virtio-net-pci"),
                true, false, false, false,
                ConsoleCompatibility.GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE,
                VerificationStatus.INCOMPATIBLE_TERMINAL_ONLY,
                "Requires legacy virtio-win drivers if VirtIO enabled; IDE/e1000 safest fallback.",
                "EOL release; user-provided media only; graphical installer incompatible with terminal-only mode."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-7", "Windows 7", WindowsFamily.CLIENT, "Home / Pro / Ultimate", "SP1",
                Arrays.asList(OsCatalogModels.CpuArch.X86_64, OsCatalogModels.CpuArch.X86),
                MediaSourcePolicy.USER_PROVIDED_MEDIA_ONLY,
                "", true,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(1024, 16384L, 1), new ResourceSpec(2048, 32768L, 2),
                "", "pc",
                LinuxVmConfig.StorageController.IDE,
                Arrays.asList(LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000", Arrays.asList("e1000", "rtl8139", "virtio-net-pci"),
                true, false, false, true,
                ConsoleCompatibility.GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE,
                VerificationStatus.INCOMPATIBLE_TERMINAL_ONLY,
                "Windows 7 lacks inbox xHCI USB3, NVMe, and VirtIO drivers; prefer pc + IDE + e1000 + EHCI.",
                "EOL release; legacy BIOS recommended (UEFI GOP support in Win 7 SP1 is sensitive). Graphical installer."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-vista", "Windows Vista", WindowsFamily.CLIENT, "Home / Business / Ultimate", "SP2",
                Arrays.asList(OsCatalogModels.CpuArch.X86_64, OsCatalogModels.CpuArch.X86),
                MediaSourcePolicy.USER_PROVIDED_MEDIA_ONLY,
                "", true,
                FirmwareRequirement.BIOS_ONLY,
                new ResourceSpec(1024, 16384L, 1), new ResourceSpec(2048, 32768L, 1),
                "", "pc",
                LinuxVmConfig.StorageController.IDE,
                Arrays.asList(LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.SATA_AHCI),
                "rtl8139", Arrays.asList("rtl8139", "e1000"),
                true, false, false, true,
                ConsoleCompatibility.GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE,
                VerificationStatus.INCOMPATIBLE_TERMINAL_ONLY,
                "No modern VirtIO support recommended; use pc + IDE + rtl8139/e1000.",
                "EOL release; legacy BIOS only; user-provided licensed ISO; graphical installer."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-xp", "Windows XP", WindowsFamily.CLIENT, "Home / Professional", "SP3",
                Arrays.asList(OsCatalogModels.CpuArch.X86, OsCatalogModels.CpuArch.X86_64),
                MediaSourcePolicy.USER_PROVIDED_MEDIA_ONLY,
                "", true,
                FirmwareRequirement.BIOS_ONLY,
                new ResourceSpec(256, 4096L, 1), new ResourceSpec(512, 8192L, 1),
                "", "pc",
                LinuxVmConfig.StorageController.IDE,
                Collections.singletonList(LinuxVmConfig.StorageController.IDE),
                "rtl8139", Arrays.asList("rtl8139", "e1000"),
                true, false, false, true,
                ConsoleCompatibility.GRAPHICAL_ONLY_TERMINAL_INCOMPATIBLE,
                VerificationStatus.INCOMPATIBLE_TERMINAL_ONLY,
                "XP lacks inbox AHCI/SATA, xHCI, and VirtIO drivers; MUST use pc + IDE + rtl8139.",
                "EOL release; BIOS only; user-provided licensed ISO; graphical installer. Note: XP 32-bit requires x86 emulator, not x86_64."
        ));

        // --- Windows Server (8 required) ---
        add(map, new WindowsCatalogEntry(
                "windows-server-2025", "Windows Server 2025", WindowsFamily.SERVER, "Standard / Datacenter / Server Core", "2025",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                MediaSourcePolicy.OFFICIAL_PORTAL_OR_USER_ISO,
                "https://www.microsoft.com/en-us/evalcenter/evaluate-windows-server-2025", false,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(2048, 32768L, 2), new ResourceSpec(4096, 65536L, 4),
                "", "q35",
                LinuxVmConfig.StorageController.SATA_AHCI,
                Arrays.asList(LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.VIRTIO_SCSI,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000e", Arrays.asList("e1000e", "e1000", "virtio-net-pci"),
                true, false, true, false,
                ConsoleCompatibility.EMS_SAC_REQUIRES_CONFIG,
                VerificationStatus.UNTESTED,
                "Attach virtio-win ISO before enabling VirtIO storage/NIC.",
                "Official evaluation portal available; SAC/EMS is NOT active by default on standard setup ISO without unattended/BCD EMS configuration."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-server-2022", "Windows Server 2022", WindowsFamily.SERVER, "Standard / Datacenter / Server Core", "2022",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                MediaSourcePolicy.OFFICIAL_PORTAL_OR_USER_ISO,
                "https://www.microsoft.com/en-us/evalcenter/evaluate-windows-server-2022", false,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(2048, 32768L, 1), new ResourceSpec(4096, 65536L, 2),
                "", "q35",
                LinuxVmConfig.StorageController.SATA_AHCI,
                Arrays.asList(LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.VIRTIO_SCSI,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000e", Arrays.asList("e1000e", "e1000", "virtio-net-pci"),
                true, false, false, false,
                ConsoleCompatibility.EMS_SAC_REQUIRES_CONFIG,
                VerificationStatus.UNTESTED,
                "Attach virtio-win ISO before enabling VirtIO storage/NIC.",
                "Official evaluation portal available; Server Core supports SAC/EMS once enabled via BCD/unattended setup."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-server-2019", "Windows Server 2019", WindowsFamily.SERVER, "Standard / Datacenter / Server Core", "2019",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                MediaSourcePolicy.OFFICIAL_PORTAL_OR_USER_ISO,
                "https://www.microsoft.com/en-us/evalcenter/evaluate-windows-server-2019", false,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(2048, 32768L, 1), new ResourceSpec(4096, 65536L, 2),
                "", "q35",
                LinuxVmConfig.StorageController.SATA_AHCI,
                Arrays.asList(LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.VIRTIO_SCSI,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000e", Arrays.asList("e1000e", "e1000", "virtio-net-pci"),
                true, false, false, false,
                ConsoleCompatibility.EMS_SAC_REQUIRES_CONFIG,
                VerificationStatus.UNTESTED,
                "Attach virtio-win ISO before enabling VirtIO storage/NIC.",
                "Official evaluation portal available; SAC/EMS requires explicit activation in guest BCD or unattended media."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-server-2016", "Windows Server 2016", WindowsFamily.SERVER, "Standard / Datacenter / Server Core", "2016",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                MediaSourcePolicy.OFFICIAL_PORTAL_OR_USER_ISO,
                "https://www.microsoft.com/en-us/evalcenter/evaluate-windows-server-2016", false,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(2048, 32768L, 1), new ResourceSpec(4096, 65536L, 2),
                "", "q35",
                LinuxVmConfig.StorageController.SATA_AHCI,
                Arrays.asList(LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000", Arrays.asList("e1000", "e1000e", "virtio-net-pci"),
                true, false, false, false,
                ConsoleCompatibility.EMS_SAC_REQUIRES_CONFIG,
                VerificationStatus.UNTESTED,
                "Attach virtio-win ISO before enabling VirtIO storage/NIC.",
                "Extended support / evaluation portal; SAC/EMS requires explicit guest configuration."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-server-2012-r2", "Windows Server 2012 R2", WindowsFamily.SERVER, "Standard / Datacenter / Server Core", "2012 R2",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                MediaSourcePolicy.USER_PROVIDED_MEDIA_ONLY,
                "", true,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(1024, 32768L, 1), new ResourceSpec(2048, 40960L, 2),
                "", "q35",
                LinuxVmConfig.StorageController.SATA_AHCI,
                Arrays.asList(LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000", Arrays.asList("e1000", "rtl8139", "virtio-net-pci"),
                true, false, false, false,
                ConsoleCompatibility.EMS_SAC_REQUIRES_CONFIG,
                VerificationStatus.UNTESTED,
                "Legacy virtio-win drivers needed for VirtIO storage/NIC.",
                "EOL server release; user-provided licensed ISO; SAC/EMS requires guest configuration."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-server-2012", "Windows Server 2012", WindowsFamily.SERVER, "Standard / Datacenter / Server Core", "2012",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                MediaSourcePolicy.USER_PROVIDED_MEDIA_ONLY,
                "", true,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(1024, 32768L, 1), new ResourceSpec(2048, 40960L, 2),
                "", "pc",
                LinuxVmConfig.StorageController.IDE,
                Arrays.asList(LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000", Arrays.asList("e1000", "rtl8139", "virtio-net-pci"),
                true, false, false, false,
                ConsoleCompatibility.EMS_SAC_REQUIRES_CONFIG,
                VerificationStatus.UNTESTED,
                "Legacy virtio-win drivers needed for VirtIO; pc + IDE + e1000 safest fallback.",
                "EOL server release; user-provided licensed ISO; SAC/EMS requires guest configuration."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-server-2008-r2", "Windows Server 2008 R2", WindowsFamily.SERVER, "Standard / Enterprise / Server Core", "SP1",
                Collections.singletonList(OsCatalogModels.CpuArch.X86_64),
                MediaSourcePolicy.USER_PROVIDED_MEDIA_ONLY,
                "", true,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(1024, 32768L, 1), new ResourceSpec(2048, 32768L, 2),
                "", "pc",
                LinuxVmConfig.StorageController.IDE,
                Arrays.asList(LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.SATA_AHCI),
                "e1000", Arrays.asList("e1000", "rtl8139"),
                true, false, false, true,
                ConsoleCompatibility.EMS_SAC_REQUIRES_CONFIG,
                VerificationStatus.UNTESTED,
                "Prefer pc + IDE + e1000 + EHCI; no inbox xHCI/VirtIO drivers.",
                "EOL server release; legacy BIOS recommended; user-provided licensed ISO."
        ));
        add(map, new WindowsCatalogEntry(
                "windows-server-2008", "Windows Server 2008", WindowsFamily.SERVER, "Standard / Enterprise", "SP2",
                Arrays.asList(OsCatalogModels.CpuArch.X86_64, OsCatalogModels.CpuArch.X86),
                MediaSourcePolicy.USER_PROVIDED_MEDIA_ONLY,
                "", true,
                FirmwareRequirement.BIOS_ONLY,
                new ResourceSpec(1024, 16384L, 1), new ResourceSpec(2048, 32768L, 1),
                "", "pc",
                LinuxVmConfig.StorageController.IDE,
                Arrays.asList(LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.SATA_AHCI),
                "rtl8139", Arrays.asList("rtl8139", "e1000"),
                true, false, false, true,
                ConsoleCompatibility.EMS_SAC_REQUIRES_CONFIG,
                VerificationStatus.UNTESTED,
                "Use pc + IDE + rtl8139/e1000 + EHCI; modern VirtIO drivers not recommended.",
                "EOL server release; BIOS only; user-provided licensed ISO."
        ));

        // --- Preinstallation Environment ---
        add(map, new WindowsCatalogEntry(
                "windows-pe", "Windows PE (ADK)", WindowsFamily.PREINSTALLATION, "Preinstallation Environment", "ADK",
                Arrays.asList(OsCatalogModels.CpuArch.X86_64, OsCatalogModels.CpuArch.ARM64),
                MediaSourcePolicy.OFFICIAL_PORTAL_OR_USER_ISO,
                "https://learn.microsoft.com/en-us/windows-hardware/manufacture/desktop/download-winpe--windows-pe", false,
                FirmwareRequirement.UEFI_OR_BIOS,
                new ResourceSpec(1024, 2048L, 1), new ResourceSpec(2048, 4096L, 2),
                "virt", "q35",
                LinuxVmConfig.StorageController.SATA_AHCI,
                Arrays.asList(LinuxVmConfig.StorageController.SATA_AHCI,
                        LinuxVmConfig.StorageController.IDE,
                        LinuxVmConfig.StorageController.VIRTIO_SCSI,
                        LinuxVmConfig.StorageController.VIRTIO_BLK),
                "e1000e", Arrays.asList("e1000e", "e1000", "virtio-net-pci"),
                true, false, false, false,
                ConsoleCompatibility.WINPE_SERIAL_LIMITED,
                VerificationStatus.UNTESTED,
                "User must build WinPE ISO from official Microsoft ADK; inject virtio-win drivers via DISM if VirtIO desired.",
                "Supports limited serial/EMS debugging only when explicitly configured during ADK image creation."
        ));

        ENTRIES = Collections.unmodifiableMap(map);
    }

    private WindowsOsCatalog() {
    }

    private static void add(Map<String, WindowsCatalogEntry> map, WindowsCatalogEntry entry) {
        map.put(entry.osId, entry);
    }

    public static List<WindowsCatalogEntry> getAll() {
        return new ArrayList<>(ENTRIES.values());
    }

    public static List<WindowsCatalogEntry> getByFamily(WindowsFamily family) {
        List<WindowsCatalogEntry> out = new ArrayList<>();
        for (WindowsCatalogEntry e : ENTRIES.values()) {
            if (e.family == family) out.add(e);
        }
        return out;
    }

    public static WindowsCatalogEntry findById(String osId) {
        if (osId == null) return null;
        return ENTRIES.get(osId.trim().toLowerCase(Locale.US));
    }

    public static List<OsCatalogModels.OsMediaEntry> toUniversalCatalogEntries() {
        List<OsCatalogModels.OsMediaEntry> list = new ArrayList<>();
        for (WindowsCatalogEntry entry : ENTRIES.values()) {
            for (OsCatalogModels.CpuArch arch : entry.supportedArchitectures) {
                list.add(entry.toOsMediaEntry(arch));
            }
        }
        return list;
    }
}
