/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.windows;

import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.linux.LinuxVmConfig;
import com.max2idea.android.limbo.security.PathSecurity;
import com.max2idea.android.limbo.vm.VmProfile;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Independent Windows VM profile configuration model.
 *
 * <p>Reuses {@link LinuxVmConfig} enums ({@code StorageController}, {@code FirmwareType},
 * {@code BootOrder}, {@code AccelerationMode}) and converts cleanly into {@link VmProfile}
 * so existing {@code VmManager} / {@code VmProfileStore} remain 100% backward-compatible.
 * Never overwrites existing Linux VM configurations.
 */
public final class WindowsVmConfig {

    public final String vmId;
    public final String vmName;
    public final String windowsOsId;
    public final String edition;
    public final String version;
    public final OsCatalogModels.CpuArch architecture;
    public final String machineType;
    public final String cpuModel;
    public final int cpuCores;
    public final int ramMB;
    public final String diskPath;
    public final long diskSizeMB;
    public final String diskFormat;
    public final LinuxVmConfig.StorageController storageController;
    public final String nicModel;
    public final LinuxVmConfig.FirmwareType firmwareType;
    public final String firmwareCodePath;
    public final String firmwareVarsPath;
    public final LinuxVmConfig.BootOrder bootOrder;
    public final String installerIsoPath;
    public final boolean installerIsoAttached;
    public final String driverIsoPath;
    public final boolean driverIsoAttached;
    public final boolean usbTabletEnabled;
    public final boolean usbKeyboardEnabled;
    public final boolean virtioRngEnabled;
    public final String serialMode;
    public final boolean emsSacRequested;
    public final boolean networkEnabled;
    public final boolean networkIsolated;
    public final String hostForwarding;
    public final boolean lanAccessEnabled;
    public final String additionalQemuArgs;
    public final LinuxVmConfig.AccelerationMode accelerationMode;
    public final String runtimeState;

