/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

import com.max2idea.android.limbo.catalog.LocalMediaManager;
import com.max2idea.android.limbo.catalog.LocalMediaStore;
import com.max2idea.android.limbo.catalog.OsCatalogModels;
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
import java.util.List;

/**
 * State-driven full-system QEMU Linux installation lifecycle orchestrator.
 *
 * <p>Reuses {@link LocalMediaManager} (Phase 2), {@link VirtualDiskManager}, {@link FirmwareManager},
 * {@link QemuEngineProbe}, {@link LinuxFullSystemCommandBuilder}, {@link VmManager}, and {@link RamGuard}.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>NEVER falsely marks {@link InstallState#INSTALLATION_COMPLETED} just because QEMU started.</li>
 *   <li>Requires explicit lifecycle evidence (modified non-empty virtual disk + installer exit/completion).</li>
 *   <li>Detaches installation ISO cleanly when booting the installed guest OS from virtual disk.</li>
 *   <li>Locks installation ISO via {@link LocalMediaManager#acquireUsage} while attached/installing.</li>
 *   <li>Preserves installed guest disks across shutdown and restart.</li>
 * </ul>
 */
public class LinuxInstallWorkflowManager {

    public static final String STATE_FILENAME = "install_state.json";

    public enum InstallState {
        VM_NOT_CREATED,
        VM_CONFIGURED,
        MEDIA_VALIDATION,
        DISK_CREATION,
        FIRMWARE_VALIDATION,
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

    public static final class WorkflowSnapshot {
        public final InstallState state;
        public final LinuxVmConfig config;
        public final String attachedMediaRecordId;
        public final boolean installationVerifiedByEvidence;
        public final long diskBytesBeforeInstall;
        public final String lastMessage;
        public final long updatedAtMs;

        public WorkflowSnapshot(InstallState state,
                                LinuxVmConfig config,
                                String attachedMediaRecordId,
                                boolean installationVerifiedByEvidence,
                                long diskBytesBeforeInstall,
                                String lastMessage,
                                long updatedAtMs) {
            this.state = state;
            this.config = config;
            this.attachedMediaRecordId = attachedMediaRecordId == null ? "" : attachedMediaRecordId;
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
            obj.put("attachedMediaRecordId", attachedMediaRecordId);
            obj.put("installationVerifiedByEvidence", installationVerifiedByEvidence);
            obj.put("diskBytesBeforeInstall", diskBytesBeforeInstall);
            obj.put("lastMessage", lastMessage);
            obj.put("updatedAtMs", updatedAtMs);
            return obj;
        }

        public static WorkflowSnapshot fromJson(JSONObject obj) {
            JSONObject cfgObj = obj.optJSONObject("config");
            return new WorkflowSnapshot(
                    InstallState.valueOf(obj.optString("state", InstallState.VM_NOT_CREATED.name())),
                    cfgObj == null ? null : LinuxVmConfig.fromJson(cfgObj),
                    obj.optString("attachedMediaRecordId", ""),
                    obj.optBoolean("installationVerifiedByEvidence", false),
                    obj.optLong("diskBytesBeforeInstall", 0L),
                    obj.optString("lastMessage", ""),
                    obj.optLong("updatedAtMs", 0L)
            );
        }
    }

    private final VmManager vmManager;
    private final LocalMediaManager mediaManager;
    private final VirtualDiskManager diskManager;

    public LinuxInstallWorkflowManager(VmManager vmManager,
                                       LocalMediaManager mediaManager,
                                       VirtualDiskManager diskManager) {
        if (vmManager == null) throw new IllegalArgumentException("vmManager required");
        if (mediaManager == null) throw new IllegalArgumentException("mediaManager required");
        if (diskManager == null) throw new IllegalArgumentException("diskManager required");
        this.vmManager = vmManager;
        this.mediaManager = mediaManager;
        this.diskManager = diskManager;
    }

    public WorkflowSnapshot configureVm(LinuxVmConfig config) throws IOException, JSONException {
        List<String> errs = config.validate(false);
        if (!errs.isEmpty()) {
            throw new IllegalArgumentException("Invalid VM configuration: " + errs.get(0));
        }
        VmInstance instance = vmManager.registerOrGet(config.toVmProfile());
        WorkflowSnapshot snap = new WorkflowSnapshot(
                InstallState.VM_CONFIGURED, config, "", false, 0L,
                "VM configured for " + config.guestOsId + " (" + config.guestArchitecture + ")",
                System.currentTimeMillis());
        saveSnapshot(instance.getInstanceDir(), snap);
        return snap;
    }

