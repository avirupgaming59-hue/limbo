/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import com.max2idea.android.limbo.catalog.MediaIntegrityVerifier;
import com.max2idea.android.limbo.vm.VmRuntime;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Phase 5 unit tests for DiskFormatCapabilities, SafDiskStorageManager,
 * DiskLockRegistry, and VmDiskAttachmentManager.
 */
public class StorageSafAndMultiDiskTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testFormatCapabilitiesAndHeaderIntegrityDetection() throws Exception {
        // Only qcow2 supports internal snapshots; raw/img/vdi/vmdk MUST honestly report false
        assertTrue(DiskFormatCapabilities.getSpec("qcow2").supportsInternalSnapshots);
        assertFalse(DiskFormatCapabilities.getSpec("raw").supportsInternalSnapshots);
        assertFalse(DiskFormatCapabilities.getSpec("img").supportsInternalSnapshots);
        assertFalse(DiskFormatCapabilities.getSpec("vdi").supportsInternalSnapshots);
        assertFalse(DiskFormatCapabilities.getSpec("vmdk").supportsInternalSnapshots);

        assertFalse(DiskFormatCapabilities.getSpec("qcow2").supportsShrinkResize);
        assertTrue(DiskFormatCapabilities.getSpec("qcow2").supportsGrowResize);
        assertFalse(DiskFormatCapabilities.getSpec("vdi").supportsGrowResize);
        assertFalse(DiskFormatCapabilities.getSpec("vmdk").supportsGrowResize);

        File dir = tmp.newFolder("fmts");
        File qcow = new File(dir, "a.qcow2");
        try (FileOutputStream fos = new FileOutputStream(qcow)) {
            fos.write(new byte[]{'Q', 'F', 'I', (byte) 0xFB, 0, 0, 0, 3});
        }
        assertEquals("qcow2", DiskFormatCapabilities.detectFormat(qcow));
        assertTrue(DiskFormatCapabilities.inspectImage(qcow, "qcow2").isHealthy());
        // Mismatch when QCOW2 file is falsely declared as raw
        assertEquals(DiskFormatCapabilities.IntegrityReport.Status.FORMAT_MISMATCH,
                DiskFormatCapabilities.inspectImage(qcow, "raw").status);

        File iso = new File(dir, "os.iso");
        try (FileOutputStream fos = new FileOutputStream(iso)) {
            fos.write("ISO".getBytes(StandardCharsets.US_ASCII));
        }
        assertEquals(DiskFormatCapabilities.IntegrityReport.Status.ISO_NOT_DISK,
                DiskFormatCapabilities.inspectImage(iso, "raw").status);

