/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.security.PathSecurity;
import com.max2idea.android.limbo.vm.VmProfile;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reusable, strictly validated full-system Linux VM configuration model for ARM64 and x86-64
 * guests. Converts cleanly into the existing {@link VmProfile} so {@code VmProfileStore} and
 * {@code VmManager} are reused without duplication.
 */
public final class LinuxVmConfig {

    public enum StorageController {
        VIRTIO_BLK("virtio-blk"),
        VIRTIO_SCSI("virtio-scsi"),
        SATA_AHCI("sata-ahci"),
        IDE("ide");

        public final String id;

        StorageController(String id) {
            this.id = id;
        }

        public static StorageController fromString(String value) {
            if (value == null) return VIRTIO_BLK;
            String norm = value.trim().toLowerCase(Locale.US);
            for (StorageController c : values()) {
                if (c.id.equals(norm) || c.name().equalsIgnoreCase(norm)) return c;
            }
            return VIRTIO_BLK;
        }
    }

    public enum FirmwareType {
        BIOS,
        UEFI_AAVMF,
        UEFI_OVMF;

        public boolean isUefi() {
            return this == UEFI_AAVMF || this == UEFI_OVMF;
        }

        public static FirmwareType fromString(String value) {
            if (value == null) return BIOS;
            String norm = value.trim().toUpperCase(Locale.US);
            try {
                return FirmwareType.valueOf(norm);
            } catch (IllegalArgumentException ex) {
                return BIOS;
            }
        }
    }

    public enum BootOrder {
        ISO_FIRST("d"),
        DISK_ONLY("c"),
        DISK_FIRST("cd");

        public final String qemuBootArg;

        BootOrder(String qemuBootArg) {
            this.qemuBootArg = qemuBootArg;
        }

        public static BootOrder fromString(String value) {
            if (value == null) return DISK_ONLY;
            try {
                return BootOrder.valueOf(value.trim().toUpperCase(Locale.US));
            } catch (IllegalArgumentException ex) {
                return DISK_ONLY;
            }
        }
    }

    public enum AccelerationMode {
        TCG_SINGLE("tcg,thread=single"),
        TCG_MULTI("tcg,thread=multi"),
        /** Permitted ONLY when hardware KVM probe verifies /dev/kvm read/write access. */
        KVM("kvm");

        public final String qemuAccelArg;

        AccelerationMode(String qemuAccelArg) {
            this.qemuAccelArg = qemuAccelArg;
        }
    }

    public final String vmId;
    public final String vmName;
    public final String guestOsId;
    public final String guestVersion;
    public final OsCatalogModels.CpuArch guestArchitecture;
    public final String machineType;
    public final String cpuModel;
    public final int cpuCores;
    public final int ramMB;
    public final String diskPath;
    public final long diskSizeMB;
    public final String diskFormat;
    public final StorageController storageController;
    public final FirmwareType firmwareType;
    public final String firmwareCodePath;
    public final String firmwareVarsPath;
    public final BootOrder bootOrder;
    public final String isoPath;
    public final boolean isoAttached;
    public final String serialMode;
    public final boolean networkEnabled;
    public final boolean networkIsolated;
    public final String hostForwarding;
    public final boolean lanAccessEnabled;
    public final String additionalQemuArgs;
    public final AccelerationMode accelerationMode;

