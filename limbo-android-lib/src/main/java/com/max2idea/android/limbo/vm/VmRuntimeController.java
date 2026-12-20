/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import com.max2idea.android.limbo.console.SerialTransport;
import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;
import com.max2idea.android.limbo.qmp.QmpSession;

import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;

/**
 * Per-VM runtime controller owning isolated QMP, serial console, diagnostics logger,
 * validated QEMU command generation, and safe lifecycle execution without affecting other VMs.
 */
public class VmRuntimeController implements Closeable {

    private final VmInstance instance;
    private final VmLifecycleManager lifecycleManager;
    private final VmDiagnosticsLogger logger;
    private final QmpSession qmpSession;
    private final SerialTransport serialTransport;

    public VmRuntimeController(VmInstance instance, VmLifecycleManager lifecycleManager) {
        this(instance,
                lifecycleManager,
                new VmDiagnosticsLogger(instance.getVmId(), instance.getInstanceDir()),
                new QmpSession(instance.getVmId(), instance.getQmpSocketPath()),
                new SerialTransport(instance.getVmId(), instance.getSerialSocketPath()));
    }

    public VmRuntimeController(VmInstance instance,
                               VmLifecycleManager lifecycleManager,
                               VmDiagnosticsLogger logger,
                               QmpSession qmpSession,
                               SerialTransport serialTransport) {
        this.instance = instance;
        this.lifecycleManager = lifecycleManager;
        this.logger = logger;
        this.qmpSession = qmpSession;
        this.serialTransport = serialTransport;
    }

    public VmInstance getInstance() {
        return instance;
    }

    public VmDiagnosticsLogger getLogger() {
        return logger;
    }

    public QmpSession getQmpSession() {
        return qmpSession;
    }

    public SerialTransport getSerialTransport() {
        return serialTransport;
    }

    public VmRuntime.State getState() {
        return lifecycleManager.getState(instance.getVmId());
    }

    /**
     * Validates profile, RAM safety, port conflicts, and constructs QEMU argv without touching other VMs.
     */
    public QemuCommandBuilder.BuildResult prepareLaunch(String qemuBinaryName,
                                                        String baseRomDir,
                                                        String stagedSharedFolderPath,
                                                        boolean enableMttcg,
                                                        RamGuard.Decision ramDecision,
                                                        List<SshForwardConfig.ForwardRule> otherActiveForwards) {
        if (ramDecision != null && !ramDecision.isAllowed()) {
            logger.error(VmDiagnosticsLogger.Category.RUNTIME, "RAM Guard rejected launch: " + ramDecision.message, null);
            QemuCommandBuilder.BuildResult rejected = new QemuCommandBuilder.BuildResult(
                    java.util.Collections.emptyList(),
                    java.util.Collections.emptyList(),
                    java.util.Collections.singletonList(ramDecision.message));
            return rejected;
        }
        if (ramDecision != null && ramDecision.status == RamGuard.Status.WARN) {
            logger.warn(VmDiagnosticsLogger.Category.RUNTIME, "RAM Guard warning: " + ramDecision.message);
        }

        VmProfile profile = instance.getProfile();
        if (profile.hostForwarding != null && !profile.hostForwarding.trim().isEmpty()) {
            try {
                List<SshForwardConfig.ForwardRule> rules =
                        SshForwardConfig.parseAndValidate(profile.hostForwarding, profile.lanAccessEnabled);
                List<String> conflicts = SshForwardConfig.findPortConflicts(rules, otherActiveForwards);
                if (!conflicts.isEmpty()) {
                    logger.error(VmDiagnosticsLogger.Category.NETWORK, "Port conflicts: " + conflicts, null);
                    return new QemuCommandBuilder.BuildResult(
                            java.util.Collections.emptyList(),
                            java.util.Collections.emptyList(),
                            conflicts);
                }
            } catch (IllegalArgumentException e) {
                logger.error(VmDiagnosticsLogger.Category.NETWORK, "Invalid host forwarding: " + e.getMessage(), e);
                return new QemuCommandBuilder.BuildResult(
                        java.util.Collections.emptyList(),
                        java.util.Collections.emptyList(),
                        java.util.Collections.singletonList(e.getMessage()));
            }
        }

        QemuCommandBuilder.BuildResult buildResult = QemuCommandBuilder.build(
                profile,
                qemuBinaryName,
                baseRomDir,
                instance.getQmpSocketPath(),
                instance.getSerialSocketPath(),
                stagedSharedFolderPath,
                enableMttcg);

        if (buildResult.isValid()) {
            logger.info(VmDiagnosticsLogger.Category.QEMU_STARTUP,
                    "Prepared QEMU argv (" + buildResult.args.size() + " args) for " + instance.getVmId());
        } else {
            logger.error(VmDiagnosticsLogger.Category.QEMU_STARTUP,
                    "Failed to prepare QEMU argv: " + buildResult.errors, null);
        }
        return buildResult;
    }

    public boolean beginStart() {
        boolean acquired = lifecycleManager.tryAcquireStart(instance, "Starting VM instance");
        if (acquired) {
            instance.ensureDirectories();
            logger.info(VmDiagnosticsLogger.Category.RUNTIME, "Acquired start lock");
        } else {
            logger.warn(VmDiagnosticsLogger.Category.RUNTIME,
                    "Rejected duplicate start while in state " + getState());
        }
        return acquired;
    }

    public void markRunning(long nativeHandleId, int allocatedRamMB) {
        instance.getRuntime().setNativeHandleId(nativeHandleId);
        instance.getRuntime().setAllocatedRamMB(allocatedRamMB);
        instance.getRuntime().setStartedAtMs(System.currentTimeMillis());
        lifecycleManager.transition(instance, VmRuntime.State.RUNNING, "VM running");
        logger.info(VmDiagnosticsLogger.Category.RUNTIME,
                "VM running (handle=" + nativeHandleId + ", ramMB=" + allocatedRamMB + ")");
    }

