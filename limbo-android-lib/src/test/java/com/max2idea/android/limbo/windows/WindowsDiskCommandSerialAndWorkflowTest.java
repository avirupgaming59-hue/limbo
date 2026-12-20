/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.windows;

import com.max2idea.android.limbo.catalog.LocalMediaManager;
import com.max2idea.android.limbo.catalog.LocalMediaStore;
import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.linux.LinuxVmConfig;
import com.max2idea.android.limbo.linux.QemuEngineProbe;
import com.max2idea.android.limbo.linux.VirtualDiskManager;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;
import com.max2idea.android.limbo.storage.QemuImgManager;
import com.max2idea.android.limbo.vm.VmManager;
import com.max2idea.android.limbo.vm.VmRuntime;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 4 unit tests for WindowsDiskManager, WindowsVmConfig, WindowsFullSystemCommandBuilder,
 * WindowsSerialConsoleSupport, and WindowsInstallWorkflowManager.
 */
public class WindowsDiskCommandSerialAndWorkflowTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testDiskFormatsValidationAndAtomicBackupRestore() throws Exception {
        File vmDir = tmp.newFolder("win_vm_disk");
        File backupDir = tmp.newFolder("win_backups");
        WindowsDiskManager diskMgr = new WindowsDiskManager(argv -> {
            String fmt = argv[3];
            File out = new File(argv[argv.length - 2]);
            try (RandomAccessFile raf = new RandomAccessFile(out, "rw")) {
                if ("qcow2".equals(fmt)) {
                    raf.write(new byte[]{'Q', 'F', 'I', (byte) 0xFB, 0, 0, 0, 3});
                } else if ("vdi".equals(fmt)) {
                    raf.setLength(128);
                    raf.seek(0x40L);
                    raf.write(new byte[]{0x7F, 0x10, (byte) 0xDA, (byte) 0xBE});
                } else if ("vmdk".equals(fmt)) {
                    raf.write(new byte[]{'K', 'D', 'M', 'V', 1, 0, 0, 0});
                } else {
                    raf.setLength(1024);
                }
            }
            return new QemuImgManager.ExecResult(0, "ok", "");
        });

        for (String fmt : new String[]{"qcow2", "raw", "img", "vdi", "vmdk"}) {
            VirtualDiskManager.DiskMetadata meta = diskMgr.createDisk(
                    "vm-win", VmRuntime.State.STOPPED, "/lib/libqemu-img.so",
                    vmDir, "disk_" + fmt + "." + fmt, fmt, 1024L, "ext4", 10L * 1024L * 1024L * 1024L);
            assertTrue("Expected healthy " + fmt, diskMgr.inspectDisk(meta.diskPath, fmt).isHealthy());
        }

        // ISO rejected as writable disk
        boolean isoRejected = false;
        try {
            diskMgr.createDisk("vm-win", VmRuntime.State.STOPPED, "/lib/libqemu-img.so",
                    vmDir, "win.iso", "qcow2", 1024L, "ext4", 10L * 1024L * 1024L * 1024L);
        } catch (IllegalArgumentException ex) {
            isoRejected = true;
        }
        assertTrue(isoRejected);

        // Corrupted VDI and VMDK headers detected
        File badVdi = new File(vmDir, "bad.vdi");
        try (FileOutputStream fos = new FileOutputStream(badVdi)) {
            fos.write(new byte[128]);
        }
        assertEquals(VirtualDiskManager.DiskHealth.Status.CORRUPTED_HEADER,
                diskMgr.inspectDisk(badVdi.getAbsolutePath(), "vdi").status);

        File badVmdk = new File(vmDir, "bad.vmdk");
        try (FileOutputStream fos = new FileOutputStream(badVmdk)) {
            fos.write("NOT-A-VMDK".getBytes(StandardCharsets.US_ASCII));
        }
        assertEquals(VirtualDiskManager.DiskHealth.Status.CORRUPTED_HEADER,
                diskMgr.inspectDisk(badVmdk.getAbsolutePath(), "vmdk").status);

        // Atomic backup + restore on stopped VM; refuse backup while running
        File src = new File(vmDir, "disk_qcow2.qcow2");
        File backup = diskMgr.backupDisk(src, VmRuntime.State.STOPPED, backupDir, "win_backup.qcow2", false);
        assertTrue(backup.isFile());
        boolean runningBlocked = false;
        try {
            diskMgr.backupDisk(src, VmRuntime.State.RUNNING, backupDir, "win_backup2.qcow2", false);
        } catch (IllegalStateException ex) {
            runningBlocked = true;
        }
        assertTrue(runningBlocked);

