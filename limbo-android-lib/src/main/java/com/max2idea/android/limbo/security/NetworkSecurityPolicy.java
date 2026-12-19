/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.security;

/**
 * Enforces loopback-only defaults for serial, QMP, VNC, and SLIRP port forwarding.
 * LAN exposure is strictly opt-in.
 */
public final class NetworkSecurityPolicy {

    public static final String LOOPBACK_HOST = "127.0.0.1";
    public static final String ANY_HOST = "0.0.0.0";

    private NetworkSecurityPolicy() {
    }

    public static String resolveBindHost(boolean lanOptIn) {
        return lanOptIn ? ANY_HOST : LOOPBACK_HOST;
    }

    public static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.trim().toLowerCase();
        return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("::1");
    }

    public static boolean isValidPort(int port) {
        return port >= 1 && port <= 65535;
    }

    public static boolean isPrivilegedPort(int port) {
        return port >= 1 && port < 1024;
    }

    public static String buildQmpEndpoint(String unixSocketPath, int tcpPort, boolean lanOptIn, boolean useUnixSocket) {
        if (useUnixSocket && unixSocketPath != null && !unixSocketPath.trim().isEmpty()) {
            return "unix:" + unixSocketPath.trim() + ",server,nowait";
        }
        int safePort = isValidPort(tcpPort) ? tcpPort : 4444;
        String bindHost = resolveBindHost(lanOptIn);
        return "tcp:" + bindHost + ":" + safePort + ",server,nowait";
    }

    public static String buildSerialEndpoint(String unixSocketPath, int tcpPort, boolean lanOptIn, boolean useUnixSocket) {
        if (useUnixSocket && unixSocketPath != null && !unixSocketPath.trim().isEmpty()) {
            return "unix:" + unixSocketPath.trim() + ",server,nowait";
        }
        int safePort = isValidPort(tcpPort) ? tcpPort : 5555;
        String bindHost = resolveBindHost(lanOptIn);
        return "tcp:" + bindHost + ":" + safePort + ",server,nowait";
    }
}