    public void pauseViaQmp() throws IOException {
        if (getState() != VmRuntime.State.RUNNING) {
            throw new IllegalStateException("Cannot pause VM in state " + getState());
        }
        JSONObject resp = qmpSession.pause();
        if (resp.has("error")) {
            String msg = "QMP pause failed: " + resp;
            logger.error(VmDiagnosticsLogger.Category.QMP, msg, null);
            throw new IOException(msg);
        }
        lifecycleManager.transition(instance, VmRuntime.State.PAUSED, "Paused via QMP");
        logger.info(VmDiagnosticsLogger.Category.QMP, "VM paused");
    }

    public void resumeViaQmp() throws IOException {
        if (getState() != VmRuntime.State.PAUSED) {
            throw new IllegalStateException("Cannot resume VM in state " + getState());
        }
        JSONObject resp = qmpSession.resume();
        if (resp.has("error")) {
            String msg = "QMP resume failed: " + resp;
            logger.error(VmDiagnosticsLogger.Category.QMP, msg, null);
            throw new IOException(msg);
        }
        lifecycleManager.transition(instance, VmRuntime.State.RUNNING, "Resumed via QMP");
        logger.info(VmDiagnosticsLogger.Category.QMP, "VM resumed");
    }

    public void restartViaQmp() throws IOException {
        if (getState() != VmRuntime.State.RUNNING && getState() != VmRuntime.State.PAUSED) {
            throw new IllegalStateException("Cannot restart VM in state " + getState());
        }
        JSONObject resp = qmpSession.systemReset();
        if (resp.has("error")) {
            String msg = "QMP restart failed: " + resp;
            logger.error(VmDiagnosticsLogger.Category.QMP, msg, null);
            throw new IOException(msg);
        }
        if (getState() == VmRuntime.State.PAUSED) {
            lifecycleManager.transition(instance, VmRuntime.State.RUNNING, "Restarted via QMP");
        }
        logger.info(VmDiagnosticsLogger.Category.QMP, "VM reset requested");
    }

    public void stopGracefully() {
        VmRuntime.State current = getState();
        if (current == VmRuntime.State.STOPPED) {
            closeChannels();
            return;
        }
        if (lifecycleManager.isTransitionAllowed(current, VmRuntime.State.STOPPING)) {
            lifecycleManager.transition(instance, VmRuntime.State.STOPPING, "Stopping VM");
        }
        try {
            if (qmpSession.isConnected()) {
                qmpSession.quit();
            }
        } catch (IOException e) {
            logger.warn(VmDiagnosticsLogger.Category.QMP, "Graceful QMP quit failed: " + e.getMessage());
        } finally {
            closeChannels();
            instance.getRuntime().setExitCode(0);
            lifecycleManager.transition(instance, VmRuntime.State.STOPPED, "VM stopped cleanly");
            logger.info(VmDiagnosticsLogger.Category.RUNTIME, "VM stopped cleanly");
        }
    }

    /**
     * Forces termination cleanup for this VM instance ONLY when explicitly authorized by the user.
     * Never affects any other VM instance.
     */
    public void forceStopWithAuthorization(boolean userAuthorized, String reason) {
        if (!userAuthorized) {
            logger.warn(VmDiagnosticsLogger.Category.RUNTIME,
                    "Rejected unauthorized forced termination attempt for " + instance.getVmId());
            throw new SecurityException("Forced VM termination requires explicit user authorization.");
        }
        String effectiveReason = (reason == null || reason.trim().isEmpty())
                ? "Force-stopped by authorized user" : reason.trim();
        VmRuntime.State current = getState();
        if (current == VmRuntime.State.STOPPED) {
            closeChannels();
            return;
        }
        if (lifecycleManager.isTransitionAllowed(current, VmRuntime.State.STOPPING)) {
            lifecycleManager.transition(instance, VmRuntime.State.STOPPING, effectiveReason);
        }
        try {
            closeChannels();
        } finally {
            instance.getRuntime().setExitCode(-9);
            instance.getRuntime().setLastError(effectiveReason);
            if (lifecycleManager.isTransitionAllowed(getState(), VmRuntime.State.STOPPED)) {
                lifecycleManager.transition(instance, VmRuntime.State.STOPPED, effectiveReason);
            } else {
                instance.getRuntime().setAllocatedRamMB(0);
                instance.getRuntime().setNativeHandleId(-1L);
                instance.getRuntime().setState(VmRuntime.State.STOPPED);
            }
            logger.warn(VmDiagnosticsLogger.Category.RUNTIME, "Forced VM stop completed: " + effectiveReason);
        }
    }

    public void handleUnexpectedCrash(int exitCode, String errorMessage, Throwable cause) {
        closeChannels();
        instance.getRuntime().setExitCode(exitCode);
        String msg = errorMessage != null ? errorMessage : "Unexpected VM termination (exitCode=" + exitCode + ")";
        logger.error(VmDiagnosticsLogger.Category.CRASH, msg, cause);
        if (lifecycleManager.isTransitionAllowed(getState(), VmRuntime.State.ERROR)) {
            lifecycleManager.transition(instance, VmRuntime.State.ERROR, msg);
        } else {
            instance.getRuntime().setLastError(msg);
            instance.getRuntime().setAllocatedRamMB(0);
            instance.getRuntime().setNativeHandleId(-1L);
        }
    }

    public void closeChannels() {
        try {
            serialTransport.disconnect();
        } catch (Exception ignored) {
        }
        try {
            qmpSession.close();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void close() {
        closeChannels();
    }
}