    public WindowsVmConfig(String vmId,
                           String vmName,
                           String windowsOsId,
                           String edition,
                           String version,
                           OsCatalogModels.CpuArch architecture,
                           String machineType,
                           String cpuModel,
                           int cpuCores,
                           int ramMB,
                           String diskPath,
                           long diskSizeMB,
                           String diskFormat,
                           LinuxVmConfig.StorageController storageController,
                           String nicModel,
                           LinuxVmConfig.FirmwareType firmwareType,
                           String firmwareCodePath,
                           String firmwareVarsPath,
                           LinuxVmConfig.BootOrder bootOrder,
                           String installerIsoPath,
                           boolean installerIsoAttached,
                           String driverIsoPath,
                           boolean driverIsoAttached,
                           boolean usbTabletEnabled,
                           boolean usbKeyboardEnabled,
                           boolean virtioRngEnabled,
                           String serialMode,
                           boolean emsSacRequested,
                           boolean networkEnabled,
                           boolean networkIsolated,
                           String hostForwarding,
                           boolean lanAccessEnabled,
                           String additionalQemuArgs,
                           LinuxVmConfig.AccelerationMode accelerationMode,
                           String runtimeState) {
        this.vmId = PathSecurity.sanitizeVmId(vmId);
        this.vmName = vmName == null ? this.vmId : vmName.trim();
        this.windowsOsId = windowsOsId == null ? "" : windowsOsId.trim().toLowerCase(Locale.US);
        this.edition = edition == null ? "" : edition.trim();
        this.version = version == null ? "" : version.trim();
        this.architecture = architecture == null ? OsCatalogModels.CpuArch.X86_64 : architecture;
        WindowsOsCatalog.WindowsCatalogEntry cat = WindowsOsCatalog.findById(this.windowsOsId);
        this.machineType = (machineType == null || machineType.trim().isEmpty())
                ? (cat != null ? cat.recommendedMachineFor(this.architecture) : defaultMachineFor(this.architecture))
                : machineType.trim();
        this.cpuModel = (cpuModel == null || cpuModel.trim().isEmpty())
                ? defaultCpuFor(this.architecture) : cpuModel.trim();
        this.cpuCores = cpuCores;
        this.ramMB = ramMB;
        this.diskPath = diskPath == null ? "" : diskPath.trim();
        this.diskSizeMB = diskSizeMB;
        this.diskFormat = (diskFormat == null || diskFormat.trim().isEmpty())
                ? "qcow2" : diskFormat.trim().toLowerCase(Locale.US);
        this.storageController = storageController == null
                ? (cat != null ? cat.defaultStorageController : defaultControllerFor(this.architecture))
                : storageController;
        this.nicModel = (nicModel == null || nicModel.trim().isEmpty())
                ? WindowsDriverManager.recommendSafeNicModel(cat, this.architecture, driverIsoAttached)
                : nicModel.trim();
        this.firmwareType = firmwareType == null
                ? defaultFirmwareFor(this.architecture, cat) : firmwareType;
        this.firmwareCodePath = firmwareCodePath == null ? "" : firmwareCodePath.trim();
        this.firmwareVarsPath = firmwareVarsPath == null ? "" : firmwareVarsPath.trim();
        this.bootOrder = bootOrder == null
                ? (installerIsoAttached ? LinuxVmConfig.BootOrder.ISO_FIRST : LinuxVmConfig.BootOrder.DISK_ONLY)
                : bootOrder;
        this.installerIsoPath = installerIsoPath == null ? "" : installerIsoPath.trim();
        this.installerIsoAttached = installerIsoAttached;
        this.driverIsoPath = driverIsoPath == null ? "" : driverIsoPath.trim();
        this.driverIsoAttached = driverIsoAttached;
        this.usbTabletEnabled = usbTabletEnabled;
        this.usbKeyboardEnabled = usbKeyboardEnabled;
        this.virtioRngEnabled = virtioRngEnabled;
        this.serialMode = (serialMode == null || serialMode.trim().isEmpty()) ? "unix" : serialMode.trim().toLowerCase(Locale.US);
        this.emsSacRequested = emsSacRequested;
        this.networkEnabled = networkEnabled;
        this.networkIsolated = networkIsolated;
        this.hostForwarding = hostForwarding == null ? "" : hostForwarding.trim();
        this.lanAccessEnabled = lanAccessEnabled;
        this.additionalQemuArgs = additionalQemuArgs == null ? "" : additionalQemuArgs.trim();
        this.accelerationMode = accelerationMode == null ? LinuxVmConfig.AccelerationMode.TCG_SINGLE : accelerationMode;
        this.runtimeState = runtimeState == null || runtimeState.trim().isEmpty() ? "STOPPED" : runtimeState.trim();
    }

    public static String defaultMachineFor(OsCatalogModels.CpuArch arch) {
        return arch == OsCatalogModels.CpuArch.ARM64 ? "virt" : "q35";
    }

    public static String defaultCpuFor(OsCatalogModels.CpuArch arch) {
        return arch == OsCatalogModels.CpuArch.ARM64 ? "cortex-a57" : "qemu64";
    }

    public static LinuxVmConfig.StorageController defaultControllerFor(OsCatalogModels.CpuArch arch) {
        return arch == OsCatalogModels.CpuArch.ARM64
                ? LinuxVmConfig.StorageController.SATA_AHCI
                : LinuxVmConfig.StorageController.SATA_AHCI;
    }

    public static LinuxVmConfig.FirmwareType defaultFirmwareFor(OsCatalogModels.CpuArch arch,
                                                                WindowsOsCatalog.WindowsCatalogEntry cat) {
        if (arch == OsCatalogModels.CpuArch.ARM64) return LinuxVmConfig.FirmwareType.UEFI_AAVMF;
        if (cat != null && cat.firmwareRequirement == WindowsOsCatalog.FirmwareRequirement.UEFI_ONLY) {
            return LinuxVmConfig.FirmwareType.UEFI_OVMF;
        }
        return LinuxVmConfig.FirmwareType.BIOS;
    }

    public WindowsVmConfig withDisk(String newDiskPath, long newDiskSizeMB, String newDiskFormat) {
        return new WindowsVmConfig(vmId, vmName, windowsOsId, edition, version, architecture,
                machineType, cpuModel, cpuCores, ramMB, newDiskPath, newDiskSizeMB, newDiskFormat,
                storageController, nicModel, firmwareType, firmwareCodePath, firmwareVarsPath,
                bootOrder, installerIsoPath, installerIsoAttached, driverIsoPath, driverIsoAttached,
                usbTabletEnabled, usbKeyboardEnabled, virtioRngEnabled, serialMode, emsSacRequested,
                networkEnabled, networkIsolated, hostForwarding, lanAccessEnabled, additionalQemuArgs,
                accelerationMode, runtimeState);
    }

