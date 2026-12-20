/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.windows;

import com.max2idea.android.limbo.catalog.LocalMediaStore;
import com.max2idea.android.limbo.linux.FirmwareManager;
import com.max2idea.android.limbo.linux.LinuxVmConfig;
import com.max2idea.android.limbo.linux.QemuEngineProbe;
import com.max2idea.android.limbo.linux.VirtualDiskManager;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;
import com.max2idea.android.limbo.vm.RamGuard;
import com.max2idea.android.limbo.vm.VmInstance;
import com.max2idea.android.limbo.vm.VmManager;
import com.max2idea.android.limbo.vm.VmRuntime;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

/**
 * Independent Windows full-system QEMU installation lifecycle orchestrator.
 *
 * <p>Persists to {@code windows_install_state.json} so it NEVER overwrites or collides
 * with existing Linux {@code install_state.json} VM profiles. Reuses {@link VmManager},
 * {@link RamGuard}, {@link FirmwareManager}, {@link QemuEngineProbe}, {@link WindowsMediaManager},
 * {@link WindowsDiskManager}, {@link WindowsDriverManager}, and {@link WindowsFullSystemCommandBuilder}.
 *
 * <p>NEVER marks installation complete purely because QEMU started or an ISO booted.
 */
public class WindowsInstallWorkflowManager {

    public static final String STATE_FILENAME = "windows_install_state.json";

    public enum WindowsInstallState {
        VM_NOT_CREATED,
        CATALOG_SELECTED,
        MEDIA_VALIDATION,
        DISK_CREATION,
        FIRMWARE_VALIDATION,
        DRIVER_VALIDATION,
        VM_CONFIGURED,
        VM_STARTING,
        INSTALLER_BOOTING,
        INSTALLER_RUNNING,
        INSTALLATION_IN_PROGRESS,
        INSTALLATION_COMPLETED,
        INSTALLED_SYSTEM_BOOTING,
        VM_RUNNING,
        VM_STOPPING,
        VM_STOPPED,
        VM_ERROR
    }

    public static final class WindowsWorkflowSnapshot {
        public final WindowsInstallState state;
        public final WindowsVmConfig config;
        public final String attachedInstallerMediaId;
        public final String attachedDriverMediaId;
        public final boolean installationVerifiedByEvidence;
        public final long diskBytesBeforeInstall;
        public final String lastMessage;
        public final long updatedAtMs;

        public WindowsWorkflowSnapshot(WindowsInstallState state,
                                       WindowsVmConfig config,
                                       String attachedInstallerMediaId,
                                       String attachedDriverMediaId,
                                       boolean installationVerifiedByEvidence,
                                       long diskBytesBeforeInstall,
                                       String lastMessage,
                                       long updatedAtMs) {
            this.state = state;
            this.config = config;
            this.attachedInstallerMediaId = attachedInstallerMediaId == null ? "" : attachedInstallerMediaId;
            this.attachedDriverMediaId = attachedDriverMediaId == null ? "" : attachedDriverMediaId;
            this.installationVerifiedByEvidence = installationVerifiedByEvidence;
            this.diskBytesBeforeInstall = diskBytesBeforeInstall;
            this.lastMessage = lastMessage == null ? "" : lastMessage;
            this.updatedAtMs = updatedAtMs;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("state", state.name());
            if (config != null) {
                obj.put("config", config.toJson());
            }
            obj.put("attachedInstallerMediaId", attachedInstallerMediaId);
            obj.put("attachedDriverMediaId", attachedDriverMediaId);
            obj.put("installationVerifiedByEvidence", installationVerifiedByEvidence);
            obj.put("diskBytesBeforeInstall", diskBytesBeforeInstall);
            obj.put("lastMessage", lastMessage);
            obj.put("updatedAtMs", updatedAtMs);
            return obj;
        }