        File restoredDest = new File(vmDir, "restored.qcow2");
        assertTrue(diskMgr.restoreDisk(backup, VmRuntime.State.STOPPED, restoredDest, "qcow2", false).isHealthy());
    }

    @Test
    public void testCommandsForArm64Win11X64ServerAndLegacyXp() throws Exception {
        File disk = tmp.newFile("win.qcow2");
        File winIso = tmp.newFile("windows.iso");
        File drvIso = tmp.newFile("virtio-win.iso");
        File aavmfCode = tmp.newFile("AAVMF_CODE.fd");
        File aavmfVars = tmp.newFile("AAVMF_VARS.fd");
        File ovmfCode = tmp.newFile("OVMF_CODE.fd");
        File ovmfVars = tmp.newFile("OVMF_VARS.fd");

        // 1. ARM64 Windows 11 with UEFI AAVMF + driver ISO + VirtIO SCSI
        WindowsVmConfig arm11 = new WindowsVmConfig(
                "vm-w11-arm64", "Win11 ARM64", "windows-11", "Pro", "24H2",
                OsCatalogModels.CpuArch.ARM64, "virt", "cortex-a57", 2, 4096,
                disk.getAbsolutePath(), 65536L, "qcow2",
                LinuxVmConfig.StorageController.VIRTIO_SCSI, "virtio-net-device",
                LinuxVmConfig.FirmwareType.UEFI_AAVMF, aavmfCode.getAbsolutePath(), aavmfVars.getAbsolutePath(),
                LinuxVmConfig.BootOrder.ISO_FIRST, winIso.getAbsolutePath(), true,
                drvIso.getAbsolutePath(), true, true, true, false,
                "unix", false, true, false, "", false, "",
                LinuxVmConfig.AccelerationMode.TCG_MULTI, "STOPPED"
        );
        QemuCommandBuilder.BuildResult r1 = WindowsFullSystemCommandBuilder.build(
                arm11, "/lib/libqemu-system-aarch64.so", "/tmp/qmp.sock", "/tmp/ser.sock", false);
        assertTrue("Errors: " + r1.errors, r1.isValid());
        String c1 = String.join(" ", r1.args);
        assertTrue(c1.contains("-machine virt"));
        assertTrue(c1.contains("if=pflash,format=raw,readonly=on,file=" + aavmfCode.getAbsolutePath()));
        assertTrue(c1.contains("id=cd0,media=cdrom,readonly=on"));
        assertTrue(c1.contains("id=cd1,media=cdrom,readonly=on"));
        assertTrue(c1.contains("-rtc base=localtime"));
        assertTrue(c1.contains("-display none -nographic"));
        assertTrue(c1.contains("-accel tcg,thread=multi"));
        // Must honestly warn about terminal-only incompatibility for Win 11 client
        assertTrue(r1.warnings.stream().anyMatch(w -> w.toLowerCase().contains("incompatible")));

        // 2. x86-64 Windows Server 2022 with OVMF + SLIRP isolation + loopback hostfwd
        WindowsVmConfig srv22 = new WindowsVmConfig(
                "vm-srv22", "Server 2022", "windows-server-2022", "Server Core", "2022",
                OsCatalogModels.CpuArch.X86_64, "q35", "qemu64", 2, 2048,
                disk.getAbsolutePath(), 32768L, "qcow2",
                LinuxVmConfig.StorageController.SATA_AHCI, "e1000e",
                LinuxVmConfig.FirmwareType.UEFI_OVMF, ovmfCode.getAbsolutePath(), ovmfVars.getAbsolutePath(),
                LinuxVmConfig.BootOrder.ISO_FIRST, winIso.getAbsolutePath(), true,
                "", false, true, true, false,
                "unix", true, true, true, "", false, "",
                LinuxVmConfig.AccelerationMode.TCG_SINGLE, "STOPPED"
        );
        QemuCommandBuilder.BuildResult r2 = WindowsFullSystemCommandBuilder.build(
                srv22, "/lib/libqemu-system-x86_64.so", "/tmp/qmp.sock", "/tmp/ser.sock", false);
        assertTrue("Errors: " + r2.errors, r2.isValid());
        String c2 = String.join(" ", r2.args);
        assertTrue(c2.contains("-machine q35"));
        assertTrue(c2.contains("restrict=on"));
        assertTrue(c2.contains("e1000e,netdev=net0"));
        assertTrue(c2.contains("qemu-xhci"));

        // 3. Legacy Windows XP uses pc + BIOS + IDE + rtl8139 + EHCI
        WindowsVmConfig xp = new WindowsVmConfig(
                "vm-xp", "Windows XP", "windows-xp", "Pro", "SP3",
                OsCatalogModels.CpuArch.X86_64, "pc", "qemu64", 1, 512,
                disk.getAbsolutePath(), 8192L, "raw",
                LinuxVmConfig.StorageController.IDE, "rtl8139",
                LinuxVmConfig.FirmwareType.BIOS, "", "",
                LinuxVmConfig.BootOrder.ISO_FIRST, winIso.getAbsolutePath(), true,
                "", false, true, true, false,
                "unix", false, true, false, "tcp:13389:3389", false, "",
                LinuxVmConfig.AccelerationMode.TCG_SINGLE, "STOPPED"
        );
        QemuCommandBuilder.BuildResult r3 = WindowsFullSystemCommandBuilder.build(
                xp, "/lib/libqemu-system-x86_64.so", "/tmp/qmp.sock", "/tmp/ser.sock", false);
        assertTrue("Errors: " + r3.errors, r3.isValid());
        String c3 = String.join(" ", r3.args);
        assertTrue(c3.contains("-machine pc"));
        assertTrue(c3.contains("rtl8139,netdev=net0"));
        assertTrue(c3.contains("usb-ehci"));
        assertTrue(c3.contains("hostfwd=tcp:127.0.0.1:13389-:3389"));

        // 4. Rejects incompatible firmware (XP + OVMF), KVM unavailable, and shell injection
        WindowsVmConfig badXp = xp.withFirmware(LinuxVmConfig.FirmwareType.UEFI_OVMF, ovmfCode.getAbsolutePath(), "");
        assertFalse(WindowsFullSystemCommandBuilder.build(badXp, null, null, null, false).isValid());

        WindowsVmConfig badKvm = new WindowsVmConfig(
                "vm-kvm", "Bad KVM", "windows-server-2022", "Core", "2022",
                OsCatalogModels.CpuArch.X86_64, "q35", "qemu64", 1, 2048,
                disk.getAbsolutePath(), 32768L, "raw",
                LinuxVmConfig.StorageController.SATA_AHCI, "e1000e",
                LinuxVmConfig.FirmwareType.BIOS, "", "",
                LinuxVmConfig.BootOrder.DISK_ONLY, "", false, "", false,
                true, true, false, "unix", false, false, false, "", false, "; rm -rf /",
                LinuxVmConfig.AccelerationMode.KVM, "STOPPED"
        );
        assertFalse(WindowsFullSystemCommandBuilder.build(badKvm, null, null, null, false).isValid());

        // 5. JSON round-trip preserves Windows profile fields
        WindowsVmConfig roundTrip = WindowsVmConfig.fromJson(new JSONObject(srv22.toJson().toString()));
        assertEquals(srv22.vmId, roundTrip.vmId);
        assertEquals(srv22.windowsOsId, roundTrip.windowsOsId);
        assertEquals(srv22.nicModel, roundTrip.nicModel);
        assertEquals(srv22.emsSacRequested, roundTrip.emsSacRequested);
    }

    @Test
    public void testSerialAssessmentAndFullWorkflowIsolationAndVirtioPostInstallBoot() throws Exception {
        // Honest serial/EMS/SAC assessments (never fake Windows shell)
        assertEquals(WindowsSerialConsoleSupport.TerminalInstallStatus.TERMINAL_ONLY_INCOMPATIBLE,
                WindowsSerialConsoleSupport.assessTerminalCompatibility(WindowsOsCatalog.findById("windows-10")).installStatus);
        assertEquals(WindowsSerialConsoleSupport.TerminalInstallStatus.REQUIRES_EMS_SAC_OR_UNATTENDED,
                WindowsSerialConsoleSupport.assessTerminalCompatibility(WindowsOsCatalog.findById("windows-server-2022")).installStatus);
        assertFalse(WindowsSerialConsoleSupport.assessTerminalCompatibility(
                WindowsOsCatalog.findById("windows-server-2022")).defaultInstallerHasSerialConsole);

        boolean fakeShellRejected = false;
        try {
            WindowsSerialConsoleSupport.openRealSerialSession("vm-win", null, true);
        } catch (IllegalArgumentException ex) {
            fakeShellRejected = true;
        }
        assertTrue(fakeShellRejected);

        // Full workflow lifecycle isolated from Linux install_state.json
        File vmsRoot = tmp.newFolder("vms_root");
        File mediaRoot = tmp.newFolder("media_root");
        File libDir = tmp.newFolder("native_libs");
        assertTrue(new File(libDir, "libqemu-system-x86_64.so").createNewFile());

        File winIso = new File(mediaRoot, "win_server_2022.iso");
        try (RandomAccessFile raf = new RandomAccessFile(winIso, "rw")) {
            raf.setLength(0x9000L);
            raf.seek(0x8001L);
            raf.write("CD001".getBytes(StandardCharsets.US_ASCII));
        }
        File drvIso = tmp.newFile("virtio-win-drv.iso");
        try (FileOutputStream fos = new FileOutputStream(drvIso)) {
            fos.write("FAKE-VIRTIO-DRIVER-ISO".getBytes(StandardCharsets.UTF_8));
        }

        LocalMediaStore mediaStore = new LocalMediaStore(mediaRoot);
        LocalMediaManager localMgr = new LocalMediaManager(mediaStore);
        WindowsMediaManager winMedia = new WindowsMediaManager(localMgr);
        WindowsOsCatalog.WindowsCatalogEntry srv22 = WindowsOsCatalog.findById("windows-server-2022");
        WindowsMediaManager.MediaValidationResult reg = winMedia.registerUserProvidedIso(
                "srv22_iso", srv22, OsCatalogModels.CpuArch.X86_64, winIso, "", winIso.length());
        assertTrue(reg.valid);

        VmManager vmManager = new VmManager(vmsRoot);
        WindowsDiskManager diskMgr = new WindowsDiskManager();
        WindowsInstallWorkflowManager wf = new WindowsInstallWorkflowManager(vmManager, winMedia, diskMgr);

        // Configure Server 2022 with VIRTIO_BLK (allowed only when driver ISO attached during install)
        WindowsVmConfig cfg = new WindowsVmConfig(
                "vm-srv22-wf", "Srv22 Workflow", "windows-server-2022", "Server Core", "2022",
                OsCatalogModels.CpuArch.X86_64, "q35", "qemu64", 1, 2048,
                "", 1024L, "raw",
                LinuxVmConfig.StorageController.VIRTIO_BLK, "virtio-net-pci",
                LinuxVmConfig.FirmwareType.BIOS, "", "",
                LinuxVmConfig.BootOrder.DISK_ONLY, "", false,
                drvIso.getAbsolutePath(), true, true, true, false,
                "unix", true, true, false, "", false, "",
                LinuxVmConfig.AccelerationMode.TCG_SINGLE, "STOPPED"
        );
        WindowsInstallWorkflowManager.WindowsWorkflowSnapshot snap = wf.configureVm(cfg);
        assertEquals(WindowsInstallWorkflowManager.WindowsInstallState.VM_CONFIGURED, snap.state);

        File vmDir = vmManager.getInstanceById("vm-srv22-wf").getInstanceDir();
        assertTrue(new File(vmDir, WindowsInstallWorkflowManager.STATE_FILENAME).isFile());
        assertFalse("Must not collide with Linux install_state.json",
                new File(vmDir, "install_state.json").exists());

        QemuEngineProbe.EngineReport probe = QemuEngineProbe.probe(libDir, new File(libDir, "no_kvm"));
        QemuCommandBuilder.BuildResult installCmd = wf.prepareInstallerBoot(
                snap, "srv22_iso", drvIso, "", null, null,
                "ext4", 4L * 1024L * 1024L * 1024L, 4096L, false, probe);
        assertTrue("Errors: " + installCmd.errors, installCmd.isValid());
        assertTrue(localMgr.isInUse("srv22_iso"));

        WindowsInstallWorkflowManager.WindowsWorkflowSnapshot booting = wf.loadSnapshot(vmDir);
        assertNotNull(booting);
        assertEquals(WindowsInstallWorkflowManager.WindowsInstallState.INSTALLER_BOOTING, booting.state);

        // Must NOT falsely mark complete without clean exit + evidence
        assertEquals(WindowsInstallWorkflowManager.WindowsInstallState.INSTALLATION_IN_PROGRESS,
                wf.completeInstallationWithEvidence(booting, false, false).state);

        // Complete with evidence -> detaches both ISOs and releases lock
        WindowsInstallWorkflowManager.WindowsWorkflowSnapshot completed =
                wf.completeInstallationWithEvidence(booting, true, true);
        assertEquals(WindowsInstallWorkflowManager.WindowsInstallState.INSTALLATION_COMPLETED, completed.state);
        assertTrue(completed.installationVerifiedByEvidence);
        assertFalse(completed.config.installerIsoAttached);
        assertFalse(completed.config.driverIsoAttached);
        assertFalse(localMgr.isInUse("srv22_iso"));

        // Installed VirtIO Windows disk boots cleanly WITHOUT needing driver ISO reattached
        QemuCommandBuilder.BuildResult postInstallCmd =
                wf.prepareInstalledSystemBoot(completed, 4096L, false, probe);
        assertTrue("Errors: " + postInstallCmd.errors, postInstallCmd.isValid());
        assertFalse(postInstallCmd.args.stream().anyMatch(a -> a.contains("media=cdrom")));
        assertEquals(WindowsInstallWorkflowManager.WindowsInstallState.INSTALLED_SYSTEM_BOOTING,
                wf.loadSnapshot(vmDir).state);
    }
}
