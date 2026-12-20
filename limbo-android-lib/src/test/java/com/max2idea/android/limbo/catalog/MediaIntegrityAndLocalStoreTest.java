/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import com.max2idea.android.limbo.storage.StorageManager;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class MediaIntegrityAndLocalStoreTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private File writeBytes(String name, String text) throws Exception {
        File f = tempFolder.newFile(name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return f;
    }

    @Test
    public void checksumVerificationPassesOnMatchAndRejectsTamperedOrMissingHash() throws Exception {
        File sample = writeBytes("alpine-virt-arm64.iso", "limbo-test-iso-fixture");
        String expected256 = MediaIntegrityVerifier.computeFileDigest(sample, "SHA-256");
        String expected512 = MediaIntegrityVerifier.computeFileDigest(sample, "SHA-512");

        OsCatalogModels.SignatureInfo sig = new OsCatalogModels.SignatureInfo(
                "PGP", "https://alpinelinux.org/test.iso.asc", "ABCD1234", "");
        MediaIntegrityVerifier.ChecksumVerificationResult ok =
                MediaIntegrityVerifier.verifyFileChecksums(sample, expected256, expected512, sig);
        assertTrue(ok.verified);
        assertEquals(MediaIntegrityVerifier.SignatureVerificationState.METADATA_PRESENT_NOT_VERIFIED,
                ok.signatureState);

        // Wrong checksum rejected
        String wrong256 = "0000000000000000000000000000000000000000000000000000000000000000";
        MediaIntegrityVerifier.ChecksumVerificationResult bad =
                MediaIntegrityVerifier.verifyFileChecksums(sample, wrong256, "", null);
        assertFalse(bad.verified);

        // Missing checksum metadata refused
        MediaIntegrityVerifier.ChecksumVerificationResult noHash =
                MediaIntegrityVerifier.verifyFileChecksums(sample, "", "", null);
        assertFalse(noHash.verified);
    }

    @Test
    public void parseChecksumManifestHandlesGnuBsdAndSanitizesTraversal() {
        String h256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        String manifest = ""
                + "# Official checksums\n"
                + h256 + "  debian-12.9-arm64-netinst.iso\n"
                + "SHA256 (../../evil/FreeBSD-arm64.iso) = " + h256 + "\n"
                + h256 + " *ubuntu-arm64.iso\n";

        Map<String, String> parsed = MediaIntegrityVerifier.parseChecksumManifest(manifest);
        assertEquals(h256, parsed.get("debian-12.9-arm64-netinst.iso"));
        assertEquals(h256, parsed.get("FreeBSD-arm64.iso"));
        assertEquals(h256, parsed.get("ubuntu-arm64.iso"));
        assertFalse(parsed.containsKey("../../evil/FreeBSD-arm64.iso"));
    }

    @Test
    public void filenameFilterRejectsExecutablesAndTraversal() {
        assertTrue(MediaIntegrityVerifier.isAllowedMediaFilename("debian-12-arm64.iso"));
        assertTrue(MediaIntegrityVerifier.isAllowedMediaFilename("alpine.img.xz"));
        assertFalse(MediaIntegrityVerifier.isAllowedMediaFilename("installer.apk"));
        assertFalse(MediaIntegrityVerifier.isAllowedMediaFilename("payload.so"));
        assertFalse(MediaIntegrityVerifier.isAllowedMediaFilename("run.sh"));

        try {
            OfficialSourcePolicy.sanitizeMediaFilename("evil\0.iso");
            fail("Expected SecurityException for null byte");
        } catch (SecurityException expected) {
            // Expected
        }
        assertEquals("safe.iso", OfficialSourcePolicy.sanitizeMediaFilename("../../dir/safe.iso"));
    }

    @Test
    public void localMediaStoreEnforcesVerificationReuseDuplicateAndSafPersistence() throws Exception {
        File mediaRoot = tempFolder.newFolder("os_media");
        LocalMediaStore store = new LocalMediaStore(mediaRoot);

        File iso = new File(mediaRoot, "alpine-virt-3.20-aarch64.iso");
        try (FileOutputStream out = new FileOutputStream(iso)) {
            out.write("verified-fixture-bytes".getBytes(StandardCharsets.UTF_8));
        }
        String sha256 = MediaIntegrityVerifier.computeFileDigest(iso, "SHA-256");

        // Attempt to construct VERIFIED_READY without a valid checksum -> downgraded safely
        LocalMediaStore.LocalMediaRecord unverifiedAttempt = new LocalMediaStore.LocalMediaRecord(
                "rec-1", "alpine", "3.20", OsCatalogModels.CpuArch.ARM64,
                OsCatalogModels.MediaType.INSTALLER_ISO, iso.getName(),
                LocalMediaStore.StorageType.APP_PRIVATE_FILE, iso.getAbsolutePath(), "", "",
                iso.length(), iso.length(), true, "\"etag1\"", "",
                "https://dl-cdn.alpinelinux.org/alpine-virt-3.20-aarch64.iso",
                sha256, "", "", LocalMediaStore.DownloadState.VERIFIED_READY,
                MediaIntegrityVerifier.SignatureVerificationState.NOT_AVAILABLE, 100L
        );
        assertEquals(LocalMediaStore.DownloadState.DOWNLOADED_UNVERIFIED, unverifiedAttempt.state);
        assertFalse(unverifiedAttempt.isReadyForInstall());

        store.putRecord(unverifiedAttempt);
        assertNull(store.findReusableVerifiedMedia("alpine", "3.20",
                OsCatalogModels.CpuArch.ARM64, OsCatalogModels.MediaType.INSTALLER_ISO, sha256));

        // Now verify genuinely against SHA-256
        MediaIntegrityVerifier.ChecksumVerificationResult res =
                store.verifyAndCommitFile("rec-1", iso, sha256, "", null);
        assertTrue(res.verified);

        // Register a SAF document URI without copying
        store.registerSafDocumentReference("rec-saf", "ubuntu", "24.04",
                OsCatalogModels.CpuArch.ARM64, OsCatalogModels.MediaType.INSTALLER_ISO,
                "ubuntu-24.04-arm64.iso", "content://com.android.externalstorage.documents/tree/sdcard/ubuntu.iso",
                2048L, "");

        store.save();

        // Reload from disk and verify reuse + duplicate detection + SAF persistence
        LocalMediaStore reloaded = new LocalMediaStore(mediaRoot);
        reloaded.load();

        LocalMediaStore.LocalMediaRecord reusable = reloaded.findReusableVerifiedMedia(
                "alpine", "3.20", OsCatalogModels.CpuArch.ARM64,
                OsCatalogModels.MediaType.INSTALLER_ISO, sha256);
        assertNotNull(reusable);
        assertTrue(reusable.isReadyForInstall());

        // Never reuse for incompatible architecture
        assertNull(reloaded.findReusableVerifiedMedia(
                "alpine", "3.20", OsCatalogModels.CpuArch.X86_64,
                OsCatalogModels.MediaType.INSTALLER_ISO, sha256));

        // Duplicate detection by checksum
        assertNotNull(reloaded.findDuplicateByChecksum(sha256));

        // SAF reference preserved cleanly without forcing copy
        LocalMediaStore.LocalMediaRecord safRec = reloaded.getRecord("rec-saf");
        assertNotNull(safRec);
        assertEquals(LocalMediaStore.StorageType.SAF_DOCUMENT_URI, safRec.storageType);
        assertEquals(LocalMediaStore.DownloadState.DOWNLOADED_UNVERIFIED, safRec.state);
        assertFalse(safRec.isReadyForInstall());

        // FAT32 4 GiB - 1 boundary delegated cleanly to StorageManager
        assertFalse(reloaded.checkStorageFit(StorageManager.FAT32_MAX_FILE_SIZE + 1L, "vfat", 10_000_000_000L).ok);
        assertTrue(reloaded.checkStorageFit(StorageManager.FAT32_MAX_FILE_SIZE + 1L, "exfat", 10_000_000_000L).ok);
    }
}
