/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 2 unit tests covering every registered official OS source adapter using
 * real-format upstream metadata fixtures (zero multi-GB ISO downloads).
 */
public class SourceAdaptersPhase2Test {

    private static final String SHA_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA512_A =
            "1111111111111111111111111111111111111111111111111111111111111111"
                    + "2222222222222222222222222222222222222222222222222222222222222222";

    private static OsCatalogModels.OsCatalogDocument loadBundledCatalog() throws Exception {
        File[] candidates = new File[]{
                new File("src/main/assets/catalog/universal_os_catalog.json"),
                new File("limbo-android-lib/src/main/assets/catalog/universal_os_catalog.json")
        };
        for (File f : candidates) {
            if (f.isFile()) {
                try (FileInputStream in = new FileInputStream(f)) {
                    return OsCatalogLoader.loadFromStream(in);
                }
            }
        }
        throw new IllegalStateException("Bundled catalog JSON not found from cwd: " + new File(".").getAbsolutePath());
    }

    private static OfficialSourceResolver.MetadataFetcher mapFetcher(Map<String, OfficialSourceResolver.FetchResponse> routes) {
        return (url, headers) -> {
            OfficialSourceResolver.FetchResponse resp = routes.get(url);
            if (resp == null) {
                throw new IOException("Unexpected URL in test mock: " + url);
            }
            return resp;
        };
    }

    private static OfficialSourceResolver.FetchResponse ok(String body) {
        return new OfficialSourceResolver.FetchResponse(200, "", body, Collections.emptyMap());
    }

    @Test
    public void testDebianUbuntuKaliAdaptersResolveOfficialIsos() throws Exception {
        Map<String, OfficialSourceResolver.FetchResponse> routes = new HashMap<>();
        routes.put("https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/SHA256SUMS",
                ok(SHA_A + "  debian-13.8.0-arm64-netinst.iso\n" + SHA_B + "  debian-13.8.0-arm64-mac.iso\n"));
        routes.put("https://cdimage.ubuntu.com/releases/noble/release/SHA256SUMS",
                ok(SHA_A + " *ubuntu-24.04.3-live-server-arm64.iso\n"));
        routes.put("https://cdimage.kali.org/current/SHA256SUMS",
                ok(SHA_B + "  kali-linux-2026.3-installer-arm64.iso\n"
                        + SHA_A + "  kali-linux-2026.3-installer-amd64.iso\n"));

        OfficialSourceResolver resolver = DefaultAdapterRegistry.createDefaultResolver(loadBundledCatalog(), mapFetcher(routes));

        OfficialSourceResolver.ResolutionResult deb = resolver.resolve("debian", "stable", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, deb.status);
        assertEquals("https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/debian-13.8.0-arm64-netinst.iso", deb.resolvedUrl);
        assertEquals(SHA_A, deb.sha256);

        OfficialSourceResolver.ResolutionResult ubu = resolver.resolve("ubuntu", "lts", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, ubu.status);
        assertTrue(ubu.resolvedUrl.endsWith("/ubuntu-24.04.3-live-server-arm64.iso"));
        assertEquals(SHA_A, ubu.sha256);

        OfficialSourceResolver.ResolutionResult kali = resolver.resolve("kali", "rolling", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, kali.status);
        assertEquals("kali-linux-2026.3-installer-arm64.iso", kali.resolvedFileName);
        assertEquals(SHA_B, kali.sha256);
    }

