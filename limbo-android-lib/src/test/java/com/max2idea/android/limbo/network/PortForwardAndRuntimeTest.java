/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.network;

import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.security.NetworkSecurityPolicy;
import com.max2idea.android.limbo.vm.VmInstance;
import com.max2idea.android.limbo.vm.VmLifecycleManager;
import com.max2idea.android.limbo.vm.VmProfile;
import com.max2idea.android.limbo.vm.VmRuntime;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Phase 6 unit tests for PortForwardRegistry and VmNetworkRuntimeManager.
 */
public class PortForwardAndRuntimeTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testCrossVmPortConflictDetectionAndRelease() {
        PortForwardRegistry registry = new PortForwardRegistry();
        List<SshForwardConfig.ForwardRule> vm1Rules = SshForwardConfig.parseAndValidate("tcp:22220:22,udp:53530:53", false);
        registry.reserveForVm("vm-one", vm1Rules, false);
        assertEquals(2, registry.getTotalActiveBindings());

        // Cross-VM conflict must fail
        try {
            registry.reserveForVm("vm-two", SshForwardConfig.parseAndValidate("tcp:22220:2222", false), false);
            fail("Expected cross-VM host port conflict");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("conflict"));
        }

        // Same port on different protocol (UDP vs TCP) is permitted
        registry.reserveForVm("vm-two", SshForwardConfig.parseAndValidate("udp:22220:2222", false), false);
        assertEquals(3, registry.getTotalActiveBindings());

        // Release frees ports for reuse
        registry.releaseAllForVm("vm-one");
        assertEquals(1, registry.getTotalActiveBindings());
        registry.reserveForVm("vm-three", SshForwardConfig.parseAndValidate("tcp:22220:22", false), false);
        assertEquals(2, registry.getTotalActiveBindings());
    }

    @Test
    public void testRealLoopbackSocketBusyPortProbe() throws Exception {
        PortForwardRegistry registry = new PortForwardRegistry();
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName(NetworkSecurityPolicy.LOOPBACK_HOST))) {
            int busyPort = occupied.getLocalPort();
            assertFalse(PortForwardRegistry.isHostPortAvailable("tcp", NetworkSecurityPolicy.LOOPBACK_HOST, busyPort));
            try {
                registry.reserveForVm("vm-busy",
                        Collections.singletonList(new SshForwardConfig.ForwardRule(
                                "tcp", NetworkSecurityPolicy.LOOPBACK_HOST, busyPort, 22)),
                        true);
                fail("Expected IllegalStateException when loopback socket is already bound");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("already in use"));
            }
            assertEquals(0, registry.getTotalActiveBindings());
        }
    }

    @Test
    public void testLifecycleCleanupConnectivityChangesAndHonestDiagnostics() {
        PortForwardRegistry registry = new PortForwardRegistry();
        VmNetworkRuntimeManager manager = new VmNetworkRuntimeManager(registry);
        VmLifecycleManager lifecycle = new VmLifecycleManager();
        lifecycle.addListener(manager);

        manager.onHostConnectivityChanged(true, true, false);

        List<SshForwardConfig.ForwardRule> rules = SshForwardConfig.parseAndValidate("tcp:22444:22", false);
        VmNetworkConfig natConfig = new VmNetworkConfig("linux-net", "aarch64",
                VmNetworkConfig.NetworkMode.PORT_FORWARDED,
                Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                        "nic0", true, VmNetworkConfig.AdapterModel.VIRTIO_NET_DEVICE,
                        "52:54:00:55:66:77", "10.0.2.0/24", "10.0.2.15", "", false, rules)));

        List<String> argv = manager.prepareAndStart(natConfig, false);
        assertFalse(argv.isEmpty());
        assertEquals(VmNetworkRuntimeManager.RuntimeState.ACTIVE_NAT, manager.getState("linux-net"));
        assertEquals(1, registry.getTotalActiveBindings());

        // CRITICAL HONESTY CHECK: guestInternetVerified MUST stay false even with host Wi-Fi + SLIRP active
        VmNetworkRuntimeManager.NetworkDiagnostics diag = manager.getDiagnostics("linux-net");
        assertTrue(diag.qemuNetdevConfigured);
        assertTrue(diag.slirpActive);
        assertTrue(diag.hostNetworkAvailable);
        assertTrue(diag.hostWifi);
        assertFalse(diag.guestInternetVerified);
        assertTrue(diag.statusSummary.contains("NOT verified"));
        assertEquals("10.0.2.3", diag.dnsServerConfigured);
        assertEquals("10.0.2.15", diag.dhcpStartConfigured);

        // Host Wi-Fi drops -> HOST_DISCONNECTED
        manager.onHostConnectivityChanged(false, false, false);
        assertEquals(VmNetworkRuntimeManager.RuntimeState.HOST_DISCONNECTED, manager.getState("linux-net"));
        assertFalse(manager.getDiagnostics("linux-net").guestInternetVerified);

        // Host reconnects on metered mobile data -> ACTIVE_NAT + metered reported
        manager.onHostConnectivityChanged(true, false, true);
        assertEquals(VmNetworkRuntimeManager.RuntimeState.ACTIVE_NAT, manager.getState("linux-net"));
        assertTrue(manager.getDiagnostics("linux-net").hostMetered);
        assertFalse(manager.getDiagnostics("linux-net").guestInternetVerified);

        // Isolated & Offline VMs unaffected by host network drop
        VmNetworkConfig isoCfg = new VmNetworkConfig("iso-vm", "x86_64",
                VmNetworkConfig.NetworkMode.ISOLATED,
                Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                        "nic0", true, VmNetworkConfig.AdapterModel.VIRTIO_NET_PCI,
                        "52:54:00:55:66:78", "10.0.2.0/24", "10.0.2.15", "", false,
                        Collections.<SshForwardConfig.ForwardRule>emptyList())));
        manager.prepareAndStart(isoCfg, false);
        manager.onHostConnectivityChanged(false, false, false);
        assertEquals(VmNetworkRuntimeManager.RuntimeState.ACTIVE_ISOLATED, manager.getState("iso-vm"));

        // Lifecycle ERROR transition triggers automatic port release
        VmProfile profile = new VmProfile("linux-net", "Linux Net");
        VmInstance vm = new VmInstance(profile, tmp.getRoot());
        lifecycle.transition(vm, VmRuntime.State.STARTING, "boot");
        lifecycle.transition(vm, VmRuntime.State.ERROR, "native crash");
        assertEquals(VmNetworkRuntimeManager.RuntimeState.ERROR, manager.getState("linux-net"));
        assertEquals(0, registry.getTotalActiveBindings());
    }

    @Test
    public void testPrepareFailureRollsBackWithoutLeakingPorts() {
        PortForwardRegistry registry = new PortForwardRegistry();
        VmNetworkRuntimeManager manager = new VmNetworkRuntimeManager(registry);

        VmNetworkConfig first = new VmNetworkConfig("vm-a", "x86_64",
                VmNetworkConfig.NetworkMode.PORT_FORWARDED,
                Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                        "nic0", true, VmNetworkConfig.AdapterModel.E1000,
                        "52:54:00:99:00:01", "10.0.2.0/24", "10.0.2.15", "", false,
                        SshForwardConfig.parseAndValidate("tcp:22999:22", false))));
        manager.prepareAndStart(first, false);

        VmNetworkConfig conflicting = new VmNetworkConfig("vm-b", "x86_64",
                VmNetworkConfig.NetworkMode.PORT_FORWARDED,
                Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                        "nic0", true, VmNetworkConfig.AdapterModel.E1000,
                        "52:54:00:99:00:02", "10.0.2.0/24", "10.0.2.15", "", false,
                        SshForwardConfig.parseAndValidate("tcp:22999:22", false))));
        try {
            manager.prepareAndStart(conflicting, false);
            fail("Expected conflict exception");
        } catch (IllegalStateException expected) {
            assertEquals(VmNetworkRuntimeManager.RuntimeState.ERROR, manager.getState("vm-b"));
            assertEquals(1, registry.getTotalActiveBindings());
            assertEquals(0, registry.getActiveForVm("vm-b").size());
        }
    }
}
