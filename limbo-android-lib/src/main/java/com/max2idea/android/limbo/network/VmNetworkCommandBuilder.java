/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.network;

import com.max2idea.android.limbo.console.SshForwardConfig;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Generates genuine QEMU 9.1.2 {@code -netdev} / {@code -device} argv arrays for unrooted
 * Android user-mode (SLIRP) networking. Never constructs shell command strings.
 */
public final class VmNetworkCommandBuilder {

    private VmNetworkCommandBuilder() {
    }

    public static List<String> buildArgv(VmNetworkConfig config) {
        if (config == null) {
            throw new IllegalArgumentException("VmNetworkConfig is required");
        }
        if (config.mode == VmNetworkConfig.NetworkMode.OFFLINE || !config.hasEnabledNic()) {
            List<String> offline = new ArrayList<>();
            offline.add("-net");
            offline.add("none");
            return Collections.unmodifiableList(offline);
        }

        List<String> argv = new ArrayList<>();
        for (VmNetworkConfig.NetworkInterfaceSpec nic : config.interfaces) {
            if (!nic.enabled) {
                continue;
            }
            if (!nic.adapter.isCompatibleWithArch(config.guestArch)) {
                throw new IllegalArgumentException("Adapter '" + nic.adapter.qemuDeviceName
                        + "' is incompatible with guest architecture '" + config.guestArch + "'");
            }
            String netId = "net_" + nic.slotId;
            StringBuilder netdev = new StringBuilder();
            netdev.append("user,id=").append(netId)
                    .append(",net=").append(nic.subnetCidr)
                    .append(",dhcpstart=").append(nic.dhcpStart);

            if (nic.dnsServer != null && !nic.dnsServer.isEmpty()) {
                netdev.append(",dns=").append(nic.dnsServer);
            }

            if (config.mode == VmNetworkConfig.NetworkMode.ISOLATED) {
                netdev.append(",restrict=on");
            } else {
                for (SshForwardConfig.ForwardRule rule : nic.portForwards) {
                    netdev.append(",").append(rule.toQemuHostFwdArg());
                }
            }

            argv.add("-netdev");
            argv.add(netdev.toString());

            String deviceArg = nic.adapter.qemuDeviceName
                    + ",netdev=" + netId
                    + ",mac=" + nic.macAddress;
            argv.add("-device");
            argv.add(deviceArg);
        }
        return Collections.unmodifiableList(argv);
    }

    /**
     * Explicit guard for callers attempting to request TAP/bridged modes on unrooted Android.
     */
    public static void rejectIfUnsupportedMode(String requestedMode) {
        if (VmNetworkConfig.isUnsupportedRootOnlyMode(requestedMode)) {
            throw new UnsupportedOperationException(
                    "Mode '" + requestedMode + "' requires root privileges and is intentionally disabled on unrooted Android. Use USER_NAT, ISOLATED, PORT_FORWARDED, or OFFLINE.");
        }
    }
}