    public WindowsVmConfig withFirmware(LinuxVmConfig.FirmwareType type, String codePath, String varsPath) {
        return new WindowsVmConfig(vmId, vmName, windowsOsId, edition, version, architecture,
                machineType, cpuModel, cpuCores, ramMB, diskPath, diskSizeMB, diskFormat,
                storageController, nicModel, type, codePath, varsPath, bootOrder,
                installerIsoPath, installerIsoAttached, driverIsoPath, driverIsoAttached,
                usbTabletEnabled, usbKeyboardEnabled, virtioRngEnabled, serialMode, emsSacRequested,
                networkEnabled, networkIsolated, hostForwarding, lanAccessEnabled, additionalQemuArgs,
                accelerationMode, runtimeState);
    }

    public WindowsVmConfig withMedia(String newInstallerIso, boolean installerAttached,
                                     String newDriverIso, boolean driverAttached,
                                     LinuxVmConfig.BootOrder newBootOrder) {
        return new WindowsVmConfig(vmId, vmName, windowsOsId, edition, version, architecture,
                machineType, cpuModel, cpuCores, ramMB, diskPath, diskSizeMB, diskFormat,
                storageController, nicModel, firmwareType, firmwareCodePath, firmwareVarsPath,
                newBootOrder, newInstallerIso, installerAttached, newDriverIso, driverAttached,
                usbTabletEnabled, usbKeyboardEnabled, virtioRngEnabled, serialMode, emsSacRequested,
                networkEnabled, networkIsolated, hostForwarding, lanAccessEnabled, additionalQemuArgs,
                accelerationMode, runtimeState);
    }

    public List<String> validate(WindowsOsCatalog.WindowsCatalogEntry catalogEntry, boolean kvmActuallyAvailable) {
        return validate(catalogEntry, kvmActuallyAvailable, false);
    }

