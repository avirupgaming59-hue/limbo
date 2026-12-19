/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Enforces valid per-VM finite-state transitions, duplicate-start prevention,
 * crash accounting, and honest post-process-death recovery (never falsely claiming
 * a VM is still running after Android recreates the process).
 */
public class VmLifecycleManager {

    public interface LifecycleListener {
        void onStateChanged(String vmId, VmRuntime.State previous, VmRuntime.State current, String reason);
    }

    private static final Map<VmRuntime.State, Set<VmRuntime.State>> ALLOWED_TRANSITIONS;

    static {
        Map<VmRuntime.State, Set<VmRuntime.State>> map = new EnumMap<>(VmRuntime.State.class);
        map.put(VmRuntime.State.STOPPED, EnumSet.of(VmRuntime.State.STARTING, VmRuntime.State.ERROR));
        map.put(VmRuntime.State.STARTING, EnumSet.of(VmRuntime.State.RUNNING, VmRuntime.State.STOPPING, VmRuntime.State.STOPPED, VmRuntime.State.ERROR));
        map.put(VmRuntime.State.RUNNING, EnumSet.of(VmRuntime.State.PAUSED, VmRuntime.State.STOPPING, VmRuntime.State.STOPPED, VmRuntime.State.ERROR));
        map.put(VmRuntime.State.PAUSED, EnumSet.of(VmRuntime.State.RUNNING, VmRuntime.State.STOPPING, VmRuntime.State.STOPPED, VmRuntime.State.ERROR));
        map.put(VmRuntime.State.STOPPING, EnumSet.of(VmRuntime.State.STOPPED, VmRuntime.State.ERROR));
        map.put(VmRuntime.State.ERROR, EnumSet.of(VmRuntime.State.STOPPED, VmRuntime.State.STARTING));
        ALLOWED_TRANSITIONS = Collections.unmodifiableMap(map);
    }

    private final ConcurrentHashMap<String, VmRuntime.State> states = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<LifecycleListener> listeners = new CopyOnWriteArrayList<>();

    public void addListener(LifecycleListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(LifecycleListener listener) {
        listeners.remove(listener);
    }

    public VmRuntime.State getState(String vmId) {
        if (vmId == null) {
            return VmRuntime.State.STOPPED;
        }
        return states.getOrDefault(vmId, VmRuntime.State.STOPPED);
    }

    public boolean isTransitionAllowed(VmRuntime.State from, VmRuntime.State to) {
        if (from == null || to == null) {
            return false;
        }
        Set<VmRuntime.State> allowed = ALLOWED_TRANSITIONS.get(from);
        return allowed != null && allowed.contains(to);
    }

    /**
     * Atomically transitions {@code vmId} into {@code targetState}.
     * Throws {@link IllegalStateException} on invalid transition (e.g., duplicate start).
     */
    public synchronized VmRuntime.State transition(VmInstance instance, VmRuntime.State targetState, String reason) {
        if (instance == null || targetState == null) {
            throw new IllegalArgumentException("instance and targetState are required");
        }
        String vmId = instance.getVmId();
        VmRuntime.State current = states.getOrDefault(vmId, instance.getRuntime().getState());
        if (current == targetState && targetState == VmRuntime.State.STOPPED) {
            return current;
        }
        if (!isTransitionAllowed(current, targetState)) {
            throw new IllegalStateException(
                    "Invalid VM transition for '" + vmId + "': " + current + " -> " + targetState
                            + (reason != null ? " (" + reason + ")" : ""));
        }
        states.put(vmId, targetState);
        instance.getRuntime().setState(targetState);
        if (targetState == VmRuntime.State.STOPPED) {
            instance.getRuntime().setAllocatedRamMB(0);
            instance.getRuntime().setNativeHandleId(-1L);
        } else if (targetState == VmRuntime.State.ERROR) {
            instance.getRuntime().setAllocatedRamMB(0);
            instance.getRuntime().setNativeHandleId(-1L);
            instance.getRuntime().setLastError(reason);
        }
        notifyListeners(vmId, current, targetState, reason);
        return targetState;
    }

    /**
     * Atomically reserves STARTING state if and only if the VM is currently STOPPED or ERROR.
     * Prevents duplicate concurrent starts of the same VM instance.
     */
    public synchronized boolean tryAcquireStart(VmInstance instance, String reason) {
        VmRuntime.State current = getState(instance.getVmId());
        if (current == VmRuntime.State.STARTING
                || current == VmRuntime.State.RUNNING
                || current == VmRuntime.State.PAUSED
                || current == VmRuntime.State.STOPPING) {
            return false;
        }
        transition(instance, VmRuntime.State.STARTING, reason);
        return true;
    }

    /**
     * Recovers last-known persisted state after Android process death.
     * Never falsely reports a VM as RUNNING when no live runtime process exists.
     */
    public synchronized VmRuntime.State recoverPersistedState(VmInstance instance, VmRuntime.State lastKnownPersisted) {
        VmRuntime.State recovered;
        String reason;
        if (lastKnownPersisted == VmRuntime.State.RUNNING
                || lastKnownPersisted == VmRuntime.State.STARTING
                || lastKnownPersisted == VmRuntime.State.PAUSED
                || lastKnownPersisted == VmRuntime.State.STOPPING) {
            recovered = VmRuntime.State.STOPPED;
            reason = "Recovered from previous " + lastKnownPersisted + " state after process restart; guest is not running.";
            instance.getRuntime().setLastError(reason);
        } else if (lastKnownPersisted == VmRuntime.State.ERROR) {
            recovered = VmRuntime.State.ERROR;
            reason = "Previous session ended in ERROR state.";
        } else {
            recovered = VmRuntime.State.STOPPED;
            reason = "Clean STOPPED state.";
        }
        VmRuntime.State prev = states.getOrDefault(instance.getVmId(), VmRuntime.State.STOPPED);
        states.put(instance.getVmId(), recovered);
        instance.getRuntime().setState(recovered);
        instance.getRuntime().setAllocatedRamMB(0);
        instance.getRuntime().setNativeHandleId(-1L);
        notifyListeners(instance.getVmId(), prev, recovered, reason);
        return recovered;
    }

    private void notifyListeners(String vmId, VmRuntime.State prev, VmRuntime.State curr, String reason) {
        for (LifecycleListener listener : listeners) {
            listener.onStateChanged(vmId, prev, curr, reason);
        }
    }
}