    public LinuxVmConfig(String vmId,
                         String vmName,
                         String guestOsId,
                         String guestVersion,
                         OsCatalogModels.CpuArch guestArchitecture,
                         String machineType,
                         String cpuModel,
                         int cpuCores,
                         int ramMB,
                         String diskPath,
                         long diskSizeMB,
                         String diskFormat,
                         StorageController storageController,
                         FirmwareType firmwareType,
                         String firmwareCodePath,
                         String firmwareVarsPath,
                         BootOrder bootOrder,
                         String isoPath,
                         boolean isoAttached,
                         String serialMode,
                         boolean networkEnabled,
                         boolean networkIsolated,
                         String hostForwarding,
                         boolean lanAccessEnabled,
                         String additionalQemuArgs,
                         AccelerationMode accelerationMode) {
        this.vmId = PathSecurity.sanitizeVmId(vmId);
        this.vmName = vmName == null ? this.vmId : vmName.trim();
        this.guestOsId = guestOsId == null ? "" : guestOsId.trim().toLowerCase(Locale.US);
        this.guestVersion = guestVersion == null ? "" : guestVersion.trim();
        this.guestArchitecture = guestArchitecture == null ? OsCatalogModels.CpuArch.ARM64 : guestArchitecture;
        this.machineType = (machineType == null || machineType.trim().isEmpty())
                ? defaultMachineFor(this.guestArchitecture) : machineType.trim();
        this.cpuModel = (cpuModel == null || cpuModel.trim().isEmpty())
                ? defaultCpuFor(this.guestArchitecture) : cpuModel.trim();
        this.cpuCores = cpuCores;
        this.ramMB = ramMB;
        this.diskPath = diskPath == null ? "" : diskPath.trim();
        this.diskSizeMB = diskSizeMB;
        this.diskFormat = (diskFormat == null || diskFormat.trim().isEmpty())
                ? "qcow2" : diskFormat.trim().toLowerCase(Locale.US);
        this.storageController = storageController == null ? StorageController.VIRTIO_BLK : storageController;
        this.firmwareType = firmwareType == null ? defaultFirmwareFor(this.guestArchitecture) : firmwareType;
        this.firmwareCodePath = firmwareCodePath == null ? "" : firmwareCodePath.trim();
        this.firmwareVarsPath = firmwareVarsPath == null ? "" : firmwareVarsPath.trim();
        this.bootOrder = bootOrder == null ? (isoAttached ? BootOrder.ISO_FIRST : BootOrder.DISK_ONLY) : bootOrder;
        this.isoPath = isoPath == null ? "" : isoPath.trim();
        this.isoAttached = isoAttached;
        this.serialMode = (serialMode == null || serialMode.trim().isEmpty()) ? "unix" : serialMode.trim().toLowerCase(Locale.US);
        this.networkEnabled = networkEnabled;
        this.networkIsolated = networkIsolated;
        this.hostForwarding = hostForwarding == null ? "" : hostForwarding.trim();
        this.lanAccessEnabled = lanAccessEnabled;
        this.additionalQemuArgs = additionalQemuArgs == null ? "" : additionalQemuArgs.trim();
        this.accelerationMode = accelerationMode == null ? AccelerationMode.TCG_SINGLE : accelerationMode;
    }

    public static String defaultMachineFor(OsCatalogModels.CpuArch arch) {
        return arch == OsCatalogModels.CpuArch.X86_64 ? "q35" : "virt";
    }

    public static String defaultCpuFor(OsCatalogModels.CpuArch arch) {
        return arch == OsCatalogModels.CpuArch.X86_64 ? "qemu64" : "cortex-a53";
    }

    public static FirmwareType defaultFirmwareFor(OsCatalogModels.CpuArch arch) {
        return arch == OsCatalogModels.CpuArch.X86_64 ? FirmwareType.BIOS : FirmwareType.UEFI_AAVMF;
    }

    public static String defaultQemuBinaryFor(OsCatalogModels.CpuArch arch) {
        if (arch == OsCatalogModels.CpuArch.X86_64) {
            return "libqemu-system-x86_64.so";
        }
        return "libqemu-system-aarch64.so";
    }

    public LinuxVmConfig withAttachedIso(String newIsoPath, boolean attached, BootOrder newOrder) {
        return new LinuxVmConfig(vmId, vmName, guestOsId, guestVersion, guestArchitecture,
                machineType, cpuModel, cpuCores, ramMB, diskPath, diskSizeMB, diskFormat,
                storageController, firmwareType, firmwareCodePath, firmwareVarsPath,
                newOrder, newIsoPath, attached, serialMode, networkEnabled, networkIsolated,
                hostForwarding, lanAccessEnabled, additionalQemuArgs, accelerationMode);
    }

    public LinuxVmConfig withDisk(String newDiskPath, long newDiskSizeMB, String newDiskFormat) {
        return new LinuxVmConfig(vmId, vmName, guestOsId, guestVersion, guestArchitecture,
                machineType, cpuModel, cpuCores, ramMB, newDiskPath, newDiskSizeMB, newDiskFormat,
                storageController, firmwareType, firmwareCodePath, firmwareVarsPath,
                bootOrder, isoPath, isoAttached, serialMode, networkEnabled, networkIsolated,
                hostForwarding, lanAccessEnabled, additionalQemuArgs, accelerationMode);
    }

