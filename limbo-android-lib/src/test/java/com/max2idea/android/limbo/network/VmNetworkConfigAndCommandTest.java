/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.network;

import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.security.NetworkSecurityPolicy;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Phase 6 unit tests for VmNetworkConfig and VmNetworkCommandBuilder.
 */
public class VmNetworkConfigAndCommandTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testDefaultsAndArchitectureAdapterSelection() {
        VmNetworkConfig arm = VmNetworkConfig.createDefault("ubuntu-arm64", "aarch64");
        assertEquals(VmNetworkConfig.NetworkMode.USER_NAT, arm.mode);
        assertEquals(1, arm.interfaces.size());
        assertEquals(VmNetworkConfig.AdapterModel.VIRTIO_NET_DEVICE, arm.interfaces.get(0).adapter);
        assertFalse(arm.interfaces.get(0).lanExposureOptIn);

        String mac0 = VmNetworkConfig.generateDeterministicMac("ubuntu-arm64", 0);
        String mac1 = VmNetworkConfig.generateDeterministicMac("ubuntu-arm64", 1);
        assertEquals(mac0, arm.interfaces.get(0).macAddress);
        assertNotEquals(mac0, mac1);
        assertTrue(mac0.startsWith("52:54:00:"));

        VmNetworkConfig x86 = VmNetworkConfig.createDefault("debian-x64", "x86_64");
        assertEquals(VmNetworkConfig.AdapterModel.VIRTIO_NET_PCI, x86.interfaces.get(0).adapter);

