/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import com.max2idea.android.limbo.security.PathSecurity;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class StorageAndSecurityTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void parseMountFilesystemDetectsVfatVsExfat() {
        String mounts = ""
                + "/dev/block/dm-0 / ext4 ro 0 0\n"
                + "/dev/fuse /storage/emulated sdcardfs rw 0 0\n"
                + "/dev/block/mmcblk1p1 /storage/1234-5678 vfat rw,nosuid 0 0\n"
                + "/dev/block/sda1 /storage/EXFAT-USB exfat rw 0 0\n";

        assertEquals("vfat", StorageManager.parseMountFilesystem(mounts, "/storage/1234-5678/Android/data/vms"));
        assertEquals("exfat", StorageManager.parseMountFilesystem(mounts, "/storage/EXFAT-USB/vms"));
        assertEquals("ext4", StorageManager.parseMountFilesystem(mounts, "/data/user/0/app"));
    }

    @Test
    public void fat32BoundaryEnforcedAt4GiBMinusOne() {
        assertTrue(StorageManager.checkFileFits(StorageManager.FAT32_MAX_FILE_SIZE, "vfat", 10_000_000_000L).ok);
        assertFalse(StorageManager.checkFileFits(StorageManager.FAT32_MAX_FILE_SIZE + 1L, "vfat", 10_000_000_000L).ok);
        assertTrue(StorageManager.checkFileFits(StorageManager.FAT32_MAX_FILE_SIZE + 1L, "exfat", 10_000_000_000L).ok);
    }

    @Test
    public void qemuImgCreateRefusesOverwriteAndUnsafeBackingChain() throws Exception {
        File existing = tempFolder.newFile("disk.qcow2");
        try {
            QemuImgManager.buildCreateArgv(
                    "/lib/libqemu-img.so", "qcow2", existing.getAbsolutePath(),
                    "10G", null, null, false, "ext4", 20_000_000_000L, 1_000_000L);
            fail("Expected IllegalStateException refusing overwrite");
        } catch (IllegalStateException expected) {
            // Expected
        }

        try {
            QemuImgManager.buildCreateArgv(
                    "/lib/libqemu-img.so", "qcow2", new File(tempFolder.getRoot(), "overlay.qcow2").getAbsolutePath(),
                    "4G", "/proc/self/fd/12", "qcow2", false, "ext4", 20_000_000_000L, 1_000_000L);
            fail("Expected SecurityException rejecting /proc/self/fd backing file");
        } catch (SecurityException expected) {
            // Expected
        }
    }

    @Test
    public void qemuImgCreateBuildsSafeArgv() {
        File out = new File(tempFolder.getRoot(), "newdisk.qcow2");
        String[] argv = QemuImgManager.buildCreateArgv(
                "/lib/libqemu-img.so", "qcow2", out.getAbsolutePath(),
                "2G", null, null, false, "vfat", 10_000_000_000L, 1024L);
        assertEquals("/lib/libqemu-img.so", argv[0]);
        assertEquals("create", argv[1]);
        assertEquals("-f", argv[2]);
        assertEquals("qcow2", argv[3]);
        assertEquals(out.getAbsolutePath(), argv[4]);
        assertEquals("2G", argv[5]);
    }

    @Test
    public void pathSecuritySanitizesAndPreventsTraversal() throws Exception {
        assertEquals("my_vm_1", PathSecurity.sanitizeVmId("my/vm:1"));
        assertFalse(PathSecurity.isSafeBackingChainPath("/proc/self/fd/9"));
        assertFalse(PathSecurity.isSafeBackingChainPath("content://doc/1"));
        assertFalse(PathSecurity.isSafeBackingChainPath("/vms/../etc/passwd"));
        assertTrue(PathSecurity.isForbiddenExecutablePath("/system/bin/sh"));

        File base = tempFolder.newFolder("sandbox");
        try {
            PathSecurity.resolveContainedFile(base, "../../outside.txt");
            fail("Expected SecurityException on path traversal");
        } catch (SecurityException expected) {
            // Expected
        }
    }
}