        public static WindowsWorkflowSnapshot fromJson(JSONObject obj) {
            JSONObject cfgObj = obj.optJSONObject("config");
            return new WindowsWorkflowSnapshot(
                    WindowsInstallState.valueOf(obj.optString("state", WindowsInstallState.VM_NOT_CREATED.name())),
                    cfgObj == null ? null : WindowsVmConfig.fromJson(cfgObj),
                    obj.optString("attachedInstallerMediaId", ""),
                    obj.optString("attachedDriverMediaId", ""),
                    obj.optBoolean("installationVerifiedByEvidence", false),
                    obj.optLong("diskBytesBeforeInstall", 0L),
                    obj.optString("lastMessage", ""),
                    obj.optLong("updatedAtMs", 0L)
            );
        }
    }

    private final VmManager vmManager;
    private final WindowsMediaManager mediaManager;
    private final WindowsDiskManager diskManager;

    public WindowsInstallWorkflowManager(VmManager vmManager,
                                         WindowsMediaManager mediaManager,
                                         WindowsDiskManager diskManager) {
        if (vmManager == null) throw new IllegalArgumentException("vmManager required");
        if (mediaManager == null) throw new IllegalArgumentException("mediaManager required");
        if (diskManager == null) throw new IllegalArgumentException("diskManager required");
        this.vmManager = vmManager;
        this.mediaManager = mediaManager;
        this.diskManager = diskManager;
    }

    public WindowsWorkflowSnapshot configureVm(WindowsVmConfig config) throws IOException, JSONException {
        WindowsOsCatalog.WindowsCatalogEntry cat = WindowsOsCatalog.findById(config.windowsOsId);
        List<String> errs = config.validate(cat, false);
        if (!errs.isEmpty()) {
            throw new IllegalArgumentException("Invalid Windows VM config: " + errs.get(0));
        }
        VmInstance instance = vmManager.registerOrGet(config.toVmProfile());
        return persistState(instance.getInstanceDir(), WindowsInstallState.VM_CONFIGURED,
                config, "", "", false, 0L,
                "Windows VM configured: " + config.windowsOsId + " (" + config.architecture + ")");
    }

