/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OfficialSourceAndResolverTest {

    private static final String FAKE_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private OsCatalogModels.OsMediaEntry makeEntry(String osId,
                                                   String version,
                                                   OsCatalogModels.CpuArch arch,
                                                   OsCatalogModels.MediaType mediaType,
                                                   String url,
                                                   String domain,
                                                   OsCatalogModels.SourceVerificationStatus srcStatus,
                                                   OsCatalogModels.MediaAvailabilityStatus avail,
                                                   boolean licenseRestricted) {
        return new OsCatalogModels.OsMediaEntry(
                osId, osId, OsCatalogModels.OsFamily.LINUX, version, "stable",
                arch, mediaType, url, domain, "https://" + domain + "/",
                Collections.emptyList(), "test-installer.iso", 1024L,
                FAKE_SHA256, "", null, OsCatalogModels.BootMode.UEFI,
                new OsCatalogModels.ResourceRequirements(512, 4096, 1),
                "2026-01-01", false, srcStatus, avail,
                null, licenseRestricted, ""
        );
    }

    @Test
    public void officialSourcePolicyEnforcesHttpsAndBlocksSpoofingAndCloudHosts() {
        Set<String> allowed = new HashSet<>();
        allowed.add("debian.org");

        assertTrue(OfficialSourcePolicy.validateOfficialUrl(
                "https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/debian.iso", allowed).valid);

        // Reject plain HTTP
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "http://cdimage.debian.org/debian.iso", allowed).valid);

        // Reject spoofed subdomains & suffixes
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://evil-debian.org/debian.iso", allowed).valid);
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://cdimage.debian.org.evil.com/debian.iso", allowed).valid);

        // Reject userinfo & non-standard port
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://user:pass@cdimage.debian.org/debian.iso", allowed).valid);
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://cdimage.debian.org:8443/debian.iso", allowed).valid);

        // Reject loopback / SSRF / private IPs
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://127.0.0.1/debian.iso", Collections.singleton("127.0.0.1")).valid);
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://169.254.169.254/latest/meta-data", Collections.singleton("169.254.169.254")).valid);
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://192.168.1.10/debian.iso", Collections.singleton("192.168.1.10")).valid);

        // Reject centralized cloud object storage hosts even if mistakenly allowlisted
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://bucket.r2.cloudflarestorage.com/debian.iso",
                Collections.singleton("r2.cloudflarestorage.com")).valid);
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://mybucket.s3.amazonaws.com/debian.iso",
                Collections.singleton("amazonaws.com")).valid);
        assertFalse(OfficialSourcePolicy.validateOfficialUrl(
                "https://firebasestorage.googleapis.com/v0/b/x/o/debian.iso",
                Collections.singleton("firebasestorage.googleapis.com")).valid);
    }

    @Test
    public void redirectValidationBlocksDowngradeForeignHostAndExcessHops() {
        Set<String> allowed = new HashSet<>();
        allowed.add("debian.org");

        // Relative official redirect succeeds
        OfficialSourcePolicy.ValidationResult okRel = OfficialSourcePolicy.validateRedirect(
                "https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/",
                "debian-arm64-netinst.iso", allowed, 0, 5);
        assertTrue(okRel.valid);
        assertEquals("https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/debian-arm64-netinst.iso",
                okRel.normalizedUrl);

        // HTTPS -> HTTP downgrade rejected
        assertFalse(OfficialSourcePolicy.validateRedirect(
                "https://cdimage.debian.org/a", "http://cdimage.debian.org/b", allowed, 0, 5).valid);

        // Redirect to untrusted third-party host rejected
        assertFalse(OfficialSourcePolicy.validateRedirect(
                "https://cdimage.debian.org/a", "https://attacker.example/debian.iso", allowed, 0, 5).valid);

        // Exceeding max hops rejected
        assertFalse(OfficialSourcePolicy.validateRedirect(
                "https://cdimage.debian.org/a", "https://cdimage.debian.org/b", allowed, 5, 5).valid);
    }

    @Test
    public void resolverResolvesMockOfficialRedirectChainAndRejectsUnsafeTargets() {
        OsCatalogModels.OsMediaEntry good = makeEntry(
                "debian", "12.9", OsCatalogModels.CpuArch.ARM64,
                OsCatalogModels.MediaType.NETINSTALL_ISO,
                "https://cdimage.debian.org/start/debian.iso",
                "debian.org",
                OsCatalogModels.SourceVerificationStatus.VERIFIED_OFFICIAL,
                OsCatalogModels.MediaAvailabilityStatus.AVAILABLE_DIRECT,
                false
        );
        OsCatalogModels.OsMediaEntry rootfsOnly = makeEntry(
                "alpine", "3.20", OsCatalogModels.CpuArch.ARM64,
                OsCatalogModels.MediaType.ROOTFS_ARCHIVE_NOT_BOOTABLE,
                "https://dl-cdn.alpinelinux.org/alpine-minirootfs.tar.gz",
                "alpinelinux.org",
                OsCatalogModels.SourceVerificationStatus.VERIFIED_OFFICIAL,
                OsCatalogModels.MediaAvailabilityStatus.AVAILABLE_DIRECT,
                false
        );
        OsCatalogModels.OsMediaEntry win = makeEntry(
                "windows11", "24h2", OsCatalogModels.CpuArch.ARM64,
                OsCatalogModels.MediaType.INSTALLER_ISO,
                "", "microsoft.com",
                OsCatalogModels.SourceVerificationStatus.LICENSE_RESTRICTED,
                OsCatalogModels.MediaAvailabilityStatus.PORTAL_ONLY_MANUAL,
                true
        );

        OsCatalogModels.OsCatalogDocument doc = new OsCatalogModels.OsCatalogDocument(
                1, "2026-12-20", "", java.util.Arrays.asList(good, rootfsOnly, win));

        Map<String, OfficialSourceResolver.FetchResponse> responses = new HashMap<>();
        responses.put("https://cdimage.debian.org/start/debian.iso",
                new OfficialSourceResolver.FetchResponse(302, "https://gemmei.ftp.acc.umu.se/debian.iso", "", null));

        // 1. Unsafe redirect target rejected
        OfficialSourceResolver unsafeResolver = new OfficialSourceResolver(doc, (url, h) -> responses.get(url));
        OfficialSourceResolver.ResolutionResult unsafeRes =
                unsafeResolver.resolve("debian", "12.9", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.REJECTED_UNSAFE_SOURCE, unsafeRes.status);
        assertFalse(unsafeRes.isDownloadable());

        // 2. Verified official redirect succeeds
        responses.put("https://cdimage.debian.org/start/debian.iso",
                new OfficialSourceResolver.FetchResponse(302, "https://chuangtzu.debian.org/debian.iso", "", null));
        responses.put("https://chuangtzu.debian.org/debian.iso",
                new OfficialSourceResolver.FetchResponse(200, "", "", null));
        OfficialSourceResolver safeResolver = new OfficialSourceResolver(doc, (url, h) -> responses.get(url));
        OfficialSourceResolver.ResolutionResult safeRes =
                safeResolver.resolve("debian", "12.9", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, safeRes.status);
        assertTrue(safeRes.isDownloadable());
        assertEquals("https://chuangtzu.debian.org/debian.iso", safeRes.resolvedUrl);

        // 3. Architecture mismatch never substitutes
        OfficialSourceResolver.ResolutionResult archRes =
                safeResolver.resolve("debian", "12.9", OsCatalogModels.CpuArch.X86_64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.ARCH_MISMATCH, archRes.status);
        assertTrue(archRes.availableArchitectures.contains(OsCatalogModels.CpuArch.ARM64));

        // 4. Non-bootable rootfs refused as bootable ISO
        OfficialSourceResolver.ResolutionResult rootfsRes =
                safeResolver.resolve("alpine", "3.20", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.NOT_BOOTABLE_MEDIA, rootfsRes.status);

        // 5. License-restricted OS reported cleanly
        OfficialSourceResolver.ResolutionResult winRes =
                safeResolver.resolve("windows11", "24h2", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.LICENSE_RESTRICTED, winRes.status);

        // 6. Unknown OS reported cleanly
        OfficialSourceResolver.ResolutionResult missRes =
                safeResolver.resolve("nonexistent-os", "1.0", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.NOT_FOUND, missRes.status);
    }
}
