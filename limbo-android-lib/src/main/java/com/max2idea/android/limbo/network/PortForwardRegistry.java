/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.network;

import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.security.NetworkSecurityPolicy;
import com.max2idea.android.limbo.security.PathSecurity;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Thread-safe cross-VM host port forwarding reservation registry.
 *
 * <p>Reuses {@link SshForwardConfig} and {@link NetworkSecurityPolicy} to enforce non-privileged
 * host ports (&gt;= 1024), loopback-only defaults, duplicate/cross-VM conflict detection, optional
 * live host socket bind probes, and automatic cleanup on VM stop or crash.
 */
public final class PortForwardRegistry {

    private final Map<String, List<SshForwardConfig.ForwardRule>> reservationsByVm = new HashMap<>();

    public synchronized void reserveForVm(String vmId,
                                          List<SshForwardConfig.ForwardRule> rules,
                                          boolean probeHostSocket) {
        String safeVm = PathSecurity.sanitizeVmId(vmId);
        if (rules == null || rules.isEmpty()) {
            reservationsByVm.remove(safeVm);
            return;
        }

        // Validate rules individually and check intra-VM duplicates
        List<SshForwardConfig.ForwardRule> validated = new ArrayList<>();
        for (SshForwardConfig.ForwardRule rule : rules) {
            if (rule == null) continue;
            String proto = rule.protocol == null ? "" : rule.protocol.trim().toLowerCase(Locale.US);
            if (!"tcp".equals(proto) && !"udp".equals(proto)) {
                throw new IllegalArgumentException("Unsupported forwarding protocol: " + rule.protocol);
            }
            if (!NetworkSecurityPolicy.isValidPort(rule.hostPort)
                    || !NetworkSecurityPolicy.isValidPort(rule.guestPort)) {
                throw new IllegalArgumentException("Port out of valid range (1-65535): "
                        + rule.hostPort + " -> " + rule.guestPort);
            }
            if (NetworkSecurityPolicy.isPrivilegedPort(rule.hostPort)) {
                throw new IllegalArgumentException(
                        "Host port must be >= 1024 on unrooted Android: " + rule.hostPort);
            }
            for (SshForwardConfig.ForwardRule dup : validated) {
                if (dup.protocol.equals(proto) && dup.hostPort == rule.hostPort) {
                    throw new IllegalArgumentException(
                            "Duplicate host forward port binding within VM '" + safeVm + "': "
                                    + proto + ":" + rule.hostPort);
                }
            }
            String bind = (rule.hostBind == null || rule.hostBind.trim().isEmpty())
                    ? NetworkSecurityPolicy.LOOPBACK_HOST : rule.hostBind.trim();
            validated.add(new SshForwardConfig.ForwardRule(proto, bind, rule.hostPort, rule.guestPort));
        }

        // Check cross-VM conflicts against all other VMs
        List<SshForwardConfig.ForwardRule> otherActive = new ArrayList<>();
        for (Map.Entry<String, List<SshForwardConfig.ForwardRule>> entry : reservationsByVm.entrySet()) {
            if (!entry.getKey().equals(safeVm)) {
                otherActive.addAll(entry.getValue());
            }
        }
        List<String> conflicts = SshForwardConfig.findPortConflicts(validated, otherActive);
        if (!conflicts.isEmpty()) {
            throw new IllegalStateException(conflicts.get(0));
        }

        // Optional real socket bind probe (never leaks descriptors)
        if (probeHostSocket) {
            for (SshForwardConfig.ForwardRule r : validated) {
                if (!isHostPortAvailable(r.protocol, r.hostBind, r.hostPort)) {
                    throw new IllegalStateException("Host port is already in use on Android host: "
                            + r.protocol + ":" + r.hostBind + ":" + r.hostPort);
                }
            }
        }

        reservationsByVm.put(safeVm, Collections.unmodifiableList(validated));
    }

    public synchronized void releaseAllForVm(String vmId) {
        if (vmId == null || vmId.trim().isEmpty()) {
            return;
        }
        try {
            reservationsByVm.remove(PathSecurity.sanitizeVmId(vmId));
        } catch (IllegalArgumentException ignore) {
            reservationsByVm.remove(vmId.trim());
        }
    }

    public synchronized List<SshForwardConfig.ForwardRule> getActiveForVm(String vmId) {
        if (vmId == null) {
            return Collections.emptyList();
        }
        String safeVm = PathSecurity.sanitizeVmId(vmId);
        List<SshForwardConfig.ForwardRule> list = reservationsByVm.get(safeVm);
        return list == null ? Collections.<SshForwardConfig.ForwardRule>emptyList() : list;
    }

    public synchronized List<SshForwardConfig.ForwardRule> getAllActive() {
        List<SshForwardConfig.ForwardRule> all = new ArrayList<>();
        for (List<SshForwardConfig.ForwardRule> l : reservationsByVm.values()) {
            all.addAll(l);
        }
        return Collections.unmodifiableList(all);
    }

    public synchronized int getTotalActiveBindings() {
        int count = 0;
        for (List<SshForwardConfig.ForwardRule> l : reservationsByVm.values()) {
            count += l.size();
        }
        return count;
    }

    /**
     * Performs a short-lived bind probe to verify whether a host TCP/UDP port is free.
     * Immediately closes the probe socket in try-with-resources.
     */
    public static boolean isHostPortAvailable(String protocol, String hostBind, int hostPort) {
        if (!NetworkSecurityPolicy.isValidPort(hostPort)) {
            return false;
        }
        String proto = protocol == null ? "" : protocol.trim().toLowerCase(Locale.US);
        try {
            InetAddress addr = InetAddress.getByName(
                    (hostBind == null || hostBind.trim().isEmpty())
                            ? NetworkSecurityPolicy.LOOPBACK_HOST : hostBind.trim());
            if ("tcp".equals(proto)) {
                try (ServerSocket ss = new ServerSocket(hostPort, 1, addr)) {
                    ss.setReuseAddress(true);
                    return true;
                }
            } else if ("udp".equals(proto)) {
                try (DatagramSocket ds = new DatagramSocket(hostPort, addr)) {
                    ds.setReuseAddress(true);
                    return true;
                }
            }
            return false;
        } catch (IOException ex) {
            return false;
        }
    }
}
