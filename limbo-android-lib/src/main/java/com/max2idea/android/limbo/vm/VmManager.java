/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import android.content.Context;

import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.security.PathSecurity;
import com.max2idea.android.limbo.storage.StorageManager;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe multi-VM registry managing isolated VM instances, per-VM lifecycle managers,
 * per-VM runtime controllers, cross-VM port conflict detection, RAM Guard accounting,
 * and honest recovery after Android process recreation.
 */
public class VmManager {
    private static volatile VmManager sInstance;

    private final ConcurrentHashMap<String, VmInstance> instances = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, VmRuntimeController> controllers = new ConcurrentHashMap<>();
    private final VmLifecycleManager lifecycleManager = new VmLifecycleManager();
    private final File vmsBaseDir;
    private final VmProfileStore profileStore;
    private volatile long ramSafetyMarginMB = RamGuard.DEFAULT_SAFETY_MARGIN_MB;

    public VmManager(File vmsBaseDir) {
        this.vmsBaseDir = vmsBaseDir;
        this.profileStore = new VmProfileStore(vmsBaseDir);
    }

    public static VmManager getInstance(Context context) {
        if (sInstance == null) {
            synchronized (VmManager.class) {
                if (sInstance == null) {
                    File baseDir = StorageManager.getPrimaryVmsDir(context);
                    sInstance = new VmManager(baseDir);
                }
            }
        }
        return sInstance;
    }

    public File getVmsBaseDir() {
        return vmsBaseDir;
    }

    public VmProfileStore getProfileStore() {
        return profileStore;
    }

    public VmLifecycleManager getLifecycleManager() {
        return lifecycleManager;
    }

    public void setRamSafetyMarginMB(long safetyMarginMB) {
        this.ramSafetyMarginMB = Math.max(128L, safetyMarginMB);
    }

    public long getRamSafetyMarginMB() {
        return ramSafetyMarginMB;
    }

    public VmInstance registerOrGet(VmProfile profile) {
        String safeId = PathSecurity.sanitizeVmId(profile.vmId);
        profile.vmId = safeId;
        VmInstance existing = instances.get(safeId);
        if (existing != null && existing.getRuntime().isActive()) {
            return existing;
        }
        VmInstance created = new VmInstance(profile, vmsBaseDir);
        created.ensureDirectories();
        instances.put(safeId, created);
        controllers.put(safeId, new VmRuntimeController(created, lifecycleManager));
        return created;
    }

    public VmRuntimeController getController(String vmId) {
        if (vmId == null) {
            return null;
        }
        return controllers.get(PathSecurity.sanitizeVmId(vmId));
    }

    public VmInstance getInstanceById(String vmId) {
        if (vmId == null) {
            return null;
        }
        return instances.get(PathSecurity.sanitizeVmId(vmId));
    }

    public List<VmInstance> getAllInstances() {
        return Collections.unmodifiableList(new ArrayList<>(instances.values()));
    }

    public List<VmInstance> getActiveInstances() {
        List<VmInstance> active = new ArrayList<>();
        for (VmInstance instance : instances.values()) {
            if (instance.getRuntime().isActive()) {
                active.add(instance);
            }
        }
        return active;
    }

    public long getAllocatedRamByActiveVmsMB() {
        long total = 0L;
        for (VmInstance instance : instances.values()) {
            if (instance.getRuntime().isActive()) {
                total += instance.getRuntime().getAllocatedRamMB();
            }
        }
        return total;
    }