    /**
     * Step 1-4: Validates verified ISO (Phase 2), creates independent virtual disk,
     * validates BIOS/UEFI firmware (and provisions per-VM UEFI VARS copy), and prepares
     * the exact QEMU installer boot command line.
     */
    public QemuCommandBuilder.BuildResult prepareInstallerBoot(WorkflowSnapshot current,
                                                               String mediaRecordId,
                                                               String qemuImgBinaryPath,
                                                               File uefiVarsTemplate,
                                                               String fsType,
                                                               long freeBytes,
                                                               long availableHostRamMB,
                                                               boolean lowMemoryFlag,
                                                               QemuEngineProbe.EngineReport probe)
            throws IOException, InterruptedException, JSONException {
        VmInstance instance = vmManager.registerOrGet(current.config.toVmProfile());
        File vmDir = instance.getInstanceDir();

        // 1. Validate RAM safety for low-end Android host
        RamGuard.Decision ram = RamGuard.evaluate(availableHostRamMB,
                vmManager.getAllocatedRamByActiveVmsMB(), current.config.ramMB,
                vmManager.getRamSafetyMarginMB(), lowMemoryFlag);
        if (!ram.isAllowed()) {
            persistState(vmDir, InstallState.VM_ERROR, current.config, mediaRecordId, false, 0L, ram.message);
            return failBuild(ram.message);
        }

        // 2. Validate verified Phase 2 installation ISO
        persistState(vmDir, InstallState.MEDIA_VALIDATION, current.config, mediaRecordId, false, 0L, "Validating ISO");
        LocalMediaStore.LocalMediaRecord media = mediaManager.getStore().getRecord(mediaRecordId);
        if (media == null || !media.isReadyForInstall()) {
            String msg = "Installation media is not verified or ready for install: " + mediaRecordId;
            persistState(vmDir, InstallState.VM_ERROR, current.config, mediaRecordId, false, 0L, msg);
            return failBuild(msg);
        }
        if (!media.architecture.matchesExactly(current.config.guestArchitecture)) {
            String msg = "Architecture mismatch: ISO is " + media.architecture
                    + " but VM expects " + current.config.guestArchitecture;
            persistState(vmDir, InstallState.VM_ERROR, current.config, mediaRecordId, false, 0L, msg);
            return failBuild(msg);
        }
        if (media.storageType == LocalMediaStore.StorageType.APP_PRIVATE_FILE
                && !new File(media.localFilePath).isFile()) {
            String msg = "Verified ISO file is missing on disk: " + media.localFilePath;
            persistState(vmDir, InstallState.VM_ERROR, current.config, mediaRecordId, false, 0L, msg);
            return failBuild(msg);
        }

        // Lock ISO against accidental deletion during installation
        mediaManager.acquireUsage(mediaRecordId, instance.getVmId());

        // 3. Create or validate independent virtual disk
        persistState(vmDir, InstallState.DISK_CREATION, current.config, mediaRecordId, false, 0L, "Preparing virtual disk");
        LinuxVmConfig cfg = current.config;
        if (cfg.diskPath.isEmpty()) {
            String diskName = cfg.vmId + "_root." + cfg.diskFormat;
            VirtualDiskManager.DiskMetadata meta = diskManager.createDisk(
                    cfg.vmId, VmRuntime.State.STOPPED, qemuImgBinaryPath, vmDir,
                    diskName, cfg.diskFormat, cfg.diskSizeMB, fsType, freeBytes);
            cfg = cfg.withDisk(meta.diskPath, cfg.diskSizeMB, cfg.diskFormat);
        } else {
            VirtualDiskManager.DiskHealth health = diskManager.inspectDisk(cfg.diskPath, cfg.diskFormat);
            if (!health.isHealthy()) {
                String msg = "Virtual disk check failed: " + health.message;
                persistState(vmDir, InstallState.VM_ERROR, cfg, mediaRecordId, false, 0L, msg);
                return failBuild(msg);
            }
        }
        long diskBytesBefore = new File(cfg.diskPath).length();

        // 4. Validate firmware & provision independent writable UEFI VARS file if required
        persistState(vmDir, InstallState.FIRMWARE_VALIDATION, cfg, mediaRecordId, false, diskBytesBefore, "Validating firmware");
        if (cfg.firmwareType.isUefi() && cfg.firmwareVarsPath.isEmpty() && uefiVarsTemplate != null) {
            File varsFile = FirmwareManager.ensurePerVmVarsFile(uefiVarsTemplate, vmDir, cfg.vmId + "_uefi_vars.fd");
            cfg = cfg.withFirmware(cfg.firmwareType, cfg.firmwareCodePath, varsFile.getAbsolutePath());
        }
        FirmwareManager.ValidationResult fw = FirmwareManager.validate(cfg);
        if (!fw.valid) {
            persistState(vmDir, InstallState.VM_ERROR, cfg, mediaRecordId, false, diskBytesBefore, fw.message);
            return failBuild(fw.message);
        }

        // Attach verified ISO for installer boot
        String isoPath = media.storageType == LocalMediaStore.StorageType.APP_PRIVATE_FILE
                ? media.localFilePath : media.safDocumentUri;
        cfg = cfg.withAttachedIso(isoPath, true, LinuxVmConfig.BootOrder.ISO_FIRST);

        // Build full-system QEMU installer command line
        boolean kvmAvail = probe != null && probe.kvmAccessibleReadWrite;
        QemuCommandBuilder.BuildResult cmd = LinuxFullSystemCommandBuilder.build(
                cfg,
                probe == null ? null : new File(probe.nativeLibDir,
                        LinuxVmConfig.defaultQemuBinaryFor(cfg.guestArchitecture)).getAbsolutePath(),
                instance.getQmpSocketPath(),
                instance.getSerialSocketPath(),
                kvmAvail);
        if (!cmd.isValid()) {
            persistState(vmDir, InstallState.VM_ERROR, cfg, mediaRecordId, false, diskBytesBefore,
                    String.join("; ", cmd.errors));
            return cmd;
        }

        persistState(vmDir, InstallState.INSTALLER_BOOTING, cfg, mediaRecordId, false, diskBytesBefore,
                "Prepared installer boot command (" + cfg.guestArchitecture + ")");
        return cmd;
    }