        File vmdkDesc = new File(dir, "d.vmdk");
        try (FileOutputStream fos = new FileOutputStream(vmdkDesc)) {
            fos.write("# Disk DescriptorFile\nversion=1\n".getBytes(StandardCharsets.US_ASCII));
        }
        assertEquals("vmdk", DiskFormatCapabilities.detectFormat(vmdkDesc));
        assertTrue(DiskFormatCapabilities.inspectImage(vmdkDesc, "vmdk").isHealthy());
    }

    @Test
    public void testSafPersistenceDisconnectedSdStreamingCancelHashAndFileOps() throws Exception {
        File root = tmp.newFolder("app_internal_vms");
        File outside = tmp.newFolder("unrelated_app");
        File vmDir = new File(root, "vm1");
        assertTrue(vmDir.mkdirs());

        byte[] payload = new byte[128 * 1024]; // 2 streaming chunks of 64 KiB
        Arrays.fill(payload, (byte) 0x42);

        AtomicBoolean permGranted = new AtomicBoolean(true);
        AtomicBoolean cardConnected = new AtomicBoolean(true);
        AtomicBoolean docDeleted = new AtomicBoolean(false);
        ByteArrayOutputStream exportedSink = new ByteArrayOutputStream();

        SafDiskStorageManager.SafDocumentBackend fakeSaf = new SafDiskStorageManager.SafDocumentBackend() {
            @Override
            public void takePersistablePermission(String treeUri) {
                if (!permGranted.get()) throw new SecurityException("Denied");
            }

            @Override
            public boolean hasPersistedReadWritePermission(String treeUri) {
                return permGranted.get();
            }

            @Override
            public boolean isAccessible(String treeUri) {
                return cardConnected.get();
            }

            @Override
            public long getAvailableBytes(String treeUri) {
                return 1024L * 1024L * 1024L;
            }

            @Override
            public long getDocumentSize(String documentUri) {
                return payload.length;
            }

            @Override
            public String createDocument(String treeUri, String mimeType, String safeFileName) {
                return treeUri + "/doc/" + safeFileName;
            }

            @Override
            public InputStream openInputStream(String documentUri) {
                return new ByteArrayInputStream(payload);
            }

            @Override
            public OutputStream openOutputStream(String documentUri) {
                exportedSink.reset();
                return exportedSink;
            }

            @Override
            public boolean deleteDocument(String documentUri) {
                docDeleted.set(true);
                return true;
            }
        };

        DiskLockRegistry locks = new DiskLockRegistry();
        SafDiskStorageManager saf = new SafDiskStorageManager(root, locks, fakeSaf);
        saf.registerSafDirectory("sd1", "My SD Card", "content://sd/tree/1234", "exfat");

        // Reload fresh manager to prove persistence across app restart
        SafDiskStorageManager reloaded = new SafDiskStorageManager(root, locks, fakeSaf);
        assertTrue(reloaded.checkAllSafVolumes().get(0).available);

        // Simulate disconnected SD card
        cardConnected.set(false);
        assertFalse(reloaded.checkAllSafVolumes().get(0).available);
        assertTrue(reloaded.checkAllSafVolumes().get(0).permissionValid);

        // Simulate revoked permission
        permGranted.set(false);
        assertFalse(reloaded.checkAllSafVolumes().get(0).permissionValid);
        permGranted.set(true);
        cardConnected.set(true);

        // Cancelled import cleans up .part file
        AtomicBoolean cancel = new AtomicBoolean(false);
        SafDiskStorageManager.TransferResult cancelled = reloaded.importDiskFromSaf(
                "content://sd/doc/disk.raw", vmDir, "cancelled.raw", "ext4",
                10L * 1024L * 1024L, "", false, cancel,
                (done, total) -> cancel.set(true));
        assertTrue(cancelled.cancelled);
        assertFalse(new File(vmDir, "cancelled.raw").exists());
        assertFalse(new File(vmDir, "cancelled.raw.import.part").exists());

        // Verified import succeeds & matches SHA-256
        AtomicLong lastProgress = new AtomicLong(0);
        SafDiskStorageManager.TransferResult imported = reloaded.importDiskFromSaf(
                "content://sd/doc/disk.raw", vmDir, "good.raw", "ext4",
                10L * 1024L * 1024L, "", false, new AtomicBoolean(false),
                (done, total) -> lastProgress.set(done));
        assertTrue(imported.message, imported.success);
        assertEquals(payload.length, lastProgress.get());
        File importedFile = new File(imported.destinationPathOrUri);
        assertEquals(imported.sha256Hex, MediaIntegrityVerifier.computeFileDigest(importedFile, "SHA-256"));

        // Mismatched SHA-256 rejected
        SafDiskStorageManager.TransferResult badHash = reloaded.importDiskFromSaf(
                "content://sd/doc/disk.raw", vmDir, "badhash.raw", "ext4",
                10L * 1024L * 1024L,
                "0000000000000000000000000000000000000000000000000000000000000000",
                false, null, null);
        assertFalse(badHash.success);
        assertFalse(new File(vmDir, "badhash.raw").exists());

        // Export to SD card verifies byte count & SHA-256
        SafDiskStorageManager.TransferResult exported = reloaded.exportDiskToSaf(
                importedFile, "content://sd/tree/1234", "exported.raw", "exfat",
                "vm1", null, null);
        assertTrue(exported.message, exported.success);
        assertEquals(imported.sha256Hex, exported.sha256Hex);
        assertEquals(payload.length, exportedSink.size());

        // Refuses deleting unrelated private app data
        File unrelatedFile = new File(outside, "secret.db");
        try (FileOutputStream fos = new FileOutputStream(unrelatedFile)) {
            fos.write("SECRET".getBytes(StandardCharsets.UTF_8));
        }
        boolean outsideBlocked = false;
        try {
            reloaded.deleteDiskFile(unrelatedFile);
        } catch (SecurityException ex) {
            outsideBlocked = true;
        }
        assertTrue(outsideBlocked);

        // Lock guards block delete & rename while active
        locks.acquire(importedFile, "vm1", "attach:disk0", DiskLockRegistry.LockMode.READ_WRITE);
        boolean deleteBlocked = false;
        try {
            reloaded.deleteDiskFile(importedFile);
        } catch (IllegalStateException ex) {
            deleteBlocked = true;
        }
        assertTrue(deleteBlocked);
        locks.release(importedFile, "vm1", "attach:disk0");

        // Rename, move, and delete succeed once unlocked
        File renamed = reloaded.renameDiskFile(importedFile, "renamed.raw", false);
        assertTrue(renamed.isFile());
        File movedDir = new File(root, "vm2");
        File moved = reloaded.moveDiskFile(renamed, movedDir, false);
        assertTrue(moved.isFile());
        reloaded.deleteDiskFile(moved);
        assertFalse(moved.exists());
    }

    @Test
    public void testMultiDiskAttachLocksDynamicFixedCreateResizeAndConvert() throws Exception {
        File vmDir = tmp.newFolder("vm_multi");
        DiskLockRegistry locks = new DiskLockRegistry();
        AtomicReference<String[]> lastArgv = new AtomicReference<>();

        VmDiskAttachmentManager mgr = new VmDiskAttachmentManager(argv -> {
            lastArgv.set(argv);
            if ("create".equals(argv[1])) {
                File out = new File(argv[argv.length - 2]);
                try (RandomAccessFile raf = new RandomAccessFile(out, "rw")) {
                    raf.write(new byte[]{'Q', 'F', 'I', (byte) 0xFB, 0, 0, 0, 3});
                }
            }
            return new QemuImgManager.ExecResult(0, "ok", "");
        }, locks);

        // Fixed preallocated QCOW2 inserts -o preallocation=full
        File fixedQcow = mgr.createDisk("/lib/libqemu-img.so", vmDir, "sys_fixed.qcow2",
                "qcow2", 512L, VmDiskAttachmentManager.AllocationMode.FIXED_PREALLOCATED,
                "ext4", 2L * 1024L * 1024L * 1024L, false);
        assertTrue(Arrays.asList(lastArgv.get()).contains("preallocation=full"));
        assertTrue(fixedQcow.isFile());

        // Dynamic RAW fallback without qemu-img
        VmDiskAttachmentManager rawOnly = new VmDiskAttachmentManager(null, locks);
        File dataRaw = rawOnly.createDisk(null, vmDir, "data.raw", "raw", 32L,
                VmDiskAttachmentManager.AllocationMode.DYNAMIC, "ext4", 1024L * 1024L * 1024L, false);
        assertEquals(32L * 1024L * 1024L, dataRaw.length());

        // Attach multiple disks (one RW, one RO)
        mgr.attachDisk("vm1", vmDir, new VmDiskAttachmentManager.DiskAttachment(
                "disk0", fixedQcow.getAbsolutePath(), "qcow2", "virtio-blk", "writeback", false, 1));
        List<VmDiskAttachmentManager.DiskAttachment> list = mgr.attachDisk("vm1", vmDir,
                new VmDiskAttachmentManager.DiskAttachment(
                        "disk1", dataRaw.getAbsolutePath(), "raw", "virtio-scsi", "writethrough", true, 0));
        assertEquals(2, list.size());

        // Conflicting concurrent RW lock from vm2 blocked; shared RO lock on dataRaw allowed!
        boolean rwConflict = false;
        try {
            locks.acquire(fixedQcow, "vm2", "attach:disk0", DiskLockRegistry.LockMode.READ_WRITE);
        } catch (IllegalStateException ex) {
            rwConflict = true;
        }
        assertTrue(rwConflict);
        locks.acquire(dataRaw, "vm2", "attach:shared", DiskLockRegistry.LockMode.READ_ONLY);
        locks.release(dataRaw, "vm2", "attach:shared");

        // Genuine QEMU multi-disk args generated with readonly=on for disk1
        String joined = String.join(" ", VmDiskAttachmentManager.buildQemuDriveArgs(list, true));
        assertTrue(joined.contains("id=disk0,format=qcow2,cache=writeback,readonly=off"));
        assertTrue(joined.contains("id=disk1,format=raw,cache=writethrough,readonly=on"));
        assertTrue(joined.contains("virtio-scsi-device,id=scsi_multi"));

        // Detach disk0 before resizing; resize MUST refuse without user authorization
        mgr.detachDisk("vm1", vmDir, "disk0", VmRuntime.State.STOPPED);
        boolean unauthBlocked = false;
        try {
            mgr.resizeDisk("/lib/libqemu-img.so", fixedQcow, "qcow2", "+1G", false,
                    false, VmRuntime.State.STOPPED, "vm1");
        } catch (SecurityException ex) {
            unauthBlocked = true;
        }
        assertTrue(unauthBlocked);

        // Authorized grow resize succeeds; shrink on qcow2 refused
        assertTrue(mgr.resizeDisk("/lib/libqemu-img.so", fixedQcow, "qcow2", "+1G", false,
                true, VmRuntime.State.STOPPED, "vm1").isSuccess());
        assertEquals("resize", lastArgv.get()[1]);

        boolean shrinkBlocked = false;
        try {
            mgr.resizeDisk("/lib/libqemu-img.so", fixedQcow, "qcow2", "-1G", true,
                    true, VmRuntime.State.STOPPED, "vm1");
        } catch (IllegalArgumentException ex) {
            shrinkBlocked = true;
        }
        assertTrue(shrinkBlocked);

        // Genuine qemu-img convert invoked
        File outImg = new File(vmDir, "converted.raw");
        assertTrue(mgr.convertDisk("/lib/libqemu-img.so", fixedQcow, "qcow2", outImg, "raw",
                false, false, "ext4", 2L * 1024L * 1024L * 1024L, "vm1").isSuccess());
        assertEquals("convert", lastArgv.get()[1]);
    }
}
