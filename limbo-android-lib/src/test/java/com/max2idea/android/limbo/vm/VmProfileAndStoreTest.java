/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class VmProfileAndStoreTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void jsonRoundTripPreservesFields() throws Exception {
        VmProfile p = new VmProfile();
        p.vmId = "alpine-arm64";
        p.name = "Alpine ARM64";
        p.architecture = "arm64";
        p.ramMB = 512;
        p.cpuCores = 2;
        p.headless = true;
        p.runtimeProfile = "alpine-micro-arm64";
        p.virtioRng = true;
        p.sharedFolderUri = "/data/user/0/share";
        p.sharedFolderReadOnly = true;
        p.hostForwarding = "tcp:2222:22";

        String json = p.toJson().toString();
        VmProfile decoded = VmProfile.fromJson(new org.json.JSONObject(json));

        assertEquals("alpine-arm64", decoded.vmId);
        assertEquals("Alpine ARM64", decoded.name);
        assertEquals("arm64", decoded.architecture);
        assertEquals(512, decoded.ramMB);
        assertEquals(2, decoded.cpuCores);
        assertTrue(decoded.headless);
        assertEquals("alpine-micro-arm64", decoded.runtimeProfile);
        assertTrue(decoded.virtioRng);
        assertTrue(decoded.sharedFolderReadOnly);
        assertEquals("tcp:2222:22", decoded.hostForwarding);
    }

    @Test
    public void validationRejectsInvalidRamAndUnsafePaths() {
        VmProfile p = new VmProfile();
        p.vmId = "bad-vm";
        p.name = "Bad VM";
        p.ramMB = 0;
        p.diskImages.add("../../etc/shadow");
        List<String> errors = p.validate();
        assertFalse(errors.isEmpty());
    }

    @Test
    public void storeAtomicSaveCreatesBackupAndLoads() throws Exception {
        File vmsDir = tempFolder.newFolder("vms");
        VmProfileStore store = new VmProfileStore(vmsDir);

        VmProfile p = new VmProfile();
        p.vmId = "test-vm";
        p.name = "Initial";
        p.ramMB = 256;
        store.save(p);

        p.name = "Updated";
        p.ramMB = 512;
        store.save(p);

        File backup = new File(new File(vmsDir, "test-vm"), "config.json.bak");
        assertTrue(backup.exists());

        VmProfile loaded = store.load("test-vm");
        assertNotNull(loaded);
        assertEquals("Updated", loaded.name);
        assertEquals(512, loaded.ramMB);
    }

    @Test
    public void zipExportAndImportRoundTrip() throws Exception {
        File vmsDir = tempFolder.newFolder("vms_export");
        VmProfileStore store = new VmProfileStore(vmsDir);

        VmProfile p = new VmProfile();
        p.vmId = "vm-one";
        p.name = "VM One";
        p.ramMB = 384;
        store.save(p);

        File zipFile = new File(tempFolder.getRoot(), "export.zip");
        store.exportAllToZip(zipFile);
        assertTrue(zipFile.exists());

        File importDir = tempFolder.newFolder("vms_import");
        VmProfileStore importStore = new VmProfileStore(importDir);
        List<VmProfile> importedList;
        try (FileInputStream fis = new FileInputStream(zipFile)) {
            importedList = importStore.importFromZip(fis);
        }
        assertEquals(1, importedList.size());
        VmProfile imported = importStore.load("vm-one");
        assertNotNull(imported);
        assertEquals("VM One", imported.name);
    }

    @Test
    public void zipImportRejectsZipSlipEntry() throws Exception {
        File badZip = new File(tempFolder.getRoot(), "evil.zip");
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(badZip))) {
            zos.putNextEntry(new ZipEntry("../escape/config.json"));
            zos.write("{\"vmId\":\"evil\"}".getBytes("UTF-8"));
            zos.closeEntry();
        }
        File importDir = tempFolder.newFolder("vms_safe");
        VmProfileStore importStore = new VmProfileStore(importDir);
        try (FileInputStream fis = new FileInputStream(badZip)) {
            importStore.importFromZip(fis);
            fail("Expected SecurityException on zip-slip entry");
        } catch (SecurityException expected) {
            // Expected
        }
    }
}
