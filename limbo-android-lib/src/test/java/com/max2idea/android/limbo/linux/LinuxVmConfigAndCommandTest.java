/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.qemu.QemuCommandBuilder;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 3 unit tests for ARM64 & x86-64 Linux VM configuration, firmware validation,
 * full-system QEMU command building, engine probing, and distro compatibility registry.
 */
public class LinuxVmConfigAndCommandTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File dummyFile(String name, int bytes) throws Exception {
        File f = tmp.newFile(name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(new byte[bytes]);
        }
        return f;
    }

    @Test
    public void testArm64InstallerAndInstalledSystemCommands() throws Exception {
        File disk = dummyFile("vm_arm64_root.qcow2", 64);
        File iso = dummyFile("alpine-virt-3.25.1-aarch64.iso", 64);
        File code = dummyFile("AAVMF_CODE.fd", 128);
        File vars = dummyFile("vm_arm64_vars.fd", 128);

        LinuxVmConfig installerCfg = new LinuxVmConfig(
                "vm-arm64-alpine", "Alpine ARM64", "alpine", "3.25.1",
                OsCatalogModels.CpuArch.ARM64, "virt", "cortex-a53", 2, 512,
                disk.getAbsolutePath(), 4096L, "qcow2",
                LinuxVmConfig.StorageController.VIRTIO_BLK,
                LinuxVmConfig.FirmwareType.UEFI_AAVMF,
                code.getAbsolutePath(), vars.getAbsolutePath(),
                LinuxVmConfig.BootOrder.ISO_FIRST,
                iso.getAbsolutePath(), true,
                "unix", true, false, "tcp:2222:22", false, "",
                LinuxVmConfig.AccelerationMode.TCG_MULTI
        );

        QemuCommandBuilder.BuildResult installCmd = LinuxFullSystemCommandBuilder.build(
                installerCfg, "/lib/libqemu-system-aarch64.so",
                "/tmp/qmp.sock", "/tmp/serial.sock", false);
        assertTrue("Errors: " + installCmd.errors, installCmd.isValid());
        List<String> args = installCmd.args;
        assertEquals("/lib/libqemu-system-aarch64.so", args.get(0));
        assertTrue(args.contains("virt"));
        assertTrue(args.contains("cortex-a53"));
        assertTrue(args.contains("none"));
        assertTrue(args.contains("-nographic"));
        assertTrue(args.stream().anyMatch(a -> a.contains("if=pflash,format=raw,readonly=on,file=" + code.getAbsolutePath())));
        assertTrue(args.stream().anyMatch(a -> a.contains("if=pflash,format=raw,file=" + vars.getAbsolutePath())));
        assertTrue(args.stream().anyMatch(a -> a.contains("media=cdrom,readonly=on,file=" + iso.getAbsolutePath())));
        assertTrue(args.stream().anyMatch(a -> a.contains("scsi-cd,bus=scsi0.0,drive=cd0,bootindex=1")));
        assertTrue(args.stream().anyMatch(a -> a.contains("virtio-blk-device,drive=osdisk0,bootindex=2")));
        assertTrue(args.stream().anyMatch(a -> a.contains("hostfwd=tcp:127.0.0.1:2222-:22")));
        assertEquals("tcg,thread=multi", args.get(args.size() - 1));

        // Detached ISO for installed-system boot
        LinuxVmConfig installedCfg = installerCfg.withAttachedIso("", false, LinuxVmConfig.BootOrder.DISK_ONLY);
        QemuCommandBuilder.BuildResult bootCmd = LinuxFullSystemCommandBuilder.build(
                installedCfg, "/lib/libqemu-system-aarch64.so",
                "/tmp/qmp.sock", "/tmp/serial.sock", false);
        assertTrue(bootCmd.isValid());
        assertFalse(bootCmd.args.stream().anyMatch(a -> a.contains("media=cdrom")));
        assertTrue(bootCmd.args.stream().anyMatch(a -> a.contains("virtio-blk-device,drive=osdisk0,bootindex=1")));
    }

    @Test
    public void testX86_64BiosAndOvmfAndNetworkIsolation() throws Exception {
        File disk = dummyFile("vm_x64_root.raw", 64);
        File iso = dummyFile("debian-amd64-netinst.iso", 64);
        File ovmfCode = dummyFile("OVMF_CODE.fd", 128);
        File ovmfVars = dummyFile("OVMF_VARS.fd", 128);

        // x86-64 BIOS + isolated network
        LinuxVmConfig biosCfg = new LinuxVmConfig(
                "vm-x64-deb", "Debian x64", "debian", "13",
                OsCatalogModels.CpuArch.X86_64, "pc", "qemu64", 1, 512,
                disk.getAbsolutePath(), 8192L, "raw",
                LinuxVmConfig.StorageController.IDE,
                LinuxVmConfig.FirmwareType.BIOS, "", "",
                LinuxVmConfig.BootOrder.ISO_FIRST,
                iso.getAbsolutePath(), true,
                "unix", true, true, "tcp:2222:22", false, "",
                LinuxVmConfig.AccelerationMode.TCG_SINGLE
        );
        QemuCommandBuilder.BuildResult biosCmd = LinuxFullSystemCommandBuilder.build(
                biosCfg, "/lib/libqemu-system-x86_64.so", "/tmp/qmp.sock", "/tmp/serial.sock", false);
        assertTrue("Errors: " + biosCmd.errors, biosCmd.isValid());
        assertTrue(biosCmd.args.stream().anyMatch(a -> a.contains("restrict=on")));
        assertFalse(biosCmd.args.stream().anyMatch(a -> a.contains("hostfwd=")));
        assertTrue(biosCmd.args.contains("order=d,menu=on"));
        assertTrue(biosCmd.warnings.stream().anyMatch(w -> w.toLowerCase().contains("tcg")));

        // x86-64 OVMF UEFI + q35 + virtio-scsi
        LinuxVmConfig uefiCfg = new LinuxVmConfig(
                "vm-x64-ovmf", "Debian x64 UEFI", "debian", "13",
                OsCatalogModels.CpuArch.X86_64, "q35", "qemu64", 1, 512,
                disk.getAbsolutePath(), 8192L, "raw",
                LinuxVmConfig.StorageController.VIRTIO_SCSI,
                LinuxVmConfig.FirmwareType.UEFI_OVMF,
                ovmfCode.getAbsolutePath(), ovmfVars.getAbsolutePath(),
                LinuxVmConfig.BootOrder.DISK_ONLY, "", false,
                "unix", true, false, "", false, "",
                LinuxVmConfig.AccelerationMode.TCG_SINGLE
        );
        QemuCommandBuilder.BuildResult uefiCmd = LinuxFullSystemCommandBuilder.build(
                uefiCfg, "/lib/libqemu-system-x86_64.so", "/tmp/qmp.sock", "/tmp/serial.sock", false);
        assertTrue(uefiCmd.isValid());
        assertTrue(uefiCmd.args.stream().anyMatch(a -> a.contains("virtio-scsi-pci,id=scsi0")));
        assertTrue(uefiCmd.args.stream().anyMatch(a -> a.contains("OVMF_CODE.fd")));
    }

    @Test
    public void testRejectsIncompatibleFirmwareKvmAndUnsafeArgs() throws Exception {
        File disk = dummyFile("root.qcow2", 32);
        File ovmf = dummyFile("OVMF_CODE.fd", 64);

        // ARM64 with x86 OVMF must be rejected
        LinuxVmConfig badFw = new LinuxVmConfig(
                "vm-bad-fw", "Bad FW", "debian", "13",
                OsCatalogModels.CpuArch.ARM64, "virt", "cortex-a53", 1, 512,
                disk.getAbsolutePath(), 2048L, "qcow2",
                LinuxVmConfig.StorageController.VIRTIO_BLK,
                LinuxVmConfig.FirmwareType.UEFI_OVMF,
                ovmf.getAbsolutePath(), "",
                LinuxVmConfig.BootOrder.DISK_ONLY, "", false,
                "unix", true, false, "", false, "",
                LinuxVmConfig.AccelerationMode.TCG_SINGLE
        );
        assertFalse(badFw.validate(false).isEmpty());
        assertFalse(FirmwareManager.validate(badFw).valid);

        // KVM without /dev/kvm must be rejected
        LinuxVmConfig badKvm = new LinuxVmConfig(
                "vm-bad-kvm", "Bad KVM", "alpine", "3.25",
                OsCatalogModels.CpuArch.ARM64, "virt", "cortex-a53", 1, 256,
                disk.getAbsolutePath(), 2048L, "qcow2",
                LinuxVmConfig.StorageController.VIRTIO_BLK,
                LinuxVmConfig.FirmwareType.UEFI_AAVMF,
                dummyFile("AAVMF_CODE.fd", 64).getAbsolutePath(), "",
                LinuxVmConfig.BootOrder.DISK_ONLY, "", false,
                "unix", true, false, "", false, "-enable-kvm; /bin/sh",
                LinuxVmConfig.AccelerationMode.KVM
        );
        assertFalse(badKvm.validate(false).isEmpty());

        // Injection extra args rejected by command builder
        LinuxVmConfig badArgs = new LinuxVmConfig(
                "vm-bad-args", "Bad Args", "alpine", "3.25",
                OsCatalogModels.CpuArch.ARM64, "virt", "cortex-a53", 1, 256,
                disk.getAbsolutePath(), 2048L, "qcow2",
                LinuxVmConfig.StorageController.VIRTIO_BLK,
                LinuxVmConfig.FirmwareType.UEFI_AAVMF,
                dummyFile("AAVMF_CODE2.fd", 64).getAbsolutePath(), "",
                LinuxVmConfig.BootOrder.DISK_ONLY, "", false,
                "unix", true, false, "", false, "-device foo;rm -rf /",
                LinuxVmConfig.AccelerationMode.TCG_SINGLE
        );
        assertFalse(LinuxFullSystemCommandBuilder.build(badArgs, null, null, null, false).isValid());
    }

    @Test
    public void testEngineProbeHonestyAndDistroRegistry14Entries() throws Exception {
        File emptyLibDir = tmp.newFolder("emptyLibs");
        File missingKvm = new File(emptyLibDir, "no_kvm_here");
        QemuEngineProbe.EngineReport report = QemuEngineProbe.probe(emptyLibDir, missingKvm);
        assertFalse(report.aarch64EmulatorPresent);
        assertFalse(report.x86_64EmulatorPresent);
        assertFalse(report.kvmAccessibleReadWrite);
        assertEquals(LinuxVmConfig.AccelerationMode.TCG_SINGLE, report.selectSafeAcceleration(false));

        // Add fake libqemu-system-aarch64.so to verify detection
        File fakeArm = new File(emptyLibDir, "libqemu-system-aarch64.so");
        assertTrue(fakeArm.createNewFile());
        QemuEngineProbe.EngineReport report2 = QemuEngineProbe.probe(emptyLibDir, missingKvm);
        assertTrue(report2.isEmulatorAvailable(OsCatalogModels.CpuArch.ARM64));
        assertFalse(report2.isEmulatorAvailable(OsCatalogModels.CpuArch.X86_64));

        // Registry must contain all 14 required distros and NONE falsely marked verified
        List<LinuxDistroCompatibilityRegistry.DistroEntry> all = LinuxDistroCompatibilityRegistry.getAll();
        assertEquals(14, all.size());
        String[] required = {
                "debian", "ubuntu", "kali", "arch", "fedora", "alpine", "opensuse",
                "manjaro", "gentoo", "void", "linuxmint", "rocky", "almalinux", "nixos"
        };
        for (String id : required) {
            LinuxDistroCompatibilityRegistry.DistroEntry entry = LinuxDistroCompatibilityRegistry.get(id);
            assertNotNull("Missing distro in registry: " + id, entry);
            assertFalse("Must not falsely mark unverified distro as installed: " + id, entry.installationVerified);
            assertFalse("Must not falsely mark unverified distro boot: " + id, entry.installedBootVerified);
        }
        assertFalse(LinuxDistroCompatibilityRegistry.get("arch").supportsArch(OsCatalogModels.CpuArch.ARM64));
        assertTrue(LinuxDistroCompatibilityRegistry.get("arch").supportsArch(OsCatalogModels.CpuArch.X86_64));
    }
}
