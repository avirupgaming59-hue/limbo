/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.windows;

import com.max2idea.android.limbo.catalog.LocalMediaManager;
import com.max2idea.android.limbo.catalog.LocalMediaStore;
import com.max2idea.android.limbo.catalog.MediaIntegrityVerifier;
import com.max2idea.android.limbo.catalog.OsCatalogModels;
import com.max2idea.android.limbo.linux.LinuxVmConfig;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 4 unit tests for WindowsOsCatalog, WindowsMediaManager, and WindowsDriverManager.
 */
public class WindowsCatalogMediaAndDriverTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testCatalogCoversAllRequiredFamiliesWithHonestFlagsAndNoFakeUrls() {
        List<String> requiredIds = Arrays.asList(
                // Client (7)
                "windows-11", "windows-10", "windows-8.1", "windows-8",
                "windows-7", "windows-vista", "windows-xp",
                // Server (8)
                "windows-server-2025", "windows-server-2022", "windows-server-2019",
                "windows-server-2016", "windows-server-2012-r2", "windows-server-2012",
                "windows-server-2008-r2", "windows-server-2008"
        );
        for (String id : requiredIds) {
            WindowsOsCatalog.WindowsCatalogEntry e = WindowsOsCatalog.findById(id);
            assertNotNull("Missing catalog entry: " + id, e);
            assertFalse("Must not claim verified installer boot: " + id, e.installerBootVerified);
            assertFalse("Must not claim verified install: " + id, e.installationVerified);
            assertFalse("Must not claim verified installed boot: " + id, e.installedBootVerified);
            assertFalse("Must not claim physical device verification: " + id, e.deviceVerified);
            // Universal catalog conversion must never invent direct download URLs
            for (OsCatalogModels.CpuArch arch : e.supportedArchitectures) {
                OsCatalogModels.OsMediaEntry media = e.toOsMediaEntry(arch);
                assertEquals("", media.downloadUrl);
                assertFalse(media.compatibility.installationVerified);
            }
        }
        assertNotNull(WindowsOsCatalog.findById("windows-pe"));

        // Windows 11 supports ARM64 and x86-64 only (never x86 32-bit)
        WindowsOsCatalog.WindowsCatalogEntry win11 = WindowsOsCatalog.findById("windows-11");
        assertTrue(win11.supportsArch(OsCatalogModels.CpuArch.ARM64));
        assertTrue(win11.supportsArch(OsCatalogModels.CpuArch.X86_64));
        assertFalse(win11.supportsArch(OsCatalogModels.CpuArch.X86));
        assertEquals(WindowsOsCatalog.FirmwareRequirement.UEFI_ONLY, win11.firmwareRequirement);
        assertFalse(win11.isTerminalOnlyCompatible());

        // Windows XP is BIOS-only and IDE-only
        WindowsOsCatalog.WindowsCatalogEntry xp = WindowsOsCatalog.findById("windows-xp");
        assertEquals(WindowsOsCatalog.FirmwareRequirement.BIOS_ONLY, xp.firmwareRequirement);
        assertFalse(xp.firmwareRequirement.allows(LinuxVmConfig.FirmwareType.UEFI_OVMF));
        assertFalse(xp.isTerminalOnlyCompatible());
        assertEquals(LinuxVmConfig.StorageController.IDE, xp.defaultStorageController);