    @Test
    public void testArchAndAlpineAndFedoraAndGentooAdapters() throws Exception {
        Map<String, OfficialSourceResolver.FetchResponse> routes = new HashMap<>();
        routes.put("https://geo.mirror.pkgbuild.com/iso/latest/sha256sums.txt",
                ok(SHA_A + "  archlinux-2026.12.01-x86_64.iso\n" + SHA_B + "  archlinux-bootstrap-x86_64.tar.zst\n"));
        routes.put("https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/latest-releases.yaml",
                ok("- branch: v3.25\n  flavor: alpine-minirootfs\n  file: alpine-minirootfs-3.25.1-aarch64.tar.gz\n  sha256: " + SHA_B + "\n"
                        + "- branch: v3.25\n  version: 3.25.1\n  flavor: alpine-virt\n  file: alpine-virt-3.25.1-aarch64.iso\n"
                        + "  size: 106985472\n  date: 2026-11-01\n  sha256: " + SHA_A + "\n  sha512: " + SHA512_A + "\n"));
        routes.put("https://getfedora.org/releases.json",
                ok("[{\"version\":\"42 Beta\",\"arch\":\"aarch64\",\"variant\":\"Server\",\"link\":\"https://download.fedoraproject.org/pub/fedora/beta.iso\",\"sha256\":\"" + SHA_B + "\"},"
                        + "{\"version\":\"41\",\"arch\":\"aarch64\",\"variant\":\"Server\",\"link\":\"https://download.fedoraproject.org/pub/fedora/linux/releases/41/Server/aarch64/iso/Fedora-Server-netinst-aarch64-41-1.4.iso\",\"sha256\":\"" + SHA_A + "\"}]"));
        routes.put("https://distfiles.gentoo.org/releases/arm64/autobuilds/latest-install-arm64-minimal.txt",
                ok("-----BEGIN PGP SIGNED MESSAGE-----\n# Gentoo\n20261201T164800Z/install-arm64-minimal-20261201T164800Z.iso 400123456\n"));
        routes.put("https://distfiles.gentoo.org/releases/arm64/autobuilds/20261201T164800Z/install-arm64-minimal-20261201T164800Z.iso.DIGESTS",
                ok("# SHA512 HASH\n" + SHA512_A + "  install-arm64-minimal-20261201T164800Z.iso\n"));

        OfficialSourceResolver resolver = DefaultAdapterRegistry.createDefaultResolver(loadBundledCatalog(), mapFetcher(routes));

        // Arch x86_64 succeeds; Arch ARM64 refuses architecture substitution!
        OfficialSourceResolver.ResolutionResult archX64 = resolver.resolve("arch", "rolling", OsCatalogModels.CpuArch.X86_64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, archX64.status);
        assertEquals("archlinux-2026.12.01-x86_64.iso", archX64.resolvedFileName);
        OfficialSourceResolver.ResolutionResult archArm = resolver.resolve("arch", "rolling", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.ARCH_MISMATCH, archArm.status);

        // Alpine picks alpine-virt ISO, never minirootfs
        OfficialSourceResolver.ResolutionResult alpine = resolver.resolve("alpine", "latest-stable", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, alpine.status);
        assertEquals("alpine-virt-3.25.1-aarch64.iso", alpine.resolvedFileName);
        assertEquals(106985472L, alpine.entry.fileSizeBytes);
        assertEquals(SHA_A, alpine.sha256);
        assertEquals(SHA512_A, alpine.sha512);

        // Fedora skips Beta and chooses stable Server netinst
        OfficialSourceResolver.ResolutionResult fedora = resolver.resolve("fedora", "latest", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, fedora.status);
        assertEquals("41", fedora.entry.version);
        assertEquals(SHA_A, fedora.sha256);

        // Gentoo resolves autobuild pointer + companion DIGESTS
        OfficialSourceResolver.ResolutionResult gentoo = resolver.resolve("gentoo", "autobuild", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, gentoo.status);
        assertEquals(400123456L, gentoo.entry.fileSizeBytes);
        assertEquals(SHA512_A, gentoo.sha512);
    }

