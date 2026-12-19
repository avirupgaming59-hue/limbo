/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.console;

import com.max2idea.android.limbo.security.NetworkSecurityPolicy;

import java.util.ArrayList;
import java.util.List;

/**
 * Parses and validates SLIRP host-forwarding rules.
 * Enforces loopback-only binding (127.0.0.1) by default unless LAN access is explicitly opted in.
 */
public final class SshForwardConfig {

    public static final class ForwardRule {
        public final String protocol; // tcp or udp
        public final String hostBind;
        public final int hostPort;
        public final int guestPort;

        public ForwardRule(String protocol, String hostBind, int hostPort, int guestPort) {
            this.protocol = protocol;
            this.hostBind = hostBind;
            this.hostPort = hostPort;
            this.guestPort = guestPort;
        }

        public String toQemuHostFwdArg() {
            return "hostfwd=" + protocol + ":" + hostBind + ":" + hostPort + "-:" + guestPort;
        }

        public boolean isSshRule() {
            return "tcp".equals(protocol) && guestPort == 22;
        }
    }

    private SshForwardConfig() {
    }

    /**
     * Parses legacy Limbo hostFwd format: {@code tcp:2222:22,udp:5353:53}
     * Rejects malformed entries, privileged ports (<1024) on host, and LAN exposure without opt-in.
     */
    public static List<ForwardRule> parseAndValidate(String hostFwdSpec, boolean lanOptIn) {
        List<ForwardRule> rules = new ArrayList<>();
        if (hostFwdSpec == null || hostFwdSpec.trim().isEmpty()) {
            return rules;
        }
        String trimmed = hostFwdSpec.trim();
        if (trimmed.startsWith("hostfwd")) {
            throw new IllegalArgumentException(
                    "Invalid format for Host Forward, expected: tcp:hostport:guestport,udp:hostport:guestport");
        }
        String hostBind = NetworkSecurityPolicy.resolveBindHost(lanOptIn);
        String[] entries = trimmed.split(",");
        for (String rawEntry : entries) {
            String entry = rawEntry.trim();
            if (entry.isEmpty()) {
                continue;
            }
            String[] parts = entry.split(":");
            if (parts.length != 3) {
                throw new IllegalArgumentException("Malformed host forward rule: " + entry);
            }
            String proto = parts[0].trim().toLowerCase();
            if (!"tcp".equals(proto) && !"udp".equals(proto)) {
                throw new IllegalArgumentException("Unsupported protocol in host forward: " + proto);
            }
            int hostPort;
            int guestPort;
            try {
                hostPort = Integer.parseInt(parts[1].trim());
                guestPort = Integer.parseInt(parts[2].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Non-numeric port in host forward: " + entry);
            }
            if (!NetworkSecurityPolicy.isValidPort(hostPort) || !NetworkSecurityPolicy.isValidPort(guestPort)) {
                throw new IllegalArgumentException("Port out of valid range (1-65535): " + entry);
            }
            if (NetworkSecurityPolicy.isPrivilegedPort(hostPort)) {
                throw new IllegalArgumentException("Host forward port must be >= 1024 on unrooted Android: " + hostPort);
            }
            for (ForwardRule existing : rules) {
                if (existing.protocol.equals(proto) && existing.hostPort == hostPort) {
                    throw new IllegalArgumentException(
                            "Duplicate host forward port binding: " + proto + ":" + hostPort);
                }
            }
            rules.add(new ForwardRule(proto, hostBind, hostPort, guestPort));
        }
        return rules;
    }

    /**
     * Checks whether candidate forwarding rules conflict with already active VMs' port bindings.
     */
    public static List<String> findPortConflicts(List<ForwardRule> candidates, List<ForwardRule> activeRules) {
        List<String> conflicts = new ArrayList<>();
        if (candidates == null || activeRules == null) {
            return conflicts;
        }
        for (ForwardRule candidate : candidates) {
            for (ForwardRule active : activeRules) {
                if (candidate.protocol.equals(active.protocol) && candidate.hostPort == active.hostPort) {
                    conflicts.add("Host port conflict: " + candidate.protocol + ":" + candidate.hostPort
                            + " is already forwarded by another active VM.");
                }
            }
        }
        return conflicts;
    }

    public static String buildLoopbackSshCommand(String username, int hostPort) {
        String safeUser = (username != null && !username.trim().isEmpty()) ? username.trim() : "root";
        return "ssh -p " + hostPort + " " + safeUser + "@" + NetworkSecurityPolicy.LOOPBACK_HOST;
    }
}
