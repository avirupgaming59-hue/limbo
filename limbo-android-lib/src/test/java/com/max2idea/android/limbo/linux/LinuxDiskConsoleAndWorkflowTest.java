/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

import com.max2idea.android.limbo.catalog.LocalMediaManager;
import com.max2idea.android.limbo.catalog.LocalMediaStore;
import com.max2idea.android.limbo.catalog.MediaIntegrityVerifier;
import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;
import com.max2idea.android.limbo.storage.QemuImgManager;
import com.max2idea.android.limbo.vm.VmManager;
import com.max2idea.android.limbo.vm.VmRuntime;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 3 unit tests for VirtualDiskManager, FirmwareManager, GuestTerminalSession,
 * UserspaceTranslationBoundary, and the 15-state LinuxInstallWorkflowManager.
 */
public class LinuxDiskConsoleAndWorkflowTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String VALID_SHA256 =
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Test
    public void testVirtualDiskCreationProtectionMetadataAndCorruptionDetection() throws Exception {
        File vmDir = tmp.newFolder("vm1");
        VirtualDiskManager rawMgr = new VirtualDiskManager();

        // Pure-Java RAW creation works cleanly
        VirtualDiskManager.DiskMetadata rawMeta = rawMgr.createDisk(
                "vm1", VmRuntime.State.STOPPED, null, vmDir, "root.raw", "raw", 256L, "ext4", 1024L * 1024L * 1024L);
        assertTrue(new File(rawMeta.diskPath).isFile());
        assertEquals(256L * 1024L * 1024L, new File(rawMeta.diskPath).length());
        assertNotNull(rawMgr.loadMetadata(new File(rawMeta.diskPath)));

        // Overwrite protection
        boolean overwriteRejected = false;
        try {
            rawMgr.createDisk("vm1", VmRuntime.State.STOPPED, null, vmDir, "root.raw", "raw", 256L, "ext4", 1024L * 1024L * 1024L);
        } catch (IllegalStateException ex) {
            overwriteRejected = true;
        }
        assertTrue(overwriteRejected);

        // ISO rejected as writable disk
        boolean isoRejected = false;
        try {
            rawMgr.createDisk("vm1", VmRuntime.State.STOPPED, null, vmDir, "installer.iso", "raw", 256L, "ext4", 1024L * 1024L * 1024L);
        } catch (IllegalArgumentException ex) {
            isoRejected = true;
        }
        assertTrue(isoRejected);

        // Refuses disk creation while VM is RUNNING
        boolean runningRejected = false;
        try {
            rawMgr.createDisk("vm1", VmRuntime.State.RUNNING, null, vmDir, "second.raw", "raw", 256L, "ext4", 1024L * 1024L * 1024L);
        } catch (IllegalStateException ex) {
            runningRejected = true;
        }
        assertTrue(runningRejected);

        // QCOW2 creation via mocked qemu-img writes valid QFI\xfb magic
        AtomicReference<String[]> capturedArgv = new AtomicReference<>();
        VirtualDiskManager qcowMgr = new VirtualDiskManager(argv -> {
            capturedArgv.set(argv);
            File out = new File(argv[argv.length - 2]);
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(new byte[]{'Q', 'F', 'I', (byte) 0xFB, 0, 0, 0, 3});
            }
            return new QemuImgManager.ExecResult(0, "Formatting", "");
        });
        VirtualDiskManager.DiskMetadata qcowMeta = qcowMgr.createDisk(
                "vm1", VmRuntime.State.STOPPED, "/lib/libqemu-img.so", vmDir,
                "system.qcow2", "qcow2", 512L, "ext4", 1024L * 1024L * 1024L);
        assertTrue(qcowMeta.createdViaQemuImg);
        assertEquals("qcow2", capturedArgv.get()[3]);
        assertTrue(qcowMgr.inspectDisk(qcowMeta.diskPath, "qcow2").isHealthy());

        // Corrupted QCOW2 header detected
        File badQcow = new File(vmDir, "corrupt.qcow2");
        try (FileOutputStream fos = new FileOutputStream(badQcow)) {
            fos.write(new byte[]{'B', 'A', 'D', '!', 0, 0, 0, 0});
        }
        assertEquals(VirtualDiskManager.DiskHealth.Status.CORRUPTED_HEADER,
                qcowMgr.inspectDisk(badQcow.getAbsolutePath(), "qcow2").status);
    }

    @Test
    public void testFirmwarePerVmVarsCopyNeverOverwritesExisting() throws Exception {
        File template = tmp.newFile("AAVMF_VARS.fd");
        try (FileOutputStream fos = new FileOutputStream(template)) {
            fos.write("TEMPLATE-UEFI-VARS".getBytes(StandardCharsets.UTF_8));
        }
        File vmDir = tmp.newFolder("vm_vars");
        File provisioned = FirmwareManager.ensurePerVmVarsFile(template, vmDir, "vm_vars.fd");
        assertTrue(provisioned.isFile());

        // Simulate guest writing EFI BootOrder entry into its persistent VARS file
        try (FileOutputStream fos = new FileOutputStream(provisioned)) {
            fos.write("GUEST-MODIFIED-BOOT-ENTRY".getBytes(StandardCharsets.UTF_8));
        }
        // Calling ensurePerVmVarsFile again MUST NOT overwrite guest changes
        File secondCall = FirmwareManager.ensurePerVmVarsFile(template, vmDir, "vm_vars.fd");
        assertEquals(provisioned.getAbsolutePath(), secondCall.getAbsolutePath());
        byte[] content = new byte[(int) secondCall.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(secondCall)) {
            assertEquals(content.length, in.read(content));
        }
        assertEquals("GUEST-MODIFIED-BOOT-ENTRY", new String(content, StandardCharsets.UTF_8));
    }

    @Test
    public void testGuestTerminalUtf8SplitAnsiControlKeysAndClearOnClose() throws Exception {
        ByteArrayOutputStream toGuest = new ByteArrayOutputStream();
        try (java.io.PipedOutputStream guestTx = new java.io.PipedOutputStream();
             java.io.PipedInputStream fromGuest = new java.io.PipedInputStream(guestTx)) {
            GuestTerminalSession session = new GuestTerminalSession(
                    "vm-term", fromGuest, toGuest, true);
            session.start();

            // Split a 3-byte UTF-8 character ('€' = E2 82 AC) across two chunks
            byte[] utf8 = "ok:\u20AC!".getBytes(StandardCharsets.UTF_8);
            String p1 = session.decodeChunk(utf8, 0, 4); // includes E2 (incomplete)
            String p2 = session.decodeChunk(utf8, 4, utf8.length - 4);
            assertEquals("ok:\u20AC!", p1 + p2);

            // Strip ANSI escape sequences cleanly
            byte[] ansi = "\u001B[32mLinux\u001B[0m".getBytes(StandardCharsets.UTF_8);
            assertEquals("Linux", session.decodeChunk(ansi, 0, ansi.length));

            // Keyboard input, newline normalization, control key & resize
            session.sendLine("uname -a");
            session.sendControlKey(GuestTerminalSession.ControlKey.CTRL_C);
            session.setTerminalSize(120, 40);
            assertEquals("stty cols 120 rows 40\r", session.buildGuestResizeCommand());
            byte[] expectedSent = "uname -a\r\u0003".getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(expectedSent, toGuest.toByteArray());

            // Shutdown clears buffered terminal history
            assertFalse(session.getHistorySnapshot().isEmpty());
            session.close();
            assertFalse(session.isActive());
            assertEquals("", session.getHistorySnapshot());
        }
    }

    @Test
    public void testFullInstallWorkflowLifecycleAndEvidenceGateAndBoundary() throws Exception {
        File vmsRoot = tmp.newFolder("vms");
        File mediaRoot = tmp.newFolder("media");
        File libDir = tmp.newFolder("libs");
        assertTrue(new File(libDir, "libqemu-system-aarch64.so").createNewFile());

        File aavmfCode = tmp.newFile("AAVMF_CODE.fd");
        File aavmfVars = tmp.newFile("AAVMF_VARS.fd");
        try (FileOutputStream fos = new FileOutputStream(aavmfCode)) {
            fos.write("FAKE-AAVMF-CODE-IMAGE".getBytes(StandardCharsets.UTF_8));
        }
        try (FileOutputStream fos = new FileOutputStream(aavmfVars)) {
            fos.write("FAKE-AAVMF-VARS-IMAGE".getBytes(StandardCharsets.UTF_8));
        }

        // Seed verified Phase 2 ISO record
        LocalMediaStore mediaStore = new LocalMediaStore(mediaRoot);
        File isoFile = mediaStore.resolveSafeMediaFile("alpine-virt-3.25.1-aarch64.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write("FAKE-ISO-FIXTURE".getBytes(StandardCharsets.UTF_8));
        }
        mediaStore.putRecord(new LocalMediaStore.LocalMediaRecord(
                "alpine_3.25.1_arm64", "alpine", "3.25.1",
                OsCatalogModels.CpuArch.ARM64, OsCatalogModels.MediaType.INSTALLER_ISO,
                isoFile.getName(), LocalMediaStore.StorageType.APP_PRIVATE_FILE,
                isoFile.getAbsolutePath(), "", "", isoFile.length(), isoFile.length(),
                true, "", "", "https://dl-cdn.alpinelinux.org/alpine/test.iso",
                VALID_SHA256, "", VALID_SHA256,
                LocalMediaStore.DownloadState.VERIFIED_READY,
                MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE, 100L));
        mediaStore.save();

        VmManager vmManager = new VmManager(vmsRoot);
        LocalMediaManager mediaMgr = new LocalMediaManager(mediaStore);
        VirtualDiskManager diskMgr = new VirtualDiskManager();
        LinuxInstallWorkflowManager wf = new LinuxInstallWorkflowManager(vmManager, mediaMgr, diskMgr);

        LinuxVmConfig cfg = new LinuxVmConfig(
                "vm-alpine-1", "Alpine Test", "alpine", "3.25.1",
                OsCatalogModels.CpuArch.ARM64, "virt", "cortex-a53", 1, 256,
                "", 256L, "raw", LinuxVmConfig.StorageController.VIRTIO_BLK,
                LinuxVmConfig.FirmwareType.UEFI_AAVMF, aavmfCode.getAbsolutePath(), "",
                LinuxVmConfig.BootOrder.DISK_ONLY, "", false,
                "unix", true, false, "", false, "",
                LinuxVmConfig.AccelerationMode.TCG_SINGLE
        );

        LinuxInstallWorkflowManager.WorkflowSnapshot snap = wf.configureVm(cfg);
        assertEquals(LinuxInstallWorkflowManager.InstallState.VM_CONFIGURED, snap.state);

        QemuEngineProbe.EngineReport probe = QemuEngineProbe.probe(libDir, new File(libDir, "no_kvm"));
        QemuCommandBuilder.BuildResult installCmd = wf.prepareInstallerBoot(
                snap, "alpine_3.25.1_arm64", null, aavmfVars,
                "ext4", 2L * 1024L * 1024L * 1024L, 2048L, false, probe);
        assertTrue("Errors: " + installCmd.errors, installCmd.isValid());
        assertTrue("ISO must be locked during install", mediaMgr.isInUse("alpine_3.25.1_arm64"));
        assertFalse("Cannot delete locked ISO", mediaMgr.deleteUnusedMedia("alpine_3.25.1_arm64").deleted);

        File vmDir = vmManager.getInstanceById("vm-alpine-1").getInstanceDir();
        LinuxInstallWorkflowManager.WorkflowSnapshot booting = wf.loadSnapshot(vmDir);
        assertEquals(LinuxInstallWorkflowManager.InstallState.INSTALLER_BOOTING, booting.state);
        assertTrue(booting.config.isoAttached);

        // Must NOT falsely mark complete without clean exit + evidence
        LinuxInstallWorkflowManager.WorkflowSnapshot rejectedComplete =
                wf.completeInstallationWithEvidence(booting, false, false);
        assertEquals(LinuxInstallWorkflowManager.InstallState.INSTALLATION_IN_PROGRESS, rejectedComplete.state);
        assertFalse(rejectedComplete.installationVerifiedByEvidence);

        // Clean installer exit + explicit confirmation -> detaches ISO & releases lock
        LinuxInstallWorkflowManager.WorkflowSnapshot completed =
                wf.completeInstallationWithEvidence(booting, true, true);
        assertEquals(LinuxInstallWorkflowManager.InstallState.INSTALLATION_COMPLETED, completed.state);
        assertTrue(completed.installationVerifiedByEvidence);
        assertFalse(completed.config.isoAttached);
        assertFalse(mediaMgr.isInUse("alpine_3.25.1_arm64"));

        // Boot installed guest independently from preserved virtual disk (no ISO)
        QemuCommandBuilder.BuildResult installedCmd =
                wf.prepareInstalledSystemBoot(completed, 2048L, false, probe);
        assertTrue(installedCmd.isValid());
        assertFalse(installedCmd.args.stream().anyMatch(a -> a.contains("media=cdrom")));
        assertEquals(LinuxInstallWorkflowManager.InstallState.INSTALLED_SYSTEM_BOOTING,
                wf.loadSnapshot(vmDir).state);

        // Optional userspace translation boundary is never full-system virtualization
        UserspaceTranslationBoundary box64 = new UserspaceTranslationBoundary() {
            @Override
            public LayerType getLayerType() {
                return LayerType.BOX64;
            }

            @Override
            public boolean isAvailableOnDevice() {
                return false;
            }
        };
        assertFalse(box64.isFullSystemVirtualization());
    }
}