    @Test
    public void testOpenSuseRockyAlmaVoidNixOsAdaptersAndRootfsRejection() throws Exception {
        Map<String, OfficialSourceResolver.FetchResponse> routes = new HashMap<>();
        routes.put("https://download.opensuse.org/ports/aarch64/tumbleweed/iso/openSUSE-Tumbleweed-NET-aarch64-Current.iso.sha256",
                ok(SHA_A + "  openSUSE-Tumbleweed-NET-aarch64-Snapshot20261218-Media.iso\n"));
        routes.put("https://download.rockylinux.org/pub/rocky/9/isos/aarch64/CHECKSUM",
                ok("# Rocky-9-latest-aarch64-boot.iso: 1502394368 bytes\n"
                        + "SHA256 (Rocky-9-latest-aarch64-boot.iso) = " + SHA_A + "\n"));
        routes.put("https://repo.almalinux.org/almalinux/9/isos/aarch64/CHECKSUM",
                ok("# AlmaLinux-9-latest-aarch64-boot.iso: 1200000000 bytes\n"
                        + "SHA256 (AlmaLinux-9-latest-aarch64-boot.iso) = " + SHA_B + "\n"));
        // Void lists ROOTFS first, ISO second -> adapter MUST reject ROOTFS and select base ISO
        routes.put("https://repo-default.voidlinux.org/live/current/sha256sum.txt",
                ok("SHA256 (void-aarch64-ROOTFS-20261201.tar.xz) = " + SHA_B + "\n"
                        + "SHA256 (void-live-aarch64-20261201-base.iso) = " + SHA_A + "\n"));
        routes.put("https://channels.nixos.org/nixos-24.11/latest-nixos-minimal-aarch64-linux.iso.sha256",
                ok(SHA_A + "  nixos-minimal-24.11.1234-aarch64-linux.iso\n"));

        OfficialSourceResolver resolver = DefaultAdapterRegistry.createDefaultResolver(loadBundledCatalog(), mapFetcher(routes));

        OfficialSourceResolver.ResolutionResult suse = resolver.resolve("opensuse", "latest", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, suse.status);
        assertEquals(SHA_A, suse.sha256);

        OfficialSourceResolver.ResolutionResult rocky = resolver.resolve("rocky", "latest", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, rocky.status);
        assertEquals(1502394368L, rocky.entry.fileSizeBytes);

        OfficialSourceResolver.ResolutionResult alma = resolver.resolve("almalinux", "latest", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, alma.status);
        assertEquals(1200000000L, alma.entry.fileSizeBytes);

        OfficialSourceResolver.ResolutionResult voidRes = resolver.resolve("void", "rolling", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, voidRes.status);
        assertEquals("void-live-aarch64-20261201-base.iso", voidRes.resolvedFileName);
        assertFalse(voidRes.resolvedFileName.contains("ROOTFS"));

        OfficialSourceResolver.ResolutionResult nix = resolver.resolve("nixos", "latest-stable", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, nix.status);
        assertTrue(nix.resolvedFileName.endsWith(".iso"));
    }

    @Test
    public void testBsdAdaptersDiscoverLatestReleaseAndRefuseMissingArch() throws Exception {
        Map<String, OfficialSourceResolver.FetchResponse> routes = new HashMap<>();
        routes.put("https://download.freebsd.org/releases/ISO-IMAGES/",
                ok("<a href=\"14.4/\">14.4/</a><a href=\"14.5/\">14.5/</a>"));
        // Intentionally omit arm64-aarch64 in 14.5 to prove strict ARCH_MISMATCH refusal
        routes.put("https://download.freebsd.org/releases/ISO-IMAGES/14.5/",
                ok("<a href=\"CHECKSUM.SHA256-FreeBSD-14.5-RELEASE-amd64\">amd64</a>"));

        routes.put("https://cdn.openbsd.org/pub/OpenBSD/",
                ok("<a href=\"7.9/\">7.9/</a><a href=\"8.0/\">8.0/</a>"));
        routes.put("https://cdn.openbsd.org/pub/OpenBSD/8.0/arm64/SHA256",
                ok("SHA256 (install80.img) = " + SHA_A + "\n"));

        routes.put("https://cdn.netbsd.org/pub/NetBSD/",
                ok("<a href=\"NetBSD-9.4/\">NetBSD-9.4/</a><a href=\"NetBSD-9.5/\">NetBSD-9.5/</a>"));
        routes.put("https://cdn.netbsd.org/pub/NetBSD/NetBSD-9.5/images/SHA512",
                ok("SHA512 (NetBSD-9.5-evbarm-aarch64-live.img.gz) = " + SHA512_A + "\n"));

        OfficialSourceResolver resolver = DefaultAdapterRegistry.createDefaultResolver(loadBundledCatalog(), mapFetcher(routes));

        OfficialSourceResolver.ResolutionResult freebsd = resolver.resolve("freebsd", "latest-release", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.ARCH_MISMATCH, freebsd.status);

        OfficialSourceResolver.ResolutionResult openbsd = resolver.resolve("openbsd", "latest-release", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, openbsd.status);
        assertEquals("8.0", openbsd.entry.version);
        assertEquals("install80.img", openbsd.resolvedFileName);

        OfficialSourceResolver.ResolutionResult netbsd = resolver.resolve("netbsd", "latest-release", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL, netbsd.status);
        assertEquals("9.5", netbsd.entry.version);
        assertEquals(SHA512_A, netbsd.sha512);
    }