        // Windows Server 2022 supports EMS/SAC after config (never claims default setup has SAC)
        WindowsOsCatalog.WindowsCatalogEntry srv22 = WindowsOsCatalog.findById("windows-server-2022");
        assertEquals(WindowsOsCatalog.ConsoleCompatibility.EMS_SAC_REQUIRES_CONFIG, srv22.consoleCompatibility);
        assertTrue(srv22.isTerminalOnlyCompatible());
    }

    @Test
    public void testOfficialSourcePolicyAndIso9660ValidationAndReuse() throws Exception {
        File mediaRoot = tmp.newFolder("win_media");
        LocalMediaStore store = new LocalMediaStore(mediaRoot);
        LocalMediaManager localMgr = new LocalMediaManager(store);
        WindowsMediaManager winMedia = new WindowsMediaManager(localMgr);

        // Official Microsoft & Fedora People URLs accepted; unofficial/cloud/HTTP rejected
        assertTrue(winMedia.validateOfficialWindowsUrl("https://www.microsoft.com/software-download/windows11").valid);
        assertFalse(winMedia.validateOfficialWindowsUrl("http://www.microsoft.com/software-download/windows11").valid);
        assertFalse(winMedia.validateOfficialWindowsUrl("https://evil-mirror.example.com/win11.iso").valid);
        assertFalse(winMedia.validateOfficialWindowsUrl("https://bucket.blob.core.windows.net/win11.iso").valid);
        assertTrue(winMedia.validateOfficialVirtioDriverUrl("https://fedorapeople.org/groups/virt/virtio-win/direct-downloads/virtio-win.iso").valid);
        assertFalse(winMedia.validateOfficialVirtioDriverUrl("https://random-host.example.com/virtio-win.iso").valid);

        // Create a real ISO-9660 header fixture (>= 34 KiB with "CD001" at 0x8001)
        File validIso = new File(mediaRoot, "win_server_2022_x64.iso");
        try (RandomAccessFile raf = new RandomAccessFile(validIso, "rw")) {
            raf.setLength(0x9000L);
            raf.seek(0x8001L);
            raf.write("CD001".getBytes(StandardCharsets.US_ASCII));
        }
        String realSha = MediaIntegrityVerifier.computeFileDigest(validIso, "SHA-256");

        WindowsOsCatalog.WindowsCatalogEntry srv22 = WindowsOsCatalog.findById("windows-server-2022");
        WindowsMediaManager.MediaValidationResult ok = winMedia.registerUserProvidedIso(
                "srv22_x64", srv22, OsCatalogModels.CpuArch.X86_64, validIso, realSha, validIso.length());
        assertTrue(ok.message, ok.valid);
        assertEquals(WindowsMediaManager.IsoContainerFormat.ISO_9660, ok.containerFormat);
        assertNotNull(winMedia.findReusableWindowsIso("windows-server-2022", "2022",
                OsCatalogModels.CpuArch.X86_64, realSha, true));

        // Duplicate registration reuses existing record
        WindowsMediaManager.MediaValidationResult dup = winMedia.registerUserProvidedIso(
                "srv22_x64_dup", srv22, OsCatalogModels.CpuArch.X86_64, validIso, realSha, validIso.length());
        assertTrue(dup.valid);
        assertEquals("srv22_x64", dup.record.recordId);

        // SHA-256 mismatch rejected
        String wrongSha = "0000000000000000000000000000000000000000000000000000000000000000";
        WindowsMediaManager.MediaValidationResult badHash = winMedia.registerUserProvidedIso(
                "srv22_bad", srv22, OsCatalogModels.CpuArch.X86_64, validIso, wrongSha, validIso.length());
        assertFalse(badHash.valid);

        // Corrupted >= 34 KiB ISO (missing CD001/BEA01) rejected
        File corruptIso = new File(mediaRoot, "corrupt.iso");
        try (RandomAccessFile raf = new RandomAccessFile(corruptIso, "rw")) {
            raf.setLength(0x9000L);
            raf.seek(0x8001L);
            raf.write("BAD!!".getBytes(StandardCharsets.US_ASCII));
        }
        assertFalse(winMedia.registerUserProvidedIso(
                "srv22_corrupt", srv22, OsCatalogModels.CpuArch.X86_64, corruptIso, "", -1L).valid);

        // Architecture mismatch blocked before VM attach
        assertFalse(winMedia.validateMediaReadyForAttach("srv22_x64", srv22, OsCatalogModels.CpuArch.ARM64).valid);
    }

    @Test
    public void testDriverRequirementsAndLegacyFallbacks() throws Exception {
        WindowsOsCatalog.WindowsCatalogEntry win11 = WindowsOsCatalog.findById("windows-11");
        WindowsOsCatalog.WindowsCatalogEntry xp = WindowsOsCatalog.findById("windows-xp");

        // VirtIO storage MUST NOT be accepted without driver ISO attached
        WindowsDriverManager.DriverCheckResult noDrv = WindowsDriverManager.validateStorageController(
                win11, OsCatalogModels.CpuArch.X86_64, LinuxVmConfig.StorageController.VIRTIO_BLK, false);
        assertFalse(noDrv.compatible);
        assertTrue(noDrv.driverIsoRequired);
        assertEquals(LinuxVmConfig.StorageController.SATA_AHCI, noDrv.recommendedFallback);

        // VirtIO storage accepted when driver ISO IS attached
        assertTrue(WindowsDriverManager.validateStorageController(
                win11, OsCatalogModels.CpuArch.X86_64, LinuxVmConfig.StorageController.VIRTIO_BLK, true).compatible);

        // XP rejects SATA/AHCI and VirtIO, recommends IDE + rtl8139
        assertFalse(WindowsDriverManager.validateStorageController(
                xp, OsCatalogModels.CpuArch.X86_64, LinuxVmConfig.StorageController.SATA_AHCI, false).compatible);
        assertEquals(LinuxVmConfig.StorageController.IDE,
                WindowsDriverManager.recommendFallbackController(xp, OsCatalogModels.CpuArch.X86_64));
        assertEquals("rtl8139",
                WindowsDriverManager.recommendSafeNicModel(xp, OsCatalogModels.CpuArch.X86_64, false));

        // ARM64 rejects IDE
        assertFalse(WindowsDriverManager.validateStorageController(
                win11, OsCatalogModels.CpuArch.ARM64, LinuxVmConfig.StorageController.IDE, false).compatible);

        // Driver ISO validation checks non-empty & valid header
        File goodDriverIso = tmp.newFile("virtio-win.iso");
        try (FileOutputStream fos = new FileOutputStream(goodDriverIso)) {
            fos.write("FIXTURE-VIRTIO-ISO".getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(WindowsDriverManager.validateDriverIsoFile(goodDriverIso, "").compatible);
        File emptyIso = tmp.newFile("empty-drv.iso");
        assertFalse(WindowsDriverManager.validateDriverIsoFile(emptyIso, "").compatible);
    }
}