        // virtio-net-device (MMIO) must be rejected on x86_64
        try {
            new VmNetworkConfig("bad-x86", "x86_64", VmNetworkConfig.NetworkMode.USER_NAT,
                    Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                            "nic0", true, VmNetworkConfig.AdapterModel.VIRTIO_NET_DEVICE,
                            "52:54:00:aa:bb:cc", "10.0.2.0/24", "10.0.2.15", "", false,
                            Collections.<SshForwardConfig.ForwardRule>emptyList())));
            fail("Expected IllegalArgumentException for virtio-net-device on x86_64");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("not compatible"));
        }
    }

    @Test
    public void testAllFourSupportedModesAndCommandGeneration() {
        // 1. USER_NAT with custom DNS
        VmNetworkConfig nat = new VmNetworkConfig("vm-nat", "x86_64",
                VmNetworkConfig.NetworkMode.USER_NAT,
                Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                        "nic0", true, VmNetworkConfig.AdapterModel.E1000,
                        "52:54:00:11:22:33", "10.0.2.0/24", "10.0.2.15", "1.1.1.1", false,
                        Collections.<SshForwardConfig.ForwardRule>emptyList())));
        List<String> natArgv = VmNetworkCommandBuilder.buildArgv(nat);
        assertEquals(4, natArgv.size());
        assertEquals("-netdev", natArgv.get(0));
        assertTrue(natArgv.get(1).contains("user,id=net_nic0"));
        assertTrue(natArgv.get(1).contains("dns=1.1.1.1"));
        assertFalse(natArgv.get(1).contains("restrict=on"));
        assertEquals("-device", natArgv.get(2));
        assertEquals("e1000,netdev=net_nic0,mac=52:54:00:11:22:33", natArgv.get(3));

        // 2. ISOLATED (restrict=on)
        VmNetworkConfig iso = new VmNetworkConfig("vm-iso", "aarch64",
                VmNetworkConfig.NetworkMode.ISOLATED,
                Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                        "nic0", true, VmNetworkConfig.AdapterModel.VIRTIO_NET_DEVICE,
                        "52:54:00:11:22:44", "10.0.3.0/24", "10.0.3.15", "", false,
                        Collections.<SshForwardConfig.ForwardRule>emptyList())));
        List<String> isoArgv = VmNetworkCommandBuilder.buildArgv(iso);
        assertTrue(isoArgv.get(1).contains("restrict=on"));
        assertFalse(isoArgv.get(1).contains("hostfwd="));

        // 3. PORT_FORWARDED (loopback default)
        List<SshForwardConfig.ForwardRule> rules = SshForwardConfig.parseAndValidate("tcp:2222:22,udp:5353:53", false);
        VmNetworkConfig fwd = new VmNetworkConfig("vm-fwd", "x86_64",
                VmNetworkConfig.NetworkMode.PORT_FORWARDED,
                Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                        "nic0", true, VmNetworkConfig.AdapterModel.RTL8139,
                        "52:54:00:11:22:55", "10.0.2.0/24", "10.0.2.15", "", false, rules)));
        List<String> fwdArgv = VmNetworkCommandBuilder.buildArgv(fwd);
        assertTrue(fwdArgv.get(1).contains("hostfwd=tcp:127.0.0.1:2222-:22"));
        assertTrue(fwdArgv.get(1).contains("hostfwd=udp:127.0.0.1:5353-:53"));
        assertEquals("rtl8139,netdev=net_nic0,mac=52:54:00:11:22:55", fwdArgv.get(3));

        // 4. OFFLINE
        VmNetworkConfig off = new VmNetworkConfig("vm-off", "aarch64",
                VmNetworkConfig.NetworkMode.OFFLINE,
                Collections.<VmNetworkConfig.NetworkInterfaceSpec>emptyList());
        assertEquals(Arrays.asList("-net", "none"), VmNetworkCommandBuilder.buildArgv(off));
    }

    @Test
    public void testMultiNicAndValidationRejections() {
        VmNetworkConfig.NetworkInterfaceSpec n0 = new VmNetworkConfig.NetworkInterfaceSpec(
                "nic0", true, VmNetworkConfig.AdapterModel.VIRTIO_NET_PCI,
                "52:54:00:01:02:03", "10.0.2.0/24", "10.0.2.15", "", false,
                Collections.<SshForwardConfig.ForwardRule>emptyList());
        VmNetworkConfig.NetworkInterfaceSpec n1 = new VmNetworkConfig.NetworkInterfaceSpec(
                "nic1", true, VmNetworkConfig.AdapterModel.E1000E,
                "52:54:00:01:02:04", "10.0.3.0/24", "10.0.3.15", "", false,
                Collections.<SshForwardConfig.ForwardRule>emptyList());
        VmNetworkConfig multi = new VmNetworkConfig("multi-vm", "x86_64",
                VmNetworkConfig.NetworkMode.USER_NAT, Arrays.asList(n0, n1));
        List<String> argv = VmNetworkCommandBuilder.buildArgv(multi);
        assertEquals(8, argv.size());
        assertTrue(argv.get(1).contains("id=net_nic0"));
        assertTrue(argv.get(5).contains("id=net_nic1"));

        // Duplicate MAC rejected
        try {
            new VmNetworkConfig("dup-mac", "x86_64", VmNetworkConfig.NetworkMode.USER_NAT,
                    Arrays.asList(n0, new VmNetworkConfig.NetworkInterfaceSpec(
                            "nic1", true, VmNetworkConfig.AdapterModel.E1000,
                            "52:54:00:01:02:03", "10.0.3.0/24", "10.0.3.15", "", false,
                            Collections.<SshForwardConfig.ForwardRule>emptyList())));
            fail("Expected duplicate MAC rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("Duplicate MAC"));
        }

        // TAP and bridged explicitly rejected without root
        for (String mode : Arrays.asList("tap", "bridge", "bridged", "macvtap", "vde")) {
            try {
                VmNetworkConfig.NetworkMode.fromId(mode);
                fail("Expected UnsupportedOperationException for " + mode);
            } catch (UnsupportedOperationException expected) {
                assertTrue(expected.getMessage().contains("root"));
            }
            try {
                VmNetworkCommandBuilder.rejectIfUnsupportedMode(mode);
                fail("Expected UnsupportedOperationException from command builder for " + mode);
            } catch (UnsupportedOperationException expected) {
                assertTrue(expected.getMessage().contains("disabled"));
            }
        }

        // Multicast, broadcast, all-zero, malformed MAC rejected
        for (String badMac : Arrays.asList("01:00:5e:00:00:01", "ff:ff:ff:ff:ff:ff",
                "00:00:00:00:00:00", "52:54:00:zz:11:22")) {
            try {
                VmNetworkConfig.validateAndNormalizeMac(badMac);
                fail("Expected invalid MAC rejection: " + badMac);
            } catch (IllegalArgumentException expected) {
                // OK
            }
        }

        // Non-loopback bind without LAN opt-in rejected
        try {
            new VmNetworkConfig.NetworkInterfaceSpec(
                    "nic0", true, VmNetworkConfig.AdapterModel.E1000,
                    "52:54:00:aa:bb:dd", "10.0.2.0/24", "10.0.2.15", "", false,
                    Collections.singletonList(new SshForwardConfig.ForwardRule(
                            "tcp", NetworkSecurityPolicy.ANY_HOST, 2222, 22)));
            fail("Expected SecurityException for 0.0.0.0 without LAN opt-in");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("LAN opt-in"));
        }

        // Privileged host port rejected
        try {
            new VmNetworkConfig.NetworkInterfaceSpec(
                    "nic0", true, VmNetworkConfig.AdapterModel.E1000,
                    "52:54:00:aa:bb:de", "10.0.2.0/24", "10.0.2.15", "", false,
                    Collections.singletonList(new SshForwardConfig.ForwardRule(
                            "tcp", NetworkSecurityPolicy.LOOPBACK_HOST, 80, 80)));
            fail("Expected privileged port rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("1024"));
        }

        // Port forwards forbidden in ISOLATED mode
        try {
            new VmNetworkConfig("iso-fwd", "x86_64", VmNetworkConfig.NetworkMode.ISOLATED,
                    Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                            "nic0", true, VmNetworkConfig.AdapterModel.E1000,
                            "52:54:00:aa:bb:df", "10.0.2.0/24", "10.0.2.15", "", false,
                            SshForwardConfig.parseAndValidate("tcp:2222:22", false))));
            fail("Expected ISOLATED port-forward rejection");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("ISOLATED"));
        }
    }

    @Test
    public void testJsonPersistenceRoundTrip() throws Exception {
        File vmDir = tmp.newFolder("vm-persist");
        List<SshForwardConfig.ForwardRule> rules = SshForwardConfig.parseAndValidate("tcp:2225:22,udp:5355:53", true);
        VmNetworkConfig original = new VmNetworkConfig("persist-vm", "aarch64",
                VmNetworkConfig.NetworkMode.PORT_FORWARDED,
                Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                        "nic0", true, VmNetworkConfig.AdapterModel.VIRTIO_NET_DEVICE,
                        "52:54:00:42:42:42", "10.0.4.0/24", "10.0.4.20", "9.9.9.9", true, rules)));

        File saved = original.saveToDirectory(vmDir);
        assertTrue(saved.isFile());

        VmNetworkConfig loaded = VmNetworkConfig.loadFromDirectory(vmDir, "fallback", "x86_64");
        assertEquals("persist-vm", loaded.vmId);
        assertEquals("aarch64", loaded.guestArch);
        assertEquals(VmNetworkConfig.NetworkMode.PORT_FORWARDED, loaded.mode);
        assertEquals(1, loaded.interfaces.size());
        VmNetworkConfig.NetworkInterfaceSpec nic = loaded.interfaces.get(0);
        assertEquals("52:54:00:42:42:42", nic.macAddress);
        assertEquals("10.0.4.0/24", nic.subnetCidr);
        assertEquals("10.0.4.20", nic.dhcpStart);
        assertEquals("9.9.9.9", nic.dnsServer);
        assertTrue(nic.lanExposureOptIn);
        assertEquals(2, nic.portForwards.size());
        assertEquals(NetworkSecurityPolicy.ANY_HOST, nic.portForwards.get(0).hostBind);
    }
}
