/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import com.max2idea.android.limbo.linux.QemuEngineProbe;
import com.max2idea.android.limbo.network.PortForwardRegistry;
import com.max2idea.android.limbo.network.VmNetworkConfig;
import com.max2idea.android.limbo.network.VmNetworkRuntimeManager;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;
import com.max2idea.android.limbo.storage.DiskLockRegistry;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Phase 7 automated JVM tests covering authorized forced stop, multi-VM isolation,
 * process-global QEMU owner enforcement, OPPO CPH2269 / Helio P35 resource limits,
 * low-memory trim cleanup, machine-type & firmware validation, and honest native probe checks.
 *
 * <p>NOTE: These are JVM automated unit tests — NOT real ARM64 Bionic QEMU runtime tests.
 */
public class Phase7RuntimeStabilityAndDeviceCompatTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testAuthorizedForceStopAndMultiVmIsolation() throws Exception {
        File baseDir = tmp.newFolder("vms-p7");
        VmManager manager = new VmManager(baseDir);

        VmProfile p1 = RuntimePresets.createPreset("alpine-micro-arm64", "vm-alpha", "Alpha");
        VmProfile p2 = RuntimePresets.createPreset("alpine-micro-arm64", "vm-beta", "Beta");
        VmInstance vm1 = manager.registerOrGet(p1);
        VmInstance vm2 = manager.registerOrGet(p2);

        manager.markRunning("vm-alpha", 101L, 256);
        manager.markRunning("vm-beta", 102L, 256);
        assertEquals(512L, manager.getAllocatedRamByActiveVmsMB());

        // Unauthorized forced termination MUST be rejected without altering state
        try {
            manager.forceStopSingleVm("vm-alpha", false, "unauthorized");
            fail("Expected SecurityException for unauthorized force stop");
        } catch (SecurityException expected) {
            assertEquals(VmRuntime.State.RUNNING, vm1.getRuntime().getState());
            assertEquals(VmRuntime.State.RUNNING, vm2.getRuntime().getState());
        }

        // Authorized forced termination stops ONLY vm-alpha; vm-beta remains untouched
        manager.forceStopSingleVm("vm-alpha", true, "User confirmed force stop");
        assertEquals(VmRuntime.State.STOPPED, vm1.getRuntime().getState());
        assertEquals(-9, vm1.getRuntime().getExitCode());
        assertEquals(-1L, vm1.getRuntime().getNativeHandleId());
        assertEquals(0, vm1.getRuntime().getAllocatedRamMB());

