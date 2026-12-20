/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import com.max2idea.android.limbo.vm.VmRuntime;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Phase 5 unit tests for SnapshotAndBackupManager (genuine QCOW2-only snapshots,
 * streaming backups, SHA-256 verification, cancellation, and crash recovery).
 */
public class SnapshotBackupAndSafetyTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testSnapshotsRefusedOnNonQcow2AndWorkOnQcow2() throws Exception {
        File dir = tmp.newFolder("snap");
        File qcow = new File(dir, "vm.qcow2");
        File raw = new File(dir, "vm.raw");
        try (FileOutputStream fos = new FileOutputStream(qcow)) {
            fos.write(new byte[]{'Q', 'F', 'I', (byte) 0xFB, 0, 0, 0, 3});
        }
        try (FileOutputStream fos = new FileOutputStream(raw)) {
            fos.write(new byte[1024]);
        }

        AtomicReference<String[]> lastArgv = new AtomicReference<>();
        String sampleList = ""
                + "Snapshot list:\n"
                + "ID        TAG               VM SIZE                DATE       VM CLOCK\n"
                + "1         clean_install         0 B 2026-12-20 08:00:00   00:00:00.000\n"
                + "2         after_update       12 MiB 2026-12-20 08:10:00   00:01:23.456\n";

        SnapshotAndBackupManager mgr = new SnapshotAndBackupManager(argv -> {
            lastArgv.set(argv);
            if ("-l".equals(argv[2])) {
                return new QemuImgManager.ExecResult(0, sampleList, "");
            }
            return new QemuImgManager.ExecResult(0, "ok", "");
        }, new DiskLockRegistry());

        // MUST honestly refuse internal snapshots on raw, img, vdi, vmdk
        for (String fmt : new String[]{"raw", "img", "vdi", "vmdk"}) {
            boolean refused = false;
            try {
                mgr.createSnapshot("/lib/libqemu-img.so", raw, fmt, "snap1", VmRuntime.State.STOPPED, "vm1");
            } catch (UnsupportedOperationException ex) {
                refused = true;
            }
            assertTrue("Expected snapshot refusal on " + fmt, refused);
        }

        // Refuse snapshot mutation while VM is RUNNING
        boolean runningBlocked = false;
        try {
            mgr.createSnapshot("/lib/libqemu-img.so", qcow, "qcow2", "snap1", VmRuntime.State.RUNNING, "vm1");
        } catch (IllegalStateException ex) {
            runningBlocked = true;
        }
        assertTrue(runningBlocked);

        // Create, list, restore, delete via genuine qemu-img snapshot argv
        assertTrue(mgr.createSnapshot("/lib/libqemu-img.so", qcow, "qcow2", "clean_install",
                VmRuntime.State.STOPPED, "vm1").isSuccess());
        assertEquals("-c", lastArgv.get()[2]);

        List<SnapshotAndBackupManager.SnapshotInfo> snaps =
                mgr.listSnapshots("/lib/libqemu-img.so", qcow, "qcow2");
        assertEquals(2, snaps.size());
        assertEquals("clean_install", snaps.get(0).tag);
        assertEquals("after_update", snaps.get(1).tag);

        assertTrue(mgr.restoreSnapshot("/lib/libqemu-img.so", qcow, "qcow2", "clean_install",
                VmRuntime.State.STOPPED, "vm1").isSuccess());
        assertEquals("-a", lastArgv.get()[2]);

        assertTrue(mgr.deleteSnapshot("/lib/libqemu-img.so", qcow, "qcow2", "after_update",
                VmRuntime.State.STOPPED, "vm1").isSuccess());
        assertEquals("-d", lastArgv.get()[2]);
    }

    @Test
    public void testStreamingBackupVerificationTamperDetectionCancelAndRecovery() throws Exception {
        File vmDir = tmp.newFolder("vm_bk");
        File backupDir = tmp.newFolder("backups");
        File disk = new File(vmDir, "guest.qcow2");
        try (FileOutputStream fos = new FileOutputStream(disk)) {
            fos.write(new byte[]{'Q', 'F', 'I', (byte) 0xFB, 0, 0, 0, 3});
            fos.write(new byte[128 * 1024]);
        }

        SnapshotAndBackupManager mgr = new SnapshotAndBackupManager(null, new DiskLockRegistry());

        // Refuses backup while VM is running
        assertFalse(mgr.backupDisk(disk, "qcow2", backupDir, "b1.qcow2", "ext4",
                10L * 1024L * 1024L, false, VmRuntime.State.RUNNING, "vm1", null, null).success);

        // Cancelled backup cleans temp & journal artifacts
        AtomicBoolean cancel = new AtomicBoolean(false);
        SnapshotAndBackupManager.BackupResult cancelled = mgr.backupDisk(
                disk, "qcow2", backupDir, "b_cancel.qcow2", "ext4",
                10L * 1024L * 1024L, false, VmRuntime.State.STOPPED, "vm1", cancel,
                (done, total) -> cancel.set(true));
        assertTrue(cancelled.cancelled);
        assertFalse(new File(backupDir, "b_cancel.qcow2").exists());
        assertFalse(new File(backupDir, "b_cancel.qcow2.backup.part").exists());
        assertFalse(new File(backupDir, "b_cancel.qcow2.inprogress.json").exists());

        // Valid backup creates manifest & passes SHA-256 verification
        SnapshotAndBackupManager.BackupResult ok = mgr.backupDisk(
                disk, "qcow2", backupDir, "b_good.qcow2", "ext4",
                10L * 1024L * 1024L, false, VmRuntime.State.STOPPED, "vm1", null, null);
        assertTrue(ok.message, ok.success);
        assertTrue(mgr.verifyBackup(ok.backupFile));

        // Simulate crash leaving orphaned .backup.part and .inprogress.json
        File orphanPart = new File(backupDir, "crash.qcow2.backup.part");
        File orphanJournal = new File(backupDir, "crash.qcow2.inprogress.json");
        assertTrue(orphanPart.createNewFile());
        assertTrue(orphanJournal.createNewFile());

        SnapshotAndBackupManager.RecoveryReport rec = mgr.recoverInterruptedBackups(backupDir);
        assertEquals(1, rec.orphanedTempFilesRemoved);
        assertEquals(1, rec.journalsCleared);
        assertEquals(1, rec.verifiedBackupsIntact);
        assertFalse(orphanPart.exists());
        assertFalse(orphanJournal.exists());
        assertTrue(mgr.verifyBackup(ok.backupFile));

        // Tamper detection catches modified backup bytes
        try (FileOutputStream fos = new FileOutputStream(ok.backupFile, true)) {
            fos.write(new byte[]{1});
        }
        assertFalse(mgr.verifyBackup(ok.backupFile));
    }
}