    /**
     * Validates RAM Guard, verified Windows ISO, optional driver ISO, virtual disk creation/health,
     * BIOS/UEFI firmware + per-VM persistent VARS copy, and builds the QEMU installer boot command.
     */
    public QemuCommandBuilder.BuildResult prepareInstallerBoot(WindowsWorkflowSnapshot current,
                                                               String installerMediaRecordId,
                                                               File optionalDriverIso,
                                                               String optionalDriverExpectedSha256,
                                                               String qemuImgBinaryPath,
                                                               File uefiVarsTemplate,
                                                               String fsType,
                                                               long freeBytes,
                                                               long availableHostRamMB,
                                                               boolean lowMemoryFlag,
                                                               QemuEngineProbe.EngineReport probe)
            throws IOException, InterruptedException, JSONException {
        if (current == null || current.config == null) {
            return failBuild("Windows workflow snapshot missing config");
        }
        WindowsVmConfig cfg = current.config;
        WindowsOsCatalog.WindowsCatalogEntry cat = WindowsOsCatalog.findById(cfg.windowsOsId);
        VmInstance instance = vmManager.registerOrGet(cfg.toVmProfile());
        File vmDir = instance.getInstanceDir();

        // 1. RAM Guard safety check (crucial for OPPO CPH2269 / low-end ARM64 hosts)
        RamGuard.Decision ram = RamGuard.evaluate(availableHostRamMB,
                vmManager.getAllocatedRamByActiveVmsMB(), cfg.ramMB,
                vmManager.getRamSafetyMarginMB(), lowMemoryFlag);
        if (!ram.isAllowed()) {
            persistState(vmDir, WindowsInstallState.VM_ERROR, cfg, installerMediaRecordId, "", false, 0L, ram.message);
            return failBuild(ram.message);
        }

        // 2. Validate Windows installer ISO (never attach corrupted/unverified/mismatched ISO)
        persistState(vmDir, WindowsInstallState.MEDIA_VALIDATION, cfg, installerMediaRecordId, "", false, 0L,
                "Validating Windows installation ISO");
        WindowsMediaManager.MediaValidationResult isoCheck =
                mediaManager.validateMediaReadyForAttach(installerMediaRecordId, cat, cfg.architecture);
        if (!isoCheck.valid) {
            persistState(vmDir, WindowsInstallState.VM_ERROR, cfg, installerMediaRecordId, "", false, 0L, isoCheck.message);
            return failBuild(isoCheck.message);
        }

        // 3. Validate optional driver ISO and VirtIO controller compatibility
        persistState(vmDir, WindowsInstallState.DRIVER_VALIDATION, cfg, installerMediaRecordId, "", false, 0L,
                "Validating driver media and storage controller");
        String driverIsoPath = "";
        boolean driverAttached = false;
        if (optionalDriverIso != null) {
            WindowsDriverManager.DriverCheckResult drvFileCheck =
                    WindowsDriverManager.validateDriverIsoFile(optionalDriverIso, optionalDriverExpectedSha256);
            if (!drvFileCheck.compatible) {
                persistState(vmDir, WindowsInstallState.VM_ERROR, cfg, installerMediaRecordId, "", false, 0L,
                        drvFileCheck.message);
                return failBuild(drvFileCheck.message);
            }
            driverIsoPath = optionalDriverIso.getAbsolutePath();
            driverAttached = true;
        }
        WindowsDriverManager.DriverCheckResult ctrlCheck =
                WindowsDriverManager.validateStorageController(cat, cfg.architecture, cfg.storageController, driverAttached);
        if (!ctrlCheck.compatible) {
            persistState(vmDir, WindowsInstallState.VM_ERROR, cfg, installerMediaRecordId, "", false, 0L,
                    ctrlCheck.message);
            return failBuild(ctrlCheck.message);
        }

        // Lock installation ISO against accidental deletion while attached
        mediaManager.getLocalMediaManager().acquireUsage(installerMediaRecordId, instance.getVmId());

        // 4. Create or validate independent Windows virtual disk
        persistState(vmDir, WindowsInstallState.DISK_CREATION, cfg, installerMediaRecordId, "", false, 0L,
                "Preparing Windows virtual disk");
        if (cfg.diskPath.isEmpty()) {
            String diskName = cfg.vmId + "_win_root." + cfg.diskFormat;
            VirtualDiskManager.DiskMetadata meta = diskManager.createDisk(
                    cfg.vmId, VmRuntime.State.STOPPED, qemuImgBinaryPath, vmDir,
                    diskName, cfg.diskFormat, cfg.diskSizeMB, fsType, freeBytes);
            cfg = cfg.withDisk(meta.diskPath, cfg.diskSizeMB, cfg.diskFormat);
        } else {
            VirtualDiskManager.DiskHealth health = diskManager.inspectDisk(cfg.diskPath, cfg.diskFormat);
            if (!health.isHealthy()) {
                persistState(vmDir, WindowsInstallState.VM_ERROR, cfg, installerMediaRecordId, "", false, 0L,
                        health.message);
                return failBuild(health.message);
            }
        }
        long diskBytesBefore = new File(cfg.diskPath).length();

        // 5. Validate BIOS/UEFI firmware and provision persistent per-VM NVRAM vars if required
        persistState(vmDir, WindowsInstallState.FIRMWARE_VALIDATION, cfg, installerMediaRecordId, "", false,
                diskBytesBefore, "Validating Windows firmware");
        if (cfg.firmwareType.isUefi() && cfg.firmwareVarsPath.isEmpty() && uefiVarsTemplate != null) {
            File varsFile = FirmwareManager.ensurePerVmVarsFile(uefiVarsTemplate, vmDir, cfg.vmId + "_win_uefi_vars.fd");
            cfg = cfg.withFirmware(cfg.firmwareType, cfg.firmwareCodePath, varsFile.getAbsolutePath());
        }
        FirmwareManager.ValidationResult fw = FirmwareManager.validate(cfg.toFirmwareValidationProxy());
        if (!fw.valid) {
            persistState(vmDir, WindowsInstallState.VM_ERROR, cfg, installerMediaRecordId, "", false,
                    diskBytesBefore, fw.message);
            return failBuild(fw.message);
        }

        // Attach validated installer ISO (+ optional driver ISO)
        LocalMediaStore.LocalMediaRecord rec = isoCheck.record;
        String installerPath = rec.storageType == LocalMediaStore.StorageType.APP_PRIVATE_FILE
                ? rec.localFilePath : rec.safDocumentUri;
        cfg = cfg.withMedia(installerPath, true, driverIsoPath, driverAttached, LinuxVmConfig.BootOrder.ISO_FIRST);

        boolean kvmAvail = probe != null && probe.kvmAccessibleReadWrite;
        String binPath = probe == null ? null : new File(probe.nativeLibDir,
                LinuxVmConfig.defaultQemuBinaryFor(cfg.architecture)).getAbsolutePath();
        QemuCommandBuilder.BuildResult cmd = WindowsFullSystemCommandBuilder.build(
                cfg, binPath, instance.getQmpSocketPath(), instance.getSerialSocketPath(), kvmAvail);
        if (!cmd.isValid()) {
            persistState(vmDir, WindowsInstallState.VM_ERROR, cfg, installerMediaRecordId, "", false,
                    diskBytesBefore, String.join("; ", cmd.errors));
            return cmd;
        }

        persistState(vmDir, WindowsInstallState.INSTALLER_BOOTING, cfg, installerMediaRecordId,
                driverAttached ? driverIsoPath : "", false, diskBytesBefore,
                "Prepared Windows installer boot command (" + cfg.windowsOsId + ", " + cfg.architecture + ")");
        return cmd;
    }