    public LinuxVmConfig withFirmware(FirmwareType type, String codePath, String varsPath) {
        return new LinuxVmConfig(vmId, vmName, guestOsId, guestVersion, guestArchitecture,
                machineType, cpuModel, cpuCores, ramMB, diskPath, diskSizeMB, diskFormat,
                storageController, type, codePath, varsPath, bootOrder, isoPath, isoAttached,
                serialMode, networkEnabled, networkIsolated, hostForwarding, lanAccessEnabled,
                additionalQemuArgs, accelerationMode);
    }

    /**
     * Validates all resources, paths, architecture rules, and firmware compatibility prior to launch.
     */
    public List<String> validate(boolean kvmActuallyAvailable) {
        List<String> errors = new ArrayList<>();
        if (!PathSecurity.isValidVmId(vmId)) {
            errors.add("Invalid vmId: " + vmId);
        }
        if (vmName.isEmpty()) {
            errors.add("VM name must not be empty");
        }
        if (guestArchitecture != OsCatalogModels.CpuArch.ARM64 && guestArchitecture != OsCatalogModels.CpuArch.X86_64) {
            errors.add("Phase 3 full-system Linux engine supports ARM64 and X86_64 guests only, got: " + guestArchitecture);
        }
        if (cpuCores < 1 || cpuCores > 8) {
            errors.add("cpuCores must be between 1 and 8, got: " + cpuCores);
        }
        if (ramMB < 128 || ramMB > 4096) {
            errors.add("ramMB must be between 128 and 4096 MB for low-end Android hosts, got: " + ramMB);
        }
        if (diskSizeMB < 256) {
            errors.add("diskSizeMB must be at least 256 MB for a Linux installation, got: " + diskSizeMB);
        }
        if (!"qcow2".equals(diskFormat) && !"raw".equals(diskFormat) && !"img".equals(diskFormat)) {
            errors.add("Unsupported diskFormat for Linux installation: " + diskFormat + " (use qcow2, raw, or img)");
        }
        if (!diskPath.isEmpty()) {
            if (!PathSecurity.isSafeBackingChainPath(diskPath)) {
                errors.add("Unsafe virtual disk path rejected: " + diskPath);
            }
            if (isIsoFilename(diskPath)) {
                errors.add("Refusing to use an ISO image as a writable virtual disk: " + diskPath);
            }
        }
        if (isoAttached) {
            if (isoPath.isEmpty()) {
                errors.add("ISO is marked attached but isoPath is empty");
            } else if (!PathSecurity.isSafeBackingChainPath(isoPath)) {
                errors.add("Unsafe ISO path rejected: " + isoPath);
            }
        }
        if (bootOrder == BootOrder.ISO_FIRST && !isoAttached) {
            errors.add("Boot order ISO_FIRST requires an attached installation ISO");
        }
        if (guestArchitecture == OsCatalogModels.CpuArch.ARM64) {
            if (!"virt".equalsIgnoreCase(machineType)) {
                errors.add("Unsupported ARM64 Linux machine type: " + machineType + " (recommended: virt)");
            }
            if (firmwareType == FirmwareType.UEFI_OVMF) {
                errors.add("Incompatible firmware: UEFI_OVMF is x86-64 only and cannot boot ARM64 guests");
            }
            if (firmwareType == FirmwareType.BIOS) {
                errors.add("Incompatible firmware: legacy x86 BIOS cannot boot ARM64 virt Linux guests (use UEFI_AAVMF)");
            }
            if (storageController == StorageController.IDE) {
                errors.add("IDE controller is not supported on ARM64 virt machine; use VIRTIO_BLK or VIRTIO_SCSI");
            }
        } else if (guestArchitecture == OsCatalogModels.CpuArch.X86_64) {
            if (!"q35".equalsIgnoreCase(machineType) && !"pc".equalsIgnoreCase(machineType)) {
                errors.add("Unsupported x86-64 machine type: " + machineType + " (use q35 or pc)");
            }
            if (firmwareType == FirmwareType.UEFI_AAVMF) {
                errors.add("Incompatible firmware: UEFI_AAVMF is ARM64 only and cannot boot x86-64 guests");
            }
        }
        if (accelerationMode == AccelerationMode.KVM && !kvmActuallyAvailable) {
            errors.add("KVM acceleration requested, but /dev/kvm is not accessible on this Android device; use TCG");
        }
        if (!"unix".equals(serialMode) && !"tcp".equals(serialMode) && !"stdio".equals(serialMode)) {
            errors.add("Unsupported serialMode: " + serialMode);
        }
        if (firmwareCodePath.contains("..") || firmwareVarsPath.contains("..")) {
            errors.add("Firmware path traversal rejected");
        }
        return errors;
    }