    public List<String> validate(WindowsOsCatalog.WindowsCatalogEntry catalogEntry,
                                 boolean kvmActuallyAvailable,
                                 boolean driversAlreadyInstalled) {
        List<String> errors = new ArrayList<>();
        if (!PathSecurity.isValidVmId(vmId)) {
            errors.add("Invalid vmId: " + vmId);
        }
        if (vmName.isEmpty()) {
            errors.add("VM name must not be empty");
        }
        if (architecture != OsCatalogModels.CpuArch.ARM64 && architecture != OsCatalogModels.CpuArch.X86_64) {
            errors.add("Windows full-system engine supports ARM64 and X86_64 guests (got: " + architecture + ")");
        }
        if (catalogEntry != null && !catalogEntry.supportsArch(architecture)) {
            errors.add(catalogEntry.displayName + " does not support guest architecture " + architecture);
        }
        if (cpuCores < 1 || cpuCores > 8) {
            errors.add("cpuCores must be between 1 and 8, got: " + cpuCores);
        }
        if (ramMB < 256 || ramMB > 8192) {
            errors.add("ramMB must be between 256 and 8192 MB, got: " + ramMB);
        }
        if (diskSizeMB < 512) {
            errors.add("diskSizeMB must be at least 512 MB for Windows installation");
        }
        if (!WindowsDiskManager.SUPPORTED_WINDOWS_FORMATS.contains(diskFormat)) {
            errors.add("Unsupported Windows diskFormat: " + diskFormat);
        }
        if (!diskPath.isEmpty()) {
            if (!PathSecurity.isSafeBackingChainPath(diskPath)) {
                errors.add("Unsafe virtual disk path rejected: " + diskPath);
            }
            if (diskPath.toLowerCase(Locale.US).endsWith(".iso")) {
                errors.add("Refusing to use an ISO image as a writable Windows virtual disk: " + diskPath);
            }
        }
        if (installerIsoAttached) {
            if (installerIsoPath.isEmpty()) {
                errors.add("Installer ISO is marked attached but installerIsoPath is empty");
            } else if (!PathSecurity.isSafeBackingChainPath(installerIsoPath)) {
                errors.add("Unsafe installer ISO path rejected: " + installerIsoPath);
            }
        }
        if (driverIsoAttached) {
            if (driverIsoPath.isEmpty()) {
                errors.add("Driver ISO is marked attached but driverIsoPath is empty");
            } else if (!PathSecurity.isSafeBackingChainPath(driverIsoPath)) {
                errors.add("Unsafe driver ISO path rejected: " + driverIsoPath);
            }
        }
        if (bootOrder == LinuxVmConfig.BootOrder.ISO_FIRST && !installerIsoAttached) {
            errors.add("Boot order ISO_FIRST requires an attached Windows installation ISO");
        }

        // Architecture & firmware rules (never silently substitute incompatible firmware)
        if (architecture == OsCatalogModels.CpuArch.ARM64) {
            if (!"virt".equalsIgnoreCase(machineType)) {
                errors.add("Windows ARM64 requires QEMU 'virt' machine (got: " + machineType + ")");
            }
            if (firmwareType != LinuxVmConfig.FirmwareType.UEFI_AAVMF) {
                errors.add("Windows ARM64 requires UEFI_AAVMF firmware (got: " + firmwareType + ")");
            }
        } else if (architecture == OsCatalogModels.CpuArch.X86_64) {
            if (!"q35".equalsIgnoreCase(machineType) && !"pc".equalsIgnoreCase(machineType)) {
                errors.add("Windows x86-64 requires 'q35' or 'pc' machine (got: " + machineType + ")");
            }
            if (firmwareType == LinuxVmConfig.FirmwareType.UEFI_AAVMF) {
                errors.add("Incompatible firmware: UEFI_AAVMF is ARM64 only and cannot boot x86-64 Windows");
            }
        }
        if (catalogEntry != null && !catalogEntry.firmwareRequirement.allows(firmwareType)) {
            errors.add(catalogEntry.displayName + " requires firmware " + catalogEntry.firmwareRequirement
                    + ", incompatible with " + firmwareType);
        }

        // Driver requirement for VirtIO storage (never assume inbox Windows VirtIO drivers)
        WindowsDriverManager.DriverCheckResult drvCheck =
                WindowsDriverManager.validateStorageController(
                        catalogEntry, architecture, storageController, driverIsoAttached || driversAlreadyInstalled);
        if (!drvCheck.compatible) {
            errors.add(drvCheck.message);
        }

        // NIC compatibility for legacy x86-64 guests
        if (architecture == OsCatalogModels.CpuArch.X86_64 && networkEnabled && catalogEntry != null
                && !catalogEntry.compatibleNicModelsX86_64.contains(nicModel.toLowerCase(Locale.US))) {
            errors.add("Network adapter '" + nicModel + "' is not recommended/compatible for "
                    + catalogEntry.displayName + " (compatible: " + catalogEntry.compatibleNicModelsX86_64 + ")");
        }

        if (accelerationMode == LinuxVmConfig.AccelerationMode.KVM && !kvmActuallyAvailable) {
            errors.add("KVM acceleration requested, but /dev/kvm is unavailable on this Android device; use TCG");
        }
        if (!"unix".equals(serialMode) && !"tcp".equals(serialMode) && !"stdio".equals(serialMode)) {
            errors.add("Unsupported serialMode: " + serialMode);
        }
        if (firmwareCodePath.contains("..") || firmwareVarsPath.contains("..")) {
            errors.add("Firmware path traversal rejected");
        }
        return errors;
    }

    /**
     * Converts to an isolated {@link LinuxVmConfig} solely for reusing {@link com.max2idea.android.limbo.linux.FirmwareManager#validate}.
     */
    public LinuxVmConfig toFirmwareValidationProxy() {
        return new LinuxVmConfig(vmId, vmName, windowsOsId, version, architecture,
                machineType, cpuModel, cpuCores, Math.min(4096, ramMB), diskPath, diskSizeMB,
                "qcow2".equals(diskFormat) ? "qcow2" : "raw", storageController,
                firmwareType, firmwareCodePath, firmwareVarsPath, bootOrder,
                installerIsoPath, installerIsoAttached, serialMode, networkEnabled,
                networkIsolated, hostForwarding, lanAccessEnabled, additionalQemuArgs, accelerationMode);
    }