    @Test
    public void testPortalOnlyAndLicenseRestrictedAndRejectUnsafeSources() throws Exception {
        OfficialSourceResolver resolver = DefaultAdapterRegistry.createDefaultResolver(
                loadBundledCatalog(), (url, h) -> {
                    throw new IOException("Must not probe network for portal-only/restricted OS");
                });

        // Windows 7-11 MUST remain license-restricted
        assertEquals(OfficialSourceResolver.ResolutionStatus.LICENSE_RESTRICTED,
                resolver.resolve("windows10", "22h2", OsCatalogModels.CpuArch.X86_64).status);
        assertEquals(OfficialSourceResolver.ResolutionStatus.LICENSE_RESTRICTED,
                resolver.resolve("windows11", "24h2", OsCatalogModels.CpuArch.ARM64).status);

        // Portal-only OS entries MUST stay PORTAL_ONLY_MANUAL
        assertEquals(OfficialSourceResolver.ResolutionStatus.PORTAL_ONLY_MANUAL,
                resolver.resolve("manjaro", "latest", OsCatalogModels.CpuArch.X86_64).status);
        assertEquals(OfficialSourceResolver.ResolutionStatus.PORTAL_ONLY_MANUAL,
                resolver.resolve("linuxmint", "latest", OsCatalogModels.CpuArch.X86_64).status);
        assertEquals(OfficialSourceResolver.ResolutionStatus.PORTAL_ONLY_MANUAL,
                resolver.resolve("reactos", "latest-release", OsCatalogModels.CpuArch.X86).status);
        assertEquals(OfficialSourceResolver.ResolutionStatus.PORTAL_ONLY_MANUAL,
                resolver.resolve("haiku", "latest-release", OsCatalogModels.CpuArch.X86_64).status);
        assertEquals(OfficialSourceResolver.ResolutionStatus.PORTAL_ONLY_MANUAL,
                resolver.resolve("android-x86", "latest-release", OsCatalogModels.CpuArch.X86_64).status);
        assertEquals(OfficialSourceResolver.ResolutionStatus.PORTAL_ONLY_MANUAL,
                resolver.resolve("blissos", "latest-release", OsCatalogModels.CpuArch.X86_64).status);

        // Webpage & untrusted host rejection
        assertFalse(OfficialSourcePolicy.isDirectMediaUrlPath("https://www.debian.org/distrib/"));
        assertFalse(OfficialSourcePolicy.isDirectMediaUrlPath("https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/index.html"));
        assertTrue(OfficialSourcePolicy.isDirectMediaUrlPath("https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/debian-13.8.0-arm64-netinst.iso"));
        assertNotNull(DefaultAdapterRegistry.getAdapterForOs("debian"));
        assertFalse(DefaultAdapterRegistry.getAdapterForOs("windows11").supportsDynamicResolution());
    }

    @Test
    public void testUnsafeRedirectRejectedDuringMetadataResolution() throws Exception {
        Map<String, OfficialSourceResolver.FetchResponse> routes = new HashMap<>();
        routes.put("https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/SHA256SUMS",
                new OfficialSourceResolver.FetchResponse(302, "https://evil.example.com/SHA256SUMS", "", Collections.emptyMap()));

        OfficialSourceResolver resolver = DefaultAdapterRegistry.createDefaultResolver(loadBundledCatalog(), mapFetcher(routes));
        OfficialSourceResolver.ResolutionResult res = resolver.resolve("debian", "stable", OsCatalogModels.CpuArch.ARM64);
        assertEquals(OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR, res.status);
        assertTrue(res.reason.toLowerCase().contains("redirect rejected"));
    }
}