    public List<SshForwardConfig.ForwardRule> getActiveHostForwards(String excludeVmId) {
        List<SshForwardConfig.ForwardRule> rules = new ArrayList<>();
        String excludeSafe = excludeVmId != null ? PathSecurity.sanitizeVmId(excludeVmId) : null;
        for (VmInstance instance : instances.values()) {
            if (!instance.getRuntime().isActive()) {
                continue;
            }
            if (excludeSafe != null && excludeSafe.equals(instance.getVmId())) {
                continue;
            }
            VmProfile p = instance.getProfile();
            if (p.hostForwarding != null && !p.hostForwarding.trim().isEmpty()) {
                try {
                    rules.addAll(SshForwardConfig.parseAndValidate(p.hostForwarding, p.lanAccessEnabled));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        return rules;
    }

    public RamGuard.Decision evaluateLaunchMemory(Context context, int requestedRamMB) {
        return RamGuard.checkLaunch(context, getAllocatedRamByActiveVmsMB(), requestedRamMB, ramSafetyMarginMB);
    }

    public void markRunning(String vmId, long nativeHandleId, int allocatedRamMB) {
        VmInstance instance = getInstanceById(vmId);
        if (instance == null) {
            return;
        }
        VmRuntimeController controller = getController(vmId);
        if (controller != null && controller.getState() == VmRuntime.State.STOPPED) {
            lifecycleManager.tryAcquireStart(instance, "Starting VM");
        }
        if (controller != null && controller.getState() != VmRuntime.State.RUNNING) {
            controller.markRunning(nativeHandleId, allocatedRamMB);
        } else {
            instance.getRuntime().setNativeHandleId(nativeHandleId);
            instance.getRuntime().setAllocatedRamMB(allocatedRamMB);
            instance.getRuntime().setStartedAtMs(System.currentTimeMillis());
            instance.getRuntime().setState(VmRuntime.State.RUNNING);
        }
        persistRuntimeStateQuietly(vmId, VmRuntime.State.RUNNING, 0, null);
    }

    public void markStopped(String vmId, int exitCode, String error) {
        VmInstance instance = getInstanceById(vmId);
        if (instance == null) {
            return;
        }
        VmRuntimeController controller = getController(vmId);
        if (error != null) {
            if (controller != null) {
                controller.handleUnexpectedCrash(exitCode, error, null);
            } else {
                instance.getRuntime().setAllocatedRamMB(0);
                instance.getRuntime().setExitCode(exitCode);
                instance.getRuntime().setLastError(error);
                instance.getRuntime().setNativeHandleId(-1L);
                instance.getRuntime().setState(VmRuntime.State.ERROR);
            }
            persistRuntimeStateQuietly(vmId, VmRuntime.State.ERROR, exitCode, error);
        } else {
            if (controller != null) {
                controller.closeChannels();
            }
            instance.getRuntime().setExitCode(exitCode);
            instance.getRuntime().setLastError(null);
            if (lifecycleManager.isTransitionAllowed(lifecycleManager.getState(instance.getVmId()), VmRuntime.State.STOPPED)) {
                lifecycleManager.transition(instance, VmRuntime.State.STOPPED, "VM stopped");
            } else {
                instance.getRuntime().setAllocatedRamMB(0);
                instance.getRuntime().setNativeHandleId(-1L);
                instance.getRuntime().setState(VmRuntime.State.STOPPED);
            }
            persistRuntimeStateQuietly(vmId, VmRuntime.State.STOPPED, exitCode, null);
        }
    }

    /**
     * Stops only the targeted VM instance without affecting any unrelated running VM.
     */
    public void stopSingleVm(String vmId) {
        VmRuntimeController controller = getController(vmId);
        if (controller != null) {
            controller.stopGracefully();
            persistRuntimeStateQuietly(vmId, VmRuntime.State.STOPPED, 0, null);
        }
    }

    /**
     * Force-stops only the targeted VM when explicitly authorized by the user.
     */
    public void forceStopSingleVm(String vmId, boolean userAuthorized, String reason) {
        VmRuntimeController controller = getController(vmId);
        if (controller == null) {
            return;
        }
        controller.forceStopWithAuthorization(userAuthorized, reason);
        persistRuntimeStateQuietly(vmId, VmRuntime.State.STOPPED, -9, reason);
    }

    /**
     * Returns the vmId currently holding the single process-global QEMU engine slot, or null.
     */
    public String getRunningProcessGlobalOwner() {
        for (VmInstance instance : instances.values()) {
            if (instance.getRuntime().isActive()) {
                return instance.getVmId();
            }
        }
        return null;
    }

    /**
     * Mirrors vm-executor-jni.c g_active_qemu_handle_id: QEMU 9.x uses process-global state,
     * so two active system VMs cannot safely execute inside the same Android process.
     */
    public boolean canStartInCurrentProcess(String candidateVmId) {
        String safeCandidate = PathSecurity.sanitizeVmId(candidateVmId);
        String owner = getRunningProcessGlobalOwner();
        return owner == null || owner.equals(safeCandidate);
    }

    /**
     * Responds to Android low-memory trim callbacks by releasing inactive controller caches
     * without killing or corrupting an active VM session.
     */
    public int onTrimMemory(int trimLevel) {
        int removed = 0;
        if (trimLevel >= 10 /* TRIM_MEMORY_RUNNING_LOW */ || trimLevel >= 60 /* TRIM_MEMORY_MODERATE */) {
            List<String> toEvict = new ArrayList<>();
            for (VmInstance instance : instances.values()) {
                if (!instance.getRuntime().isActive()) {
                    toEvict.add(instance.getVmId());
                }
            }
            for (String id : toEvict) {
                VmRuntimeController ctrl = controllers.remove(id);
                if (ctrl != null) {
                    ctrl.close();
                }
                instances.remove(id);
                removed++;
            }
        }
        return removed;
    }

    /**
     * Reloads stored profiles after process recreation and resets any stale RUNNING/STARTING
     * records to STOPPED so the app never falsely claims a guest is still running.
     */
    public int recoverAfterProcessRestart() {
        List<VmProfile> stored = profileStore.loadAll();
        int recoveredCount = 0;
        for (VmProfile profile : stored) {
            VmInstance instance = registerOrGet(profile);
            VmRuntime.State lastPersisted = profileStore.loadRuntimeState(instance.getVmId());
            VmRuntime.State recovered = lifecycleManager.recoverPersistedState(instance, lastPersisted);
            if (lastPersisted != recovered) {
                recoveredCount++;
                persistRuntimeStateQuietly(instance.getVmId(), recovered, 0, instance.getRuntime().getLastError());
            }
        }
        return recoveredCount;
    }

    public void unregisterIfStopped(String vmId) {
        VmInstance instance = getInstanceById(vmId);
        if (instance != null && !instance.getRuntime().isActive()) {
            VmRuntimeController controller = controllers.remove(instance.getVmId());
            if (controller != null) {
                controller.close();
            }
            instances.remove(instance.getVmId());
        }
    }

    private void persistRuntimeStateQuietly(String vmId, VmRuntime.State state, int exitCode, String error) {
        try {
            profileStore.saveRuntimeState(vmId, state, exitCode, error);
        } catch (Exception ignored) {
        }
    }
}
