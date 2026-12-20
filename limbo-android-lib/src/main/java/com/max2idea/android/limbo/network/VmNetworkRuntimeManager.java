/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.network;

import com.max2idea.android.limbo.security.PathSecurity;
import com.max2idea.android.limbo.vm.VmLifecycleManager;
import com.max2idea.android.limbo.vm.VmRuntime;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Coordinates per-VM networking runtime state, port-forward lifecycle cleanup, host Android
 * connectivity transitions, and honest connectivity/DNS/DHCP diagnostics.
 *
 * <p>Never claims guest internet access works merely because QEMU SLIRP initialized.
 * Always keeps {@code guestInternetVerified == false} until a real guest-side probe reports success.
 */
public final class VmNetworkRuntimeManager implements VmLifecycleManager.LifecycleListener {

    public enum RuntimeState {
        STOPPED,
        INITIALIZING,
        ACTIVE_NAT,
        ACTIVE_ISOLATED,
        ACTIVE_OFFLINE,
        HOST_DISCONNECTED,
        ERROR
    }

    public static final class NetworkDiagnostics {
        public final String vmId;
        public final RuntimeState state;
        public final VmNetworkConfig.NetworkMode mode;
        public final boolean qemuNetdevConfigured;
        public final boolean slirpActive;
        public final boolean hostNetworkAvailable;
        public final boolean hostWifi;
        public final boolean hostMetered;
        public final String dhcpStartConfigured;
        public final String dnsServerConfigured;
        public final boolean guestInternetVerified;
        public final int activeForwardCount;
        public final String statusSummary;

        public NetworkDiagnostics(String vmId,
                                  RuntimeState state,
                                  VmNetworkConfig.NetworkMode mode,
                                  boolean qemuNetdevConfigured,
                                  boolean slirpActive,
                                  boolean hostNetworkAvailable,
                                  boolean hostWifi,
                                  boolean hostMetered,
                                  String dhcpStartConfigured,
                                  String dnsServerConfigured,
                                  boolean guestInternetVerified,
                                  int activeForwardCount,
                                  String statusSummary) {
            this.vmId = vmId;
            this.state = state;
            this.mode = mode;
            this.qemuNetdevConfigured = qemuNetdevConfigured;
            this.slirpActive = slirpActive;
            this.hostNetworkAvailable = hostNetworkAvailable;
            this.hostWifi = hostWifi;
            this.hostMetered = hostMetered;
            this.dhcpStartConfigured = dhcpStartConfigured == null ? "" : dhcpStartConfigured;
            this.dnsServerConfigured = dnsServerConfigured == null ? "" : dnsServerConfigured;
            this.guestInternetVerified = guestInternetVerified;
            this.activeForwardCount = activeForwardCount;
            this.statusSummary = statusSummary == null ? "" : statusSummary;
        }
    }

    private static final class ActiveSession {
        final VmNetworkConfig config;
        final List<String> qemuArgv;
        volatile RuntimeState state;
        volatile String lastError = "";

        ActiveSession(VmNetworkConfig config, List<String> qemuArgv, RuntimeState state) {
            this.config = config;
            this.qemuArgv = qemuArgv;
            this.state = state;
        }
    }

    private final PortForwardRegistry portRegistry;
    private final Map<String, ActiveSession> sessions = new ConcurrentHashMap<>();
    private volatile boolean hostNetworkAvailable = false;
    private volatile boolean hostWifi = false;
    private volatile boolean hostMetered = false;

    public VmNetworkRuntimeManager(PortForwardRegistry portRegistry) {
        if (portRegistry == null) {
            throw new IllegalArgumentException("PortForwardRegistry is required");
        }
        this.portRegistry = portRegistry;
    }

    /**
     * Validates config, builds QEMU argv, reserves host forwarding ports, and marks network ready
     * for VM launch. Automatically rolls back port reservations on any error.
     */
    public synchronized List<String> prepareAndStart(VmNetworkConfig config, boolean probeHostPorts) {
        if (config == null) {
            throw new IllegalArgumentException("VmNetworkConfig is required");
        }
        String vmId = PathSecurity.sanitizeVmId(config.vmId);
        List<String> argv = VmNetworkCommandBuilder.buildArgv(config);

        try {
            if (config.mode == VmNetworkConfig.NetworkMode.OFFLINE || !config.hasEnabledNic()) {
                portRegistry.releaseAllForVm(vmId);
                sessions.put(vmId, new ActiveSession(config, argv, RuntimeState.ACTIVE_OFFLINE));
                return argv;
            }

            if (config.mode == VmNetworkConfig.NetworkMode.ISOLATED) {
                portRegistry.releaseAllForVm(vmId);
                sessions.put(vmId, new ActiveSession(config, argv, RuntimeState.ACTIVE_ISOLATED));
                return argv;
            }

            portRegistry.reserveForVm(vmId, config.getAllEnabledForwardRules(), probeHostPorts);
            RuntimeState initialState = hostNetworkAvailable
                    ? RuntimeState.ACTIVE_NAT : RuntimeState.HOST_DISCONNECTED;
            sessions.put(vmId, new ActiveSession(config, argv, initialState));
            return argv;
        } catch (RuntimeException ex) {
            portRegistry.releaseAllForVm(vmId);
            ActiveSession err = new ActiveSession(config, Collections.<String>emptyList(), RuntimeState.ERROR);
            err.lastError = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            sessions.put(vmId, err);
            throw ex;
        }
    }