        assertEquals(VmRuntime.State.RUNNING, vm2.getRuntime().getState());
        assertEquals(102L, vm2.getRuntime().getNativeHandleId());
        assertEquals(256L, manager.getAllocatedRamByActiveVmsMB());
    }

    @Test
    public void testProcessGlobalOwnerGuardAndLowMemoryTrim() throws Exception {
        File baseDir = tmp.newFolder("vms-trim");
        VmManager manager = new VmManager(baseDir);

        VmProfile active = RuntimePresets.createPreset("arm64-linux-serial", "vm-live", "Live");
        VmProfile idle = RuntimePresets.createPreset("alpine-micro-arm64", "vm-idle", "Idle");
        manager.registerOrGet(active);
        manager.registerOrGet(idle);

        assertTrue(manager.canStartInCurrentProcess("vm-live"));
        manager.markRunning("vm-live", 201L, 512);
        assertEquals("vm-live", manager.getRunningProcessGlobalOwner());
        assertFalse(manager.canStartInCurrentProcess("vm-idle"));
        assertTrue(manager.canStartInCurrentProcess("vm-live"));

        // TRIM_MEMORY_RUNNING_LOW (10) evicts inactive controller cache, preserves active VM
        int evicted = manager.onTrimMemory(10);
        assertEquals(1, evicted);
        assertNotNull(manager.getInstanceById("vm-live"));
        assertNull(manager.getInstanceById("vm-idle"));
        assertEquals(VmRuntime.State.RUNNING, manager.getInstanceById("vm-live").getRuntime().getState());

        assertTrue(RamGuard.recommendTrimAction(15).startsWith("CRITICAL"));
        assertTrue(RamGuard.recommendTrimAction(10).startsWith("LOW"));
        assertTrue(RamGuard.recommendTrimAction(5).startsWith("MODERATE"));
        assertTrue(RamGuard.recommendTrimAction(0).startsWith("NORMAL"));
    }

    @Test
    public void testOppoCph2269HelioP35ResourceLimits() {
        RamGuard.DeviceResourceProfile p = RamGuard.DeviceResourceProfile.OPPO_CPH2269_LOW_RAM;

        // Safe single light VM
        RamGuard.Decision ok = RamGuard.evaluateResourcePlan(1800, 0, 0, 512, 1, p, false);
        assertEquals(RamGuard.Status.SAFE, ok.status);

        // Above recommended RAM/CPU warns honestly
        RamGuard.Decision warn = RamGuard.evaluateResourcePlan(2500, 0, 0, 1280, 3, p, false);
        assertEquals(RamGuard.Status.WARN, warn.status);
        assertTrue(warn.message.contains("degrade"));

        // Rejects excessive CPU threads (>4)
        RamGuard.Decision cpuFail = RamGuard.evaluateResourcePlan(3000, 0, 0, 512, 6, p, false);
        assertEquals(RamGuard.Status.REJECT, cpuFail.status);

        // Rejects RAM above hard safe cap (>1536 MB)
        RamGuard.Decision ramFail = RamGuard.evaluateResourcePlan(4000, 0, 0, 2048, 2, p, false);
        assertEquals(RamGuard.Status.REJECT, ramFail.status);

        // Rejects concurrent heavy VMs on Helio P35
        RamGuard.Decision multiFail = RamGuard.evaluateResourcePlan(3000, 512, 1, 512, 1, p, false);
        assertEquals(RamGuard.Status.REJECT, multiFail.status);
        assertTrue(multiFail.message.contains("Concurrent heavy VMs"));

        // Rejects when Android signals low memory
        RamGuard.Decision lowMem = RamGuard.evaluateResourcePlan(1500, 0, 0, 256, 1, p, true);
        assertEquals(RamGuard.Status.REJECT, lowMem.status);
    }

    @Test
    public void testMachineTypeFirmwareAndKvmOverrideProtection() throws Exception {
        // Unsupported machine types rejected per architecture
        VmProfile badArm = RuntimePresets.createPreset("arm64-linux-serial", "bad-arm", "Bad ARM");
        badArm.machineType = "q35";
        QemuCommandBuilder.BuildResult r1 = QemuCommandBuilder.build(badArm, null, null, null, null, null, false);
        assertFalse(r1.isValid());
        assertTrue(r1.errors.get(0).contains("Unsupported machine type"));

        VmProfile badX86 = RuntimePresets.createPreset("x86_64-linux-serial", "bad-x86", "Bad x86");
        badX86.machineType = "virt";
        QemuCommandBuilder.BuildResult r2 = QemuCommandBuilder.build(badX86, null, null, null, null, null, false);
        assertFalse(r2.isValid());
        assertTrue(r2.errors.get(0).contains("Unsupported machine type"));

        // Custom -enable-kvm is stripped/warned and overridden by -accel tcg
        VmProfile kvmTry = RuntimePresets.createPreset("arm64-linux-serial", "kvm-try", "KVM Try");
        kvmTry.customQemuArgs = "-enable-kvm";
        QemuCommandBuilder.BuildResult r3 = QemuCommandBuilder.build(kvmTry, null, null, null, null, null, false);
        assertTrue(r3.isValid());
        assertFalse(r3.args.contains("-enable-kvm"));
        assertTrue(r3.args.contains("tcg,thread=single"));
        assertTrue(r3.warnings.stream().anyMatch(w -> w.contains("overridden to TCG-only")));

        // Firmware validation checks both architecture match and real file presence
        File fwDir = tmp.newFolder("fw");
        File validAavmf = new File(fwDir, "QEMU_EFI.fd");
        try (FileOutputStream fos = new FileOutputStream(validAavmf)) {
            fos.write(new byte[64]);
        }
        assertTrue(QemuCommandBuilder.isUefiFirmwarePath(validAavmf.getName()));
        assertNull(QemuCommandBuilder.validateFirmwareFile("arm64", validAavmf.getAbsolutePath()));
        assertNotNull(QemuCommandBuilder.validateFirmwareFile("arm64", new File(fwDir, "missing.fd").getAbsolutePath()));
        assertNotNull(QemuCommandBuilder.validateFirmwareFile("arm64", "/tmp/OVMF_CODE.fd"));
        assertNotNull(QemuCommandBuilder.validateFirmwareFile("arm64", "/tmp/../escape/QEMU_EFI.fd"));
    }

    @Test
    public void testCrossPhaseIntegrationCleanupAndHonestNativeProbe() throws Exception {
        // Honest native probe on empty dir reports no QEMU/qemu-img/SDL2
        File emptyNativeDir = tmp.newFolder("empty-jni");
        File missingKvm = new File(emptyNativeDir, "no-such-kvm");
        QemuEngineProbe.EngineReport report = QemuEngineProbe.probe(emptyNativeDir, missingKvm);
        assertFalse(report.aarch64EmulatorPresent);
        assertFalse(report.x86_64EmulatorPresent);
        assertFalse(report.qemuImgPresent);
        assertFalse(report.sdl2Present);
        assertFalse(report.kvmAccessibleReadWrite);

        // Cross-phase cleanup: crash releases both DiskLockRegistry lock and PortForwardRegistry binding
        File vmBase = tmp.newFolder("xphase-vms");
        VmManager manager = new VmManager(vmBase);
        DiskLockRegistry diskLocks = new DiskLockRegistry();
        PortForwardRegistry portRegistry = new PortForwardRegistry();
        VmNetworkRuntimeManager netMgr = new VmNetworkRuntimeManager(portRegistry);
        manager.getLifecycleManager().addListener(netMgr);

        File disk = new File(vmBase, "disk.qcow2");
        try (FileOutputStream fos = new FileOutputStream(disk)) {
            fos.write(new byte[]{'Q', 'F', 'I', (byte) 0xFB, 0, 0, 0, 3});
        }
        diskLocks.acquire(disk, "vm-x", "vm", DiskLockRegistry.LockMode.READ_WRITE);

        VmProfile p = RuntimePresets.createPreset("alpine-micro-arm64", "vm-x", "CrossPhase");
        manager.registerOrGet(p);
        VmNetworkConfig netCfg = new VmNetworkConfig("vm-x", "aarch64",
                VmNetworkConfig.NetworkMode.PORT_FORWARDED,
                Collections.singletonList(new VmNetworkConfig.NetworkInterfaceSpec(
                        "nic0", true, VmNetworkConfig.AdapterModel.VIRTIO_NET_DEVICE,
                        "52:54:00:77:88:99", "10.0.2.0/24", "10.0.2.15", "", false,
                        com.max2idea.android.limbo.console.SshForwardConfig.parseAndValidate("tcp:22777:22", false))));
        netMgr.prepareAndStart(netCfg, false);
        manager.markRunning("vm-x", 301L, 256);
        assertEquals(1, portRegistry.getTotalActiveBindings());
        assertTrue(diskLocks.isLocked(disk));

        // Simulate crash -> lifecycle listener releases ports; explicit owner release clears disk lock
        manager.markStopped("vm-x", -1, "Simulated native SIGSEGV");
        diskLocks.releaseAllForOwner("vm-x");
        assertEquals(0, portRegistry.getTotalActiveBindings());
        assertFalse(diskLocks.isLocked(disk));
        assertEquals(VmRuntime.State.ERROR, manager.getInstanceById("vm-x").getRuntime().getState());
    }
}