    public VmProfile toVmProfile() {
        VmProfile p = new VmProfile(vmId, vmName);
        p.architecture = architecture == OsCatalogModels.CpuArch.X86_64 ? "x86_64" : "arm64";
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
        p.virtioRng = virtioRngEnabled;
        p.customQemuArgs = additionalQemuArgs;
        p.runtimeProfile = architecture == OsCatalogModels.CpuArch.X86_64
                ? "x86_64-windows" : "arm64-windows";
        return p;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("vmId", vmId);
        o.put("vmName", vmName);
        o.put("windowsOsId", windowsOsId);
        o.put("edition", edition);
        o.put("version", version);
        o.put("architecture", architecture.name());
        o.put("machineType", machineType);
        o.put("cpuModel", cpuModel);
        o.put("cpuCores", cpuCores);
        o.put("ramMB", ramMB);
        o.put("diskPath", diskPath);
        o.put("diskSizeMB", diskSizeMB);
        o.put("diskFormat", diskFormat);
        o.put("storageController", storageController.id);
        o.put("nicModel", nicModel);
        o.put("firmwareType", firmwareType.name());
        o.put("firmwareCodePath", firmwareCodePath);
        o.put("firmwareVarsPath", firmwareVarsPath);
        o.put("bootOrder", bootOrder.name());
        o.put("installerIsoPath", installerIsoPath);
        o.put("installerIsoAttached", installerIsoAttached);
        o.put("driverIsoPath", driverIsoPath);
        o.put("driverIsoAttached", driverIsoAttached);
        o.put("usbTabletEnabled", usbTabletEnabled);
        o.put("usbKeyboardEnabled", usbKeyboardEnabled);
        o.put("virtioRngEnabled", virtioRngEnabled);
        o.put("serialMode", serialMode);
        o.put("emsSacRequested", emsSacRequested);
        o.put("networkEnabled", networkEnabled);
        o.put("networkIsolated", networkIsolated);
        o.put("hostForwarding", hostForwarding);
        o.put("lanAccessEnabled", lanAccessEnabled);
        o.put("additionalQemuArgs", additionalQemuArgs);
        o.put("accelerationMode", accelerationMode.name());
        o.put("runtimeState", runtimeState);
        return o;
    }

    public static WindowsVmConfig fromJson(JSONObject o) {
        return new WindowsVmConfig(
                o.optString("vmId", "vm-win"),
                o.optString("vmName", "Windows VM"),
                o.optString("windowsOsId", "windows-server-2022"),
                o.optString("edition", ""),
                o.optString("version", ""),
                OsCatalogModels.CpuArch.fromString(o.optString("architecture", "X86_64")),
                o.optString("machineType", ""),
                o.optString("cpuModel", ""),
                o.optInt("cpuCores", 1),
                o.optInt("ramMB", 2048),
                o.optString("diskPath", ""),
                o.optLong("diskSizeMB", 32768L),
                o.optString("diskFormat", "qcow2"),
                LinuxVmConfig.StorageController.fromString(o.optString("storageController", "sata-ahci")),
                o.optString("nicModel", ""),
                LinuxVmConfig.FirmwareType.fromString(o.optString("firmwareType", "BIOS")),
                o.optString("firmwareCodePath", ""),
                o.optString("firmwareVarsPath", ""),
                LinuxVmConfig.BootOrder.fromString(o.optString("bootOrder", "DISK_ONLY")),
                o.optString("installerIsoPath", ""),
                o.optBoolean("installerIsoAttached", false),
                o.optString("driverIsoPath", ""),
                o.optBoolean("driverIsoAttached", false),
                o.optBoolean("usbTabletEnabled", true),
                o.optBoolean("usbKeyboardEnabled", true),
                o.optBoolean("virtioRngEnabled", false),
                o.optString("serialMode", "unix"),
                o.optBoolean("emsSacRequested", false),
                o.optBoolean("networkEnabled", true),
                o.optBoolean("networkIsolated", false),
                o.optString("hostForwarding", ""),
                o.optBoolean("lanAccessEnabled", false),
                o.optString("additionalQemuArgs", ""),
                LinuxVmConfig.AccelerationMode.valueOf(o.optString("accelerationMode", LinuxVmConfig.AccelerationMode.TCG_SINGLE.name())),
                o.optString("runtimeState", "STOPPED")
        );
    }
}