    /**
     * Marks Windows installation complete ONLY with reliable evidence (healthy virtual disk
     * plus clean exit AND modified disk size or explicit confirmation). Detaches installer
     * and driver ISOs and releases the Phase 2 media usage lock.
     */
    public WindowsWorkflowSnapshot completeInstallationWithEvidence(WindowsWorkflowSnapshot current,
                                                                    boolean installerExitedCleanly,
                                                                    boolean userConfirmedInstalled)
            throws IOException, JSONException {
        if (current == null || current.config == null) {
            throw new IllegalArgumentException("Windows workflow snapshot missing config");
        }
        VmInstance instance = vmManager.registerOrGet(current.config.toVmProfile());
        File vmDir = instance.getInstanceDir();

        VirtualDiskManager.DiskHealth health = diskManager.inspectDisk(
                current.config.diskPath, current.config.diskFormat);
        if (!health.isHealthy()) {
            return persistState(vmDir, WindowsInstallState.VM_ERROR, current.config,
                    current.attachedInstallerMediaId, current.attachedDriverMediaId,
                    false, current.diskBytesBeforeInstall,
                    "Cannot mark Windows install complete: " + health.message);
        }
        boolean diskModified = health.fileSizeBytes > current.diskBytesBeforeInstall;
        if (!installerExitedCleanly || (!diskModified && !userConfirmedInstalled)) {
            return persistState(vmDir, WindowsInstallState.INSTALLATION_IN_PROGRESS, current.config,
                    current.attachedInstallerMediaId, current.attachedDriverMediaId,
                    false, current.diskBytesBeforeInstall,
                    "Insufficient evidence to mark Windows installation complete (exitClean="
                            + installerExitedCleanly + ", diskModified=" + diskModified
                            + ", userConfirmed=" + userConfirmedInstalled + ").");
        }

        if (!current.attachedInstallerMediaId.isEmpty()) {
            mediaManager.getLocalMediaManager().releaseUsage(current.attachedInstallerMediaId, instance.getVmId());
        }
        WindowsVmConfig installedCfg = current.config.withMedia("", false, "", false, LinuxVmConfig.BootOrder.DISK_ONLY);
        return persistState(vmDir, WindowsInstallState.INSTALLATION_COMPLETED, installedCfg,
                "", "", true, health.fileSizeBytes,
                "Windows installation completed; installer and driver ISOs detached; virtual disk preserved.");
    }