    /**
     * Records genuine installation completion ONLY when reliable lifecycle evidence exists:
     * non-empty healthy virtual disk AND either disk bytes changed during install or user confirmed
     * after a clean installer exit (never purely because QEMU started).
     */
    public WorkflowSnapshot completeInstallationWithEvidence(WorkflowSnapshot current,
                                                             boolean installerExitedCleanly,
                                                             boolean userConfirmedInstalled)
            throws IOException, JSONException {
        if (current == null || current.config == null) {
            throw new IllegalArgumentException("Workflow snapshot missing config");
        }
        VmInstance instance = vmManager.registerOrGet(current.config.toVmProfile());
        File vmDir = instance.getInstanceDir();

        VirtualDiskManager.DiskHealth health = diskManager.inspectDisk(
                current.config.diskPath, current.config.diskFormat);
        if (!health.isHealthy()) {
            return persistState(vmDir, InstallState.VM_ERROR, current.config, current.attachedMediaRecordId,
                    false, current.diskBytesBeforeInstall,
                    "Cannot mark installation complete: " + health.message);
        }
        boolean diskModified = health.fileSizeBytes > current.diskBytesBeforeInstall;
        if (!installerExitedCleanly || (!diskModified && !userConfirmedInstalled)) {
            return persistState(vmDir, InstallState.INSTALLATION_IN_PROGRESS, current.config,
                    current.attachedMediaRecordId, false, current.diskBytesBeforeInstall,
                    "Insufficient evidence to mark installation complete (exitClean="
                            + installerExitedCleanly + ", diskModified=" + diskModified
                            + ", userConfirmed=" + userConfirmedInstalled + ").");
        }

        // Release ISO lock and detach ISO cleanly for independent disk boot
        if (!current.attachedMediaRecordId.isEmpty()) {
            mediaManager.releaseUsage(current.attachedMediaRecordId, instance.getVmId());
        }
        LinuxVmConfig installedCfg = current.config.withAttachedIso("", false, LinuxVmConfig.BootOrder.DISK_ONLY);
        return persistState(vmDir, InstallState.INSTALLATION_COMPLETED, installedCfg, "", true,
                health.fileSizeBytes, "Installation completed; ISO detached; disk ready for independent boot.");
    }