    public synchronized void stop(String vmId) {
        if (vmId == null) {
            return;
        }
        String safeVm = PathSecurity.sanitizeVmId(vmId);
        portRegistry.releaseAllForVm(safeVm);
        ActiveSession s = sessions.get(safeVm);
        if (s != null) {
            s.state = RuntimeState.STOPPED;
        }
    }

    public synchronized void onVmCrashed(String vmId, String reason) {
        if (vmId == null) {
            return;
        }
        String safeVm = PathSecurity.sanitizeVmId(vmId);
        portRegistry.releaseAllForVm(safeVm);
        ActiveSession s = sessions.get(safeVm);
        if (s != null) {
            s.state = RuntimeState.ERROR;
            s.lastError = reason == null ? "VM process crashed; port forwards released." : reason;
        }
    }

    /**
     * Updates host connectivity status (e.g., from Android ConnectivityManager callback).
     * Never spawns background polling threads or requires extra permissions.
     */
    public synchronized void onHostConnectivityChanged(boolean hasNetwork, boolean isWifi, boolean isMetered) {
        this.hostNetworkAvailable = hasNetwork;
        this.hostWifi = hasNetwork && isWifi;
        this.hostMetered = hasNetwork && isMetered;

        for (ActiveSession s : sessions.values()) {
            if (s.state == RuntimeState.ACTIVE_NAT || s.state == RuntimeState.HOST_DISCONNECTED) {
                if (s.config.mode == VmNetworkConfig.NetworkMode.USER_NAT
                        || s.config.mode == VmNetworkConfig.NetworkMode.PORT_FORWARDED) {
                    s.state = hasNetwork ? RuntimeState.ACTIVE_NAT : RuntimeState.HOST_DISCONNECTED;
                }
            }
        }
    }

    @Override
    public void onStateChanged(String vmId, VmRuntime.State previous, VmRuntime.State current, String reason) {
        if (current == VmRuntime.State.STOPPED) {
            stop(vmId);
        } else if (current == VmRuntime.State.ERROR) {
            onVmCrashed(vmId, reason);
        }
    }

    public synchronized RuntimeState getState(String vmId) {
        if (vmId == null) {
            return RuntimeState.STOPPED;
        }
        ActiveSession s = sessions.get(PathSecurity.sanitizeVmId(vmId));
        return s == null ? RuntimeState.STOPPED : s.state;
    }

    public synchronized NetworkDiagnostics getDiagnostics(String vmId) {
        String safeVm = PathSecurity.sanitizeVmId(vmId);
        ActiveSession s = sessions.get(safeVm);
        int fwdCount = portRegistry.getActiveForVm(safeVm).size();
        if (s == null) {
            return new NetworkDiagnostics(safeVm, RuntimeState.STOPPED,
                    VmNetworkConfig.NetworkMode.OFFLINE, false, false,
                    hostNetworkAvailable, hostWifi, hostMetered,
                    "", "", false, 0, "VM network is stopped.");
        }

        String dhcp = "";
        String dns = "";
        for (VmNetworkConfig.NetworkInterfaceSpec nic : s.config.interfaces) {
            if (nic.enabled) {
                dhcp = nic.dhcpStart;
                dns = nic.dnsServer.isEmpty() ? VmNetworkConfig.DEFAULT_GUEST_DNS : nic.dnsServer;
                break;
            }
        }

        boolean qemuConfigured = !s.qemuArgv.isEmpty();
        boolean slirp = qemuConfigured && s.state != RuntimeState.STOPPED
                && s.state != RuntimeState.ERROR && s.state != RuntimeState.ACTIVE_OFFLINE;

        String summary;
        switch (s.state) {
            case ACTIVE_NAT:
                summary = "SLIRP NAT configured (host network available"
                        + (hostMetered ? ", metered" : "")
                        + "); guest internet connectivity is NOT verified until tested inside the guest.";
                break;
            case HOST_DISCONNECTED:
                summary = "SLIRP NAT configured, but Android host has no active network; outbound guest internet unavailable.";
                break;
            case ACTIVE_ISOLATED:
                summary = "SLIRP isolated mode (restrict=on); outbound host/internet traffic is blocked.";
                break;
            case ACTIVE_OFFLINE:
                summary = "VM network disabled (-net none).";
                break;
            case ERROR:
                summary = "Network error: " + s.lastError;
                break;
            default:
                summary = "VM network is stopped.";
                break;
        }

        return new NetworkDiagnostics(
                safeVm,
                s.state,
                s.config.mode,
                qemuConfigured,
                slirp,
                hostNetworkAvailable,
                hostWifi,
                hostMetered,
                dhcp,
                dns,
                false, // NEVER claim guest internet is verified without a real guest-side probe
                fwdCount,
                summary);
    }
}
