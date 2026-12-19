/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import com.max2idea.android.limbo.console.SshForwardConfig;
import com.max2idea.android.limbo.qemu.QemuArgParser;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class MultiVmPhase2Test {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void multiVmInstancesAreIsolatedAndStopDoesNotAffectOthers() throws Exception {
        File vmsDir = tempFolder.newFolder("vms");
        VmManager manager = new VmManager(vmsDir);

        VmProfile p1 = new VmProfile("vm-alpha", "Alpha");
        p1.ramMB = 256;
        p1.hostForwarding = "tcp:2222:22";

        VmProfile p2 = new VmProfile("vm-beta", "Beta");
        p2.ramMB = 384;
        p2.hostForwarding = "tcp:2223:22";

        VmInstance i1 = manager.registerOrGet(p1);
        VmInstance i2 = manager.registerOrGet(p2);

        assertNotEquals(i1.getInstanceDir(), i2.getInstanceDir());
        assertNotEquals(i1.getQmpSocketPath(), i2.getQmpSocketPath());
        assertNotEquals(i1.getSerialSocketPath(), i2.getSerialSocketPath());
        assertNotEquals(i1.getLogFilePath(), i2.getLogFilePath());

        manager.markRunning("vm-alpha", 101L, 256);
        manager.markRunning("vm-beta", 102L, 384);
        assertEquals(640L, manager.getAllocatedRamByActiveVmsMB());

        // Stopping alpha must leave beta completely unaffected
        manager.stopSingleVm("vm-alpha");
        assertEquals(VmRuntime.State.STOPPED, i1.getRuntime().getState());
        assertEquals(VmRuntime.State.RUNNING, i2.getRuntime().getState());
        assertEquals(384L, manager.getAllocatedRamByActiveVmsMB());
    }

    @Test
    public void lifecyclePreventsDuplicateStartAndInvalidTransitions() throws Exception {
        File vmsDir = tempFolder.newFolder("vms_lc");
        VmManager manager = new VmManager(vmsDir);
        VmLifecycleManager lc = manager.getLifecycleManager();

        VmInstance inst = manager.registerOrGet(new VmProfile("vm-one", "One"));
        assertTrue(lc.tryAcquireStart(inst, "first start"));
        assertFalse(lc.tryAcquireStart(inst, "duplicate start"));

        lc.transition(inst, VmRuntime.State.RUNNING, "booted");
        lc.transition(inst, VmRuntime.State.PAUSED, "pause");
        lc.transition(inst, VmRuntime.State.RUNNING, "resume");

        try {
            lc.transition(inst, VmRuntime.State.STARTING, "invalid while running");
            fail("Expected IllegalStateException");
        } catch (IllegalStateException expected) {
            // Expected
        }
    }

    @Test
    public void processDeathRecoveryNeverFalselyReportsRunning() throws Exception {
        File vmsDir = tempFolder.newFolder("vms_recover");
        VmProfileStore store = new VmProfileStore(vmsDir);
        VmProfile p = new VmProfile("stale-vm", "Stale VM");
        p.ramMB = 256;
        store.save(p);
        store.saveRuntimeState("stale-vm", VmRuntime.State.RUNNING, 0, null);

        VmManager restartedManager = new VmManager(vmsDir);
        int recovered = restartedManager.recoverAfterProcessRestart();
        assertEquals(1, recovered);
        VmInstance inst = restartedManager.getInstanceById("stale-vm");
        assertEquals(VmRuntime.State.STOPPED, inst.getRuntime().getState());
        assertEquals(0, inst.getRuntime().getAllocatedRamMB());
        assertTrue(inst.getRuntime().getLastError().contains("process restart"));
    }

    @Test
    public void saveIfAbsentNeverSilentlyOverwritesExistingProfile() throws Exception {
        File vmsDir = tempFolder.newFolder("vms_save");
        VmProfileStore store = new VmProfileStore(vmsDir);
        VmProfile original = new VmProfile("my-vm", "Original Name");
        original.ramMB = 256;
        assertTrue(store.saveIfAbsent(original));

        VmProfile duplicate = new VmProfile("my-vm", "Overwrite Attempt");
        duplicate.ramMB = 1024;
        assertFalse(store.saveIfAbsent(duplicate));

        VmProfile loaded = store.load("my-vm");
        assertEquals("Original Name", loaded.name);
        assertEquals(256, loaded.ramMB);
    }

    @Test
    public void crossVmPortConflictAndDuplicateArgDetectionWork() throws Exception {
        File vmsDir = tempFolder.newFolder("vms_net");
        VmManager manager = new VmManager(vmsDir);
        VmProfile p1 = new VmProfile("vm-a", "A");
        p1.hostForwarding = "tcp:2222:22";
        manager.registerOrGet(p1);
        manager.markRunning("vm-a", 1L, 256);

        VmProfile p2 = new VmProfile("vm-b", "B");
        p2.hostForwarding = "tcp:2222:22";
        manager.registerOrGet(p2);

        VmRuntimeController ctrlB = manager.getController("vm-b");
        QemuCommandBuilder.BuildResult res = ctrlB.prepareLaunch(
                "libqemu-system-aarch64.so", "/roms", null, false,
                RamGuard.evaluate(2000, 256, 256, 512, false),
                manager.getActiveHostForwards("vm-b"));
        assertFalse(res.isValid());
        assertTrue(res.errors.get(0).contains("conflict"));

        // Intra-VM duplicate host port rejected
        try {
            SshForwardConfig.parseAndValidate("tcp:2222:22,tcp:2222:2222", false);
            fail("Expected IllegalArgumentException for duplicate intra-VM port");
        } catch (IllegalArgumentException expected) {
            // Expected
        }

        // Duplicate/conflicting singleton flags rejected
        QemuArgParser.ParseResult parsed = QemuArgParser.parse("-M virt -machine pc -accel tcg -enable-kvm", false);
        assertFalse(parsed.isValid());
        assertEquals(2, parsed.errors.size());
    }

    @Test
    public void diagnosticsLoggerRotatesAndRedactsSecrets() throws Exception {
        File instanceDir = tempFolder.newFolder("vm_logs");
        VmDiagnosticsLogger logger = new VmDiagnosticsLogger("vm-sec", instanceDir, 4096L);

        logger.info(VmDiagnosticsLogger.Category.QMP,
                "connect password=superSecret123 token:abc999 user=admin");

        String content = new String(
                Files.readAllBytes(logger.getLogFile(VmDiagnosticsLogger.Category.QMP).toPath()),
                StandardCharsets.UTF_8);
        assertFalse(content.contains("superSecret123"));
        assertFalse(content.contains("abc999"));
        assertTrue(content.contains("[REDACTED]"));

        // Trigger log rotation
        String padding = new String(new char[600]).replace('\0', 'X');
        for (int i = 0; i < 12; i++) {
            logger.info(VmDiagnosticsLogger.Category.RUNTIME, "line " + i + " " + padding);
        }
        File rotated = new File(logger.getLogsDir(), VmDiagnosticsLogger.Category.RUNTIME.filename + ".1");
        assertTrue(rotated.exists());
    }
}
