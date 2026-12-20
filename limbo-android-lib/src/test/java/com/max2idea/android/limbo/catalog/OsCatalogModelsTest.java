/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import org.json.JSONException;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class OsCatalogModelsTest {

    private File locateBundledCatalog() {
        File direct = new File("src/main/assets/catalog/universal_os_catalog.json");
        if (direct.isFile()) {
            return direct;
        }
        return new File("limbo-android-lib/src/main/assets/catalog/universal_os_catalog.json");
    }

    @Test
    public void bundledCatalogParsesAndMeetsPolicyInvariants() throws Exception {
        File file = locateBundledCatalog();
        assertTrue("Bundled catalog asset must exist at " + file.getAbsolutePath(), file.isFile());

        OsCatalogModels.OsCatalogDocument doc;
        try (FileInputStream in = new FileInputStream(file)) {
            doc = OsCatalogLoader.loadFromStream(in);
        }

        assertEquals(OsCatalogModels.CURRENT_SCHEMA_VERSION, doc.schemaVersion);
        assertTrue(doc.entries.size() >= 30);

        Set<String> osIds = doc.getDistinctOsIds();
        List<String> requiredOsIds = Arrays.asList(
                "debian", "ubuntu", "kali", "arch", "fedora", "alpine", "opensuse",
                "manjaro", "gentoo", "void", "linuxmint", "popos", "rocky", "almalinux",
                "oraclelinux", "mxlinux", "elementary", "zorin", "slackware", "nixos",
                "windows7", "windows8", "windows81", "windows10", "windows11",
                "freebsd", "openbsd", "netbsd", "reactos", "haiku", "freedos",
                "android-x86", "blissos"
        );
        for (String req : requiredOsIds) {
            assertTrue("Missing required OS in catalog: " + req, osIds.contains(req));
        }

        for (OsCatalogModels.OsMediaEntry entry : doc.entries) {
            // No cloud ISO hosting anywhere in catalog metadata
            assertFalse("Forbidden cloud host in officialSourceDomain for " + entry.osId,
                    OfficialSourcePolicy.isForbiddenCloudHostingDomain(entry.officialSourceDomain));
            assertFalse("Forbidden cloud host in portal URL for " + entry.osId,
                    OfficialSourcePolicy.isForbiddenCloudHostingDomain(OfficialSourcePolicy.extractHost(entry.officialPortalUrl)));
            assertTrue("Portal URL must be HTTPS for " + entry.osId,
                    entry.officialPortalUrl.startsWith("https://"));
            // Honest status: Phase 1 must never fabricate installation verification or invented direct URLs
            assertFalse("installationVerified must stay false in Phase 1 for " + entry.osId,
                    entry.compatibility.installationVerified);
            assertEquals("Phase 1 catalog must not invent direct ISO URLs for " + entry.osId,
                    "", entry.downloadUrl);
            assertEquals("Phase 1 catalog must not invent checksums for " + entry.osId,
                    "", entry.sha256);
            if (entry.family == OsCatalogModels.OsFamily.WINDOWS) {
                assertTrue("Windows entries must be marked licenseRestricted", entry.licenseRestricted);
                assertEquals(OsCatalogModels.SourceVerificationStatus.LICENSE_RESTRICTED, entry.sourceVerification);
            }
        }
    }

    @Test
    public void roundTripJsonSerializationPreservesCompatibilityMatrix() throws Exception {
        String sample = "{"
                + "\"schemaVersion\":1,"
                + "\"catalogUpdatedAt\":\"2026-12-20T00:00:00Z\","
                + "\"entries\":[{"
                + "\"osId\":\"alpine\","
                + "\"displayName\":\"Alpine Linux\","
                + "\"family\":\"LINUX\","
                + "\"version\":\"3.20\","
                + "\"architecture\":\"ARM64\","
                + "\"mediaType\":\"INSTALLER_ISO\","
                + "\"officialSourceDomain\":\"alpinelinux.org\","
                + "\"officialPortalUrl\":\"https://alpinelinux.org/downloads/\","
                + "\"bootMode\":\"UEFI\","
                + "\"requirements\":{\"minRamMb\":256,\"minDiskMb\":2048,\"minCpuCores\":1},"
                + "\"sourceVerification\":\"VERIFIED_OFFICIAL\","
                + "\"mediaAvailability\":\"AVAILABLE_DIRECT\","
                + "\"compatibility\":{"
                + "\"mediaAvailable\":true,"
                + "\"architectureCompatible\":\"COMPATIBLE_UNTESTED\","
                + "\"qemuMachineCompatibility\":\"COMPATIBLE_UNTESTED\","
                + "\"firmwareCompatibility\":\"COMPATIBLE_UNTESTED\","
                + "\"installerBootCompatibility\":\"UNKNOWN\","
                + "\"installationVerified\":false,"
                + "\"recommendedMachine\":\"virt\""
                + "}"
                + "}]}";

        OsCatalogModels.OsCatalogDocument doc = OsCatalogModels.OsCatalogDocument.parse(sample);
        String reSerialized = doc.toJson().toString();
        OsCatalogModels.OsCatalogDocument reparsed = OsCatalogModels.OsCatalogDocument.parse(reSerialized);

        assertEquals(1, reparsed.entries.size());
        OsCatalogModels.OsMediaEntry e = reparsed.entries.get(0);
        assertEquals("alpine", e.osId);
        assertEquals("3.20", e.version);
        assertEquals(OsCatalogModels.CpuArch.ARM64, e.architecture);
        assertEquals(OsCatalogModels.MediaType.INSTALLER_ISO, e.mediaType);
        assertTrue(e.compatibility.mediaAvailable);
        assertFalse(e.compatibility.installationVerified);
        assertEquals("virt", e.compatibility.recommendedMachine);
    }

    @Test
    public void architectureMatchingIsStrictAndNeverSubstitutes() {
        assertTrue(OsCatalogModels.CpuArch.fromString("aarch64").matchesExactly(OsCatalogModels.CpuArch.ARM64));
        assertTrue(OsCatalogModels.CpuArch.fromString("amd64").matchesExactly(OsCatalogModels.CpuArch.X86_64));
        assertTrue(OsCatalogModels.CpuArch.fromString("i386").matchesExactly(OsCatalogModels.CpuArch.X86));
        assertFalse(OsCatalogModels.CpuArch.ARM64.matchesExactly(OsCatalogModels.CpuArch.X86_64));
        assertFalse(OsCatalogModels.CpuArch.X86.matchesExactly(OsCatalogModels.CpuArch.X86_64));
        assertFalse(OsCatalogModels.CpuArch.UNKNOWN.matchesExactly(OsCatalogModels.CpuArch.UNKNOWN));
    }

    @Test
    public void mediaTypeSeparatesRootfsArchiveFromBootableIso() {
        assertTrue(OsCatalogModels.MediaType.INSTALLER_ISO.isBootableInstallMedia());
        assertTrue(OsCatalogModels.MediaType.LIVE_ISO.isBootableInstallMedia());
        assertTrue(OsCatalogModels.MediaType.NETINSTALL_ISO.isBootableInstallMedia());
        assertTrue(OsCatalogModels.MediaType.PREINSTALLED_DISK_IMAGE.isBootableInstallMedia());
        assertFalse(OsCatalogModels.MediaType.ROOTFS_ARCHIVE_NOT_BOOTABLE.isBootableInstallMedia());
        assertEquals(OsCatalogModels.MediaType.ROOTFS_ARCHIVE_NOT_BOOTABLE,
                OsCatalogModels.MediaType.fromString("minirootfs-tarball"));
    }

    @Test
    public void invalidSchemaVersionIsRejected() {
        try {
            OsCatalogModels.OsCatalogDocument.parse("{\"schemaVersion\":99,\"entries\":[]}");
            fail("Expected JSONException for unsupported schemaVersion");
        } catch (JSONException expected) {
            assertNotNull(expected.getMessage());
        }
    }
}