    public VmProfile toVmProfile() {
        VmProfile p = new VmProfile(vmId, vmName);
        p.architecture = guestArchitecture == OsCatalogModels.CpuArch.X86_64 ? "x86_64" : "arm64";
        p.machineType = machineType;
        p.cpuModel = cpuModel;
        p.cpuCores = cpuCores;
        p.ramMB = ramMB;
        if (!diskPath.isEmpty()) {
            p.diskImages.add(diskPath);
        }
        p.diskFormat = diskFormat;
        p.diskCache = "writeback";
        p.firmware = firmwareCodePath;
        p.network = networkEnabled ? "user" : "none";
        p.hostForwarding = networkIsolated ? "" : hostForwarding;
        p.lanAccessEnabled = !networkIsolated && lanAccessEnabled;
        p.serialMode = serialMode;
        p.headless = true;
        p.qmpEnabled = true;
        p.virtioRng = true;
        p.customQemuArgs = additionalQemuArgs;
        p.runtimeProfile = guestArchitecture == OsCatalogModels.CpuArch.X86_64
                ? "x86_64-linux-serial" : "arm64-linux-serial";
        return p;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("vmId", vmId);
        obj.put("vmName", vmName);
        obj.put("guestOsId", guestOsId);
        obj.put("guestVersion", guestVersion);
        obj.put("guestArchitecture", guestArchitecture.name());
        obj.put("machineType", machineType);
        obj.put("cpuModel", cpuModel);
        obj.put("cpuCores", cpuCores);
        obj.put("ramMB", ramMB);
        obj.put("diskPath", diskPath);
        obj.put("diskSizeMB", diskSizeMB);
        obj.put("diskFormat", diskFormat);
        obj.put("storageController", storageController.id);
        obj.put("firmwareType", firmwareType.name());
        obj.put("firmwareCodePath", firmwareCodePath);
        obj.put("firmwareVarsPath", firmwareVarsPath);
        obj.put("bootOrder", bootOrder.name());
        obj.put("isoPath", isoPath);
        obj.put("isoAttached", isoAttached);
        obj.put("serialMode", serialMode);
        obj.put("networkEnabled", networkEnabled);
        obj.put("networkIsolated", networkIsolated);
        obj.put("hostForwarding", hostForwarding);
        obj.put("lanAccessEnabled", lanAccessEnabled);
        obj.put("additionalQemuArgs", additionalQemuArgs);
        obj.put("accelerationMode", accelerationMode.name());
        return obj;
    }

    public static LinuxVmConfig fromJson(JSONObject obj) {
        return new LinuxVmConfig(
                obj.optString("vmId", "vm-linux"),
                obj.optString("vmName", "Linux VM"),
                obj.optString("guestOsId", ""),
                obj.optString("guestVersion", ""),
                OsCatalogModels.CpuArch.fromString(obj.optString("guestArchitecture", "ARM64")),
                obj.optString("machineType", ""),
                obj.optString("cpuModel", ""),
                obj.optInt("cpuCores", 1),
                obj.optInt("ramMB", 512),
                obj.optString("diskPath", ""),
                obj.optLong("diskSizeMB", 4096L),
                obj.optString("diskFormat", "qcow2"),
                StorageController.fromString(obj.optString("storageController", "virtio-blk")),
                FirmwareType.fromString(obj.optString("firmwareType", "UEFI_AAVMF")),
                obj.optString("firmwareCodePath", ""),
                obj.optString("firmwareVarsPath", ""),
                BootOrder.fromString(obj.optString("bootOrder", "DISK_ONLY")),
                obj.optString("isoPath", ""),
                obj.optBoolean("isoAttached", false),
                obj.optString("serialMode", "unix"),
                obj.optBoolean("networkEnabled", true),
                obj.optBoolean("networkIsolated", false),
                obj.optString("hostForwarding", ""),
                obj.optBoolean("lanAccessEnabled", false),
                obj.optString("additionalQemuArgs", ""),
                AccelerationMode.valueOf(obj.optString("accelerationMode", AccelerationMode.TCG_SINGLE.name()))
        );
    }

    private static boolean isIsoFilename(String path) {
        return path.toLowerCase(Locale.US).endsWith(".iso");
    }
}