    /**
     * Builds the QEMU command line to boot the installed guest OS strictly from its preserved
     * virtual disk (with installation ISO detached).
     */
    public QemuCommandBuilder.BuildResult prepareInstalledSystemBoot(WorkflowSnapshot current,
                                                                     long availableHostRamMB,
                                                                     boolean lowMemoryFlag,
                                                                     QemuEngineProbe.EngineReport probe)
            throws IOException, JSONException {
        if (current == null || current.config == null) {
            return failBuild("Workflow snapshot missing config");
        }
        VmInstance instance = vmManager.registerOrGet(current.config.toVmProfile());
        File vmDir = instance.getInstanceDir();

        RamGuard.Decision ram = RamGuard.evaluate(availableHostRamMB,
                vmManager.getAllocatedRamByActiveVmsMB(), current.config.ramMB,
                vmManager.getRamSafetyMarginMB(), lowMemoryFlag);
        if (!ram.isAllowed()) {
            persistState(vmDir, InstallState.VM_ERROR, current.config, "", current.installationVerifiedByEvidence,
                    current.diskBytesBeforeInstall, ram.message);
            return failBuild(ram.message);
        }

        VirtualDiskManager.DiskHealth health = diskManager.inspectDisk(
                current.config.diskPath, current.config.diskFormat);
        if (!health.isHealthy()) {
            String msg = "Installed disk missing or corrupted: " + health.message;
            persistState(vmDir, InstallState.VM_ERROR, current.config, "", current.installationVerifiedByEvidence,
                    current.diskBytesBeforeInstall, msg);
            return failBuild(msg);
        }

        FirmwareManager.ValidationResult fw = FirmwareManager.validate(current.config);
        if (!fw.valid) {
            persistState(vmDir, InstallState.VM_ERROR, current.config, "", current.installationVerifiedByEvidence,
                    current.diskBytesBeforeInstall, fw.message);
            return failBuild(fw.message);
        }

        // Ensure ISO is detached when booting installed system independently
        LinuxVmConfig bootCfg = current.config.withAttachedIso("", false, LinuxVmConfig.BootOrder.DISK_ONLY);
        boolean kvmAvail = probe != null && probe.kvmAccessibleReadWrite;
        QemuCommandBuilder.BuildResult cmd = LinuxFullSystemCommandBuilder.build(
                bootCfg,
                probe == null ? null : new File(probe.nativeLibDir,
                        LinuxVmConfig.defaultQemuBinaryFor(bootCfg.guestArchitecture)).getAbsolutePath(),
                instance.getQmpSocketPath(),
                instance.getSerialSocketPath(),
                kvmAvail);
        if (cmd.isValid()) {
            persistState(vmDir, InstallState.INSTALLED_SYSTEM_BOOTING, bootCfg, "",
                    current.installationVerifiedByEvidence, health.fileSizeBytes,
                    "Prepared installed-system boot from virtual disk (ISO detached).");
        }
        return cmd;
    }

    public WorkflowSnapshot loadSnapshot(File vmDir) {
        File file = new File(vmDir, STATE_FILENAME);
        if (!file.isFile()) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) file.length()];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return WorkflowSnapshot.fromJson(new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return null;
        }
    }

    public WorkflowSnapshot transition(WorkflowSnapshot current, InstallState nextState, String message)
            throws IOException, JSONException {
        VmInstance instance = vmManager.registerOrGet(current.config.toVmProfile());
        return persistState(instance.getInstanceDir(), nextState, current.config,
                current.attachedMediaRecordId, current.installationVerifiedByEvidence,
                current.diskBytesBeforeInstall, message);
    }

    private WorkflowSnapshot persistState(File vmDir,
                                          InstallState state,
                                          LinuxVmConfig cfg,
                                          String mediaId,
                                          boolean verified,
                                          long diskBytesBefore,
                                          String msg) throws IOException, JSONException {
        WorkflowSnapshot snap = new WorkflowSnapshot(state, cfg, mediaId, verified, diskBytesBefore,
                msg, System.currentTimeMillis());
        saveSnapshot(vmDir, snap);
        return snap;
    }

    private static void saveSnapshot(File vmDir, WorkflowSnapshot snap) throws IOException, JSONException {
        if (!vmDir.exists() && !vmDir.mkdirs()) {
            throw new IOException("Could not create VM dir: " + vmDir.getAbsolutePath());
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
    }

    private static QemuCommandBuilder.BuildResult failBuild(String error) {
        return new QemuCommandBuilder.BuildResult(
                java.util.Collections.emptyList(),
                java.util.Collections.emptyList(),
                java.util.Collections.singletonList(error));
    }
}