    /**
     * Builds the QEMU command to boot the installed Windows VM strictly from its preserved virtual disk.
     */
    public QemuCommandBuilder.BuildResult prepareInstalledSystemBoot(WindowsWorkflowSnapshot current,
                                                                     long availableHostRamMB,
                                                                     boolean lowMemoryFlag,
                                                                     QemuEngineProbe.EngineReport probe)
            throws IOException, JSONException {
        if (current == null || current.config == null) {
            return failBuild("Windows workflow snapshot missing config");
        }
        VmInstance instance = vmManager.registerOrGet(current.config.toVmProfile());
        File vmDir = instance.getInstanceDir();

        RamGuard.Decision ram = RamGuard.evaluate(availableHostRamMB,
                vmManager.getAllocatedRamByActiveVmsMB(), current.config.ramMB,
                vmManager.getRamSafetyMarginMB(), lowMemoryFlag);
        if (!ram.isAllowed()) {
            persistState(vmDir, WindowsInstallState.VM_ERROR, current.config, "", "",
                    current.installationVerifiedByEvidence, current.diskBytesBeforeInstall, ram.message);
            return failBuild(ram.message);
        }

        VirtualDiskManager.DiskHealth health = diskManager.inspectDisk(
                current.config.diskPath, current.config.diskFormat);
        if (!health.isHealthy()) {
            persistState(vmDir, WindowsInstallState.VM_ERROR, current.config, "", "",
                    current.installationVerifiedByEvidence, current.diskBytesBeforeInstall, health.message);
            return failBuild(health.message);
        }

        FirmwareManager.ValidationResult fw = FirmwareManager.validate(current.config.toFirmwareValidationProxy());
        if (!fw.valid) {
            persistState(vmDir, WindowsInstallState.VM_ERROR, current.config, "", "",
                    current.installationVerifiedByEvidence, current.diskBytesBeforeInstall, fw.message);
            return failBuild(fw.message);
        }

        // Boot strictly from preserved disk (ISOs detached)
        WindowsVmConfig bootCfg = current.config.withMedia("", false, "", false, LinuxVmConfig.BootOrder.DISK_ONLY);
        boolean kvmAvail = probe != null && probe.kvmAccessibleReadWrite;
        String binPath = probe == null ? null : new File(probe.nativeLibDir,
                LinuxVmConfig.defaultQemuBinaryFor(bootCfg.architecture)).getAbsolutePath();
        QemuCommandBuilder.BuildResult cmd = WindowsFullSystemCommandBuilder.build(
                bootCfg, binPath, instance.getQmpSocketPath(), instance.getSerialSocketPath(),
                kvmAvail, current.installationVerifiedByEvidence);
        if (cmd.isValid()) {
            persistState(vmDir, WindowsInstallState.INSTALLED_SYSTEM_BOOTING, bootCfg, "", "",
                    current.installationVerifiedByEvidence, health.fileSizeBytes,
                    "Prepared installed Windows boot from virtual disk (ISOs detached).");
        }
        return cmd;
    }

    public WindowsWorkflowSnapshot loadSnapshot(File vmDir) {
        File file = new File(vmDir, STATE_FILENAME);
        if (!file.isFile()) return null;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) file.length()];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return WindowsWorkflowSnapshot.fromJson(new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return null;
        }
    }

    private WindowsWorkflowSnapshot persistState(File vmDir,
                                                 WindowsInstallState state,
                                                 WindowsVmConfig cfg,
                                                 String installerMediaId,
                                                 String driverMediaId,
                                                 boolean verified,
                                                 long diskBytesBefore,
                                                 String msg) throws IOException, JSONException {
        WindowsWorkflowSnapshot snap = new WindowsWorkflowSnapshot(
                state, cfg, installerMediaId, driverMediaId, verified, diskBytesBefore, msg, System.currentTimeMillis());
        if (!vmDir.exists() && !vmDir.mkdirs()) {
            throw new IOException("Could not create VM directory: " + vmDir.getAbsolutePath());
        }
        File target = new File(vmDir, STATE_FILENAME);
        File tmp = new File(vmDir, STATE_FILENAME + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(snap.toJson().toString(2).getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (target.exists()) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for " + target.getAbsolutePath());
        }
        return snap;
    }

    private static QemuCommandBuilder.BuildResult failBuild(String error) {
        return new QemuCommandBuilder.BuildResult(
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.singletonList(error));
    }
}
