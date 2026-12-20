/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Central registry wiring all Phase 2 official OS source adapters into
 * {@link OfficialSourceResolver}.
 *
 * <p>Uses live-probed official HTTPS metadata endpoints for Debian, Ubuntu, Kali,
 * Arch Linux, Fedora, Alpine Linux, openSUSE, Rocky Linux, AlmaLinux, Gentoo,
 * Void Linux, NixOS, FreeBSD, OpenBSD, and NetBSD. Clearly marks Manjaro,
 * Linux Mint, Pop!_OS, Oracle Linux, MX Linux, elementary OS, Zorin OS, Slackware,
 * ReactOS, Haiku, FreeDOS, Android-x86, and Bliss OS as portal-only manual, and
 * Windows 7/8/8.1/10/11 as license-restricted.
 */
public final class DefaultAdapterRegistry {

    private static final Map<String, OfficialSourceAdapter> ADAPTERS_BY_OS;
    private static final List<OfficialSourceAdapter> ALL_ADAPTERS;

    static {
        List<OfficialSourceAdapter> list = new ArrayList<>();

        // Debian (GNU SHA256SUMS)
        list.add(new OfficialLinuxAdapters.ChecksumIndexAdapter(
                "DebianOfficialAdapter",
                "debian",
                OfficialLinuxAdapters.mapOf(
                        OsCatalogModels.CpuArch.ARM64,
                        "https://cdimage.debian.org/debian-cd/current/arm64/iso-cd/SHA256SUMS",
                        OsCatalogModels.CpuArch.X86_64,
                        "https://cdimage.debian.org/debian-cd/current/amd64/iso-cd/SHA256SUMS"
                ),
                Pattern.compile("^debian-.*-netinst\\.iso$", Pattern.CASE_INSENSITIVE),
                ".sign"
        ));

        // Ubuntu LTS (GNU SHA256SUMS with binary '*' prefix)
        list.add(new OfficialLinuxAdapters.ChecksumIndexAdapter(
                "UbuntuOfficialAdapter",
                "ubuntu",
                OfficialLinuxAdapters.mapOf(
                        OsCatalogModels.CpuArch.ARM64,
                        "https://cdimage.ubuntu.com/releases/noble/release/SHA256SUMS",
                        OsCatalogModels.CpuArch.X86_64,
                        "https://releases.ubuntu.com/noble/SHA256SUMS"
                ),
                Pattern.compile("^ubuntu-.*-live-server-(arm64|amd64)\\.iso$", Pattern.CASE_INSENSITIVE),
                ".gpg"
        ));

        // Kali Linux (GNU SHA256SUMS)
        list.add(new OfficialLinuxAdapters.ChecksumIndexAdapter(
                "KaliOfficialAdapter",
                "kali",
                OfficialLinuxAdapters.mapOf(
                        OsCatalogModels.CpuArch.ARM64,
                        "https://cdimage.kali.org/current/SHA256SUMS",
                        OsCatalogModels.CpuArch.X86_64,
                        "https://cdimage.kali.org/current/SHA256SUMS"
                ),
                Pattern.compile("^kali-linux-.*-installer-(arm64|amd64)\\.iso$", Pattern.CASE_INSENSITIVE),
                ".gpg"
        ));

        // Arch Linux (official GeoIP mirror on pkgbuild.com; x86_64 only)
        list.add(new OfficialLinuxAdapters.ChecksumIndexAdapter(
                "ArchOfficialAdapter",
                "arch",
                OfficialLinuxAdapters.mapOf(
                        OsCatalogModels.CpuArch.X86_64,
                        "https://geo.mirror.pkgbuild.com/iso/latest/sha256sums.txt"
                ),
                Pattern.compile("^archlinux-\\d+\\.\\d+\\.\\d+-x86_64\\.iso$", Pattern.CASE_INSENSITIVE),
                ""
        ));

        // openSUSE Tumbleweed NET ISO (ports/aarch64 for ARM64)
        list.add(new OfficialLinuxAdapters.ChecksumIndexAdapter(
                "OpenSuseOfficialAdapter",
                "opensuse",
                OfficialLinuxAdapters.mapOf(
                        OsCatalogModels.CpuArch.ARM64,
                        "https://download.opensuse.org/ports/aarch64/tumbleweed/iso/openSUSE-Tumbleweed-NET-aarch64-Current.iso.sha256",
                        OsCatalogModels.CpuArch.X86_64,
                        "https://download.opensuse.org/tumbleweed/iso/openSUSE-Tumbleweed-NET-x86_64-Current.iso.sha256"
                ),
                Pattern.compile("^openSUSE-Tumbleweed-NET-(aarch64|x86_64)-.*\\.iso$", Pattern.CASE_INSENSITIVE),
                ".asc"
        ));

        // Rocky Linux 9 (BSD CHECKSUM + size comment lines)
        list.add(new OfficialLinuxAdapters.ChecksumIndexAdapter(
                "RockyOfficialAdapter",
                "rocky",
                OfficialLinuxAdapters.mapOf(
                        OsCatalogModels.CpuArch.ARM64,
                        "https://download.rockylinux.org/pub/rocky/9/isos/aarch64/CHECKSUM",
                        OsCatalogModels.CpuArch.X86_64,
                        "https://download.rockylinux.org/pub/rocky/9/isos/x86_64/CHECKSUM"
                ),
                Pattern.compile("^Rocky-9-latest-(aarch64|x86_64)-boot\\.iso$", Pattern.CASE_INSENSITIVE),
                ".asc"
        ));

        // AlmaLinux 9 (PGP-signed BSD CHECKSUM + size comment lines)
        list.add(new OfficialLinuxAdapters.ChecksumIndexAdapter(
                "AlmaLinuxOfficialAdapter",
                "almalinux",
                OfficialLinuxAdapters.mapOf(
                        OsCatalogModels.CpuArch.ARM64,
                        "https://repo.almalinux.org/almalinux/9/isos/aarch64/CHECKSUM",
                        OsCatalogModels.CpuArch.X86_64,
                        "https://repo.almalinux.org/almalinux/9/isos/x86_64/CHECKSUM"
                ),
                Pattern.compile("^AlmaLinux-9-latest-(aarch64|x86_64)-boot\\.iso$", Pattern.CASE_INSENSITIVE),
                ".asc"
        ));

        // Void Linux (BSD sha256sum.txt; ROOTFS tarballs explicitly excluded by ChecksumIndexAdapter)
        list.add(new OfficialLinuxAdapters.ChecksumIndexAdapter(
                "VoidOfficialAdapter",
                "void",
                OfficialLinuxAdapters.mapOf(
                        OsCatalogModels.CpuArch.ARM64,
                        "https://repo-default.voidlinux.org/live/current/sha256sum.txt",
                        OsCatalogModels.CpuArch.X86_64,
                        "https://repo-default.voidlinux.org/live/current/sha256sum.txt"
                ),
                Pattern.compile("^void-live-(aarch64|x86_64)-.*-base\\.iso$", Pattern.CASE_INSENSITIVE),
                ".sig"
        ));

        // NixOS 24.11 minimal ISO (.iso.sha256)
        list.add(new OfficialLinuxAdapters.ChecksumIndexAdapter(
                "NixOsOfficialAdapter",
                "nixos",
                OfficialLinuxAdapters.mapOf(
                        OsCatalogModels.CpuArch.ARM64,
                        "https://channels.nixos.org/nixos-24.11/latest-nixos-minimal-aarch64-linux.iso.sha256",
                        OsCatalogModels.CpuArch.X86_64,
                        "https://channels.nixos.org/nixos-24.11/latest-nixos-minimal-x86_64-linux.iso.sha256"
                ),
                Pattern.compile("^.*nixos-minimal-(?:.*-)?(aarch64|x86_64)-linux\\.iso$", Pattern.CASE_INSENSITIVE),
                ""
        ));

        // Specialized metadata-format Linux adapters
        list.add(new OfficialLinuxAdapters.AlpineYamlAdapter());
        list.add(new OfficialLinuxAdapters.FedoraJsonAdapter());
        list.add(new OfficialLinuxAdapters.GentooAutobuildAdapter());

        // BSD directory-listing + checksum adapters
        list.add(new OfficialBsdAndOtherAdapters.FreeBsdAdapter());
        list.add(new OfficialBsdAndOtherAdapters.OpenBsdAdapter());
        list.add(new OfficialBsdAndOtherAdapters.NetBsdAdapter());

        // Explicit license-restricted Windows entries (Microsoft portal or licensed user media only)
        list.add(new OfficialSourceAdapter.PortalOnlyAdapter(
                "WindowsLicenseRestrictedAdapter",
                OfficialLinuxAdapters.windowsOsIds(),
                true
        ) {
        });

        // Explicit portal-only Linux distributions (no verified automated direct ISO index)
        java.util.Set<String> portalLinux = new java.util.LinkedHashSet<>();
        portalLinux.add("manjaro");
        portalLinux.add("linuxmint");
        portalLinux.add("popos");
        portalLinux.add("oraclelinux");
        portalLinux.add("mxlinux");
        portalLinux.add("elementary");
        portalLinux.add("zorin");
        portalLinux.add("slackware");
        list.add(new OfficialSourceAdapter.PortalOnlyAdapter(
                "PortalOnlyLinuxAdapter",
                portalLinux,
                false
        ) {
        });

        // Explicit portal-only other operating systems (ReactOS, Haiku, Android-x86, Bliss OS, FreeDOS)
        list.add(new OfficialSourceAdapter.PortalOnlyAdapter(
                "PortalOnlyOtherOsAdapter",
                OfficialBsdAndOtherAdapters.portalOnlyOtherOsIds(),
                false
        ) {
        });

        Map<String, OfficialSourceAdapter> byOs = new LinkedHashMap<>();
        for (OfficialSourceAdapter adapter : list) {
            for (String osId : adapter.getSupportedOsIds()) {
                byOs.put(osId.toLowerCase(Locale.US), adapter);
            }
        }
        ALL_ADAPTERS = Collections.unmodifiableList(list);
        ADAPTERS_BY_OS = Collections.unmodifiableMap(byOs);
    }

    private DefaultAdapterRegistry() {
    }

    public static List<OfficialSourceAdapter> getAllAdapters() {
        return ALL_ADAPTERS;
    }

    public static OfficialSourceAdapter getAdapterForOs(String osId) {
        if (osId == null) {
            return null;
        }
        return ADAPTERS_BY_OS.get(osId.trim().toLowerCase(Locale.US));
    }

    /**
     * Builds an {@link OfficialSourceResolver} wired with every registered Phase 2 official adapter.
     */
    public static OfficialSourceResolver createDefaultResolver(OsCatalogModels.OsCatalogDocument catalog,
                                                               OfficialSourceResolver.MetadataFetcher fetcher) {
        List<OfficialSourceResolver.DynamicSourceStrategy> strategies = new ArrayList<>(ALL_ADAPTERS.size());
        strategies.addAll(ALL_ADAPTERS);
        return new OfficialSourceResolver(catalog, fetcher, strategies, OfficialSourcePolicy.DEFAULT_MAX_REDIRECT_HOPS);
    }
}
