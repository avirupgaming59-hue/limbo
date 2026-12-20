/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Official BSD source adapters (FreeBSD, OpenBSD, NetBSD) using real official directory
 * listings + checksum manifests, plus explicit portal-only adapters for ReactOS, Haiku,
 * Android-x86, and Bliss OS (never inventing direct ISO URLs).
 */
public final class OfficialBsdAndOtherAdapters {

    private OfficialBsdAndOtherAdapters() {
    }

    /**
     * Resolves FreeBSD release ISO + official CHECKSUM.SHA256 from {@code download.freebsd.org}.
     */
    public static final class FreeBsdAdapter implements OfficialSourceAdapter {
        public static final String INDEX_URL = "https://download.freebsd.org/releases/ISO-IMAGES/";
        private static final Pattern VERSION_LINK = Pattern.compile("href=\"(\\d+\\.\\d+)/\"");
        private static final Pattern CHECKSUM_LINK = Pattern.compile("href=\"(CHECKSUM\\.SHA256-[^\"]+)\"");

        @Override
        public Set<String> getSupportedOsIds() {
            return Collections.singleton("freebsd");
        }

        @Override
        public String getAdapterName() {
            return "FreeBsdAdapter";
        }

        @Override
        public boolean supportsDynamicResolution() {
            return true;
        }

        @Override
        public List<String> getOfficialChecksumUrls(OsCatalogModels.OsMediaEntry entry) {
            return Collections.singletonList(INDEX_URL);
        }

        @Override
        public boolean supports(OsCatalogModels.OsMediaEntry entry) {
            return entry != null && "freebsd".equals(entry.osId)
                    && (entry.architecture == OsCatalogModels.CpuArch.ARM64
                    || entry.architecture == OsCatalogModels.CpuArch.X86_64);
        }

        @Override
        public OfficialSourceResolver.ResolutionResult resolveDynamic(OsCatalogModels.OsMediaEntry entry,
                                                                      OfficialSourceResolver resolver) throws IOException {
            Set<String> allowed = resolver.buildAllowedDomains(entry);
            OfficialSourceResolver.RedirectFollowResult rootFetch = resolver.followSafeRedirects(INDEX_URL, allowed);
            if (!rootFetch.ok) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR,
                        "FreeBSD ISO-IMAGES index fetch failed: " + rootFetch.reason);
            }
            String latestVer = pickHighestVersion(rootFetch.body, VERSION_LINK);
            if (latestVer == null) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.MEDIA_UNAVAILABLE,
                        "No release version directory found on download.freebsd.org");
            }
            String verDirUrl = INDEX_URL + latestVer + "/";
            OfficialSourceResolver.RedirectFollowResult verFetch = resolver.followSafeRedirects(verDirUrl, allowed);
            if (!verFetch.ok) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR,
                        "FreeBSD release directory fetch failed: " + verFetch.reason);
            }
            String archToken = entry.architecture == OsCatalogModels.CpuArch.ARM64 ? "arm64-aarch64" : "amd64";
            String checksumFile = null;
            Matcher cm = CHECKSUM_LINK.matcher(verFetch.body);
            while (cm.find()) {
                String cand = cm.group(1);
                if (cand.toLowerCase(Locale.US).contains(archToken)) {
                    checksumFile = cand;
                    break;
                }
            }
            if (checksumFile == null) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.ARCH_MISMATCH,
                        "No FreeBSD " + latestVer + " SHA-256 checksum file found for " + archToken);
            }
            OfficialSourceResolver.RedirectFollowResult csumFetch =
                    resolver.followSafeRedirects(verDirUrl + checksumFile, allowed);
            if (!csumFetch.ok) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR,
                        "FreeBSD CHECKSUM.SHA256 fetch failed: " + csumFetch.reason);
            }
            Map<String, String> hashes = MediaIntegrityVerifier.parseChecksumManifest(csumFetch.body);
            String pickedIso = null;
            String pickedHash = null;
            for (Map.Entry<String, String> item : hashes.entrySet()) {
                String f = item.getKey();
                if (f.toLowerCase(Locale.US).endsWith("-bootonly.iso") || f.toLowerCase(Locale.US).endsWith("-disc1.iso")) {
                    pickedIso = f;
                    pickedHash = item.getValue();
                    if (f.toLowerCase(Locale.US).endsWith("-disc1.iso")) {
                        break;
                    }
                }
            }
            if (pickedIso == null) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.MEDIA_UNAVAILABLE,
                        "No bootable FreeBSD ISO found in " + checksumFile);
            }
            String isoUrl = verDirUrl + pickedIso;
            OfficialSourcePolicy.ValidationResult v = OfficialSourcePolicy.validateOfficialUrl(isoUrl, allowed);
            if (!v.valid || !OfficialSourcePolicy.isDirectMediaUrlPath(v.normalizedUrl)) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.REJECTED_UNSAFE_SOURCE,
                        "FreeBSD ISO URL rejected: " + v.reason);
            }
            OsCatalogModels.OsMediaEntry updated = new OsCatalogModels.OsMediaEntry(
                    entry.osId, entry.displayName, entry.family, latestVer, "stable",
                    entry.architecture, OsCatalogModels.MediaType.INSTALLER_ISO,
                    v.normalizedUrl, entry.officialSourceDomain, entry.officialPortalUrl,
                    entry.mirrors, pickedIso, -1L, pickedHash, "", entry.signature,
                    entry.bootMode, entry.requirements, entry.releaseDate, false,
                    OsCatalogModels.SourceVerificationStatus.VERIFIED_OFFICIAL,
                    OsCatalogModels.MediaAvailabilityStatus.AVAILABLE_DIRECT,
                    entry.compatibility, false, entry.notes
            );
            return new OfficialSourceResolver.ResolutionResult(
                    OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL,
                    updated, v.normalizedUrl, entry.officialPortalUrl, pickedIso, pickedHash, "",
                    "Resolved FreeBSD " + latestVer + " from official download.freebsd.org",
                    Collections.singletonList(entry.architecture)
            );
        }
    }

    /**
     * Resolves OpenBSD release ISO/IMG + official SHA256 from {@code cdn.openbsd.org}.
     */
    public static final class OpenBsdAdapter implements OfficialSourceAdapter {
        public static final String INDEX_URL = "https://cdn.openbsd.org/pub/OpenBSD/";
        private static final Pattern VERSION_LINK = Pattern.compile("href=\"(\\d+\\.\\d+)/\"");

        @Override
        public Set<String> getSupportedOsIds() {
            return Collections.singleton("openbsd");
        }

        @Override
        public String getAdapterName() {
            return "OpenBsdAdapter";
        }

        @Override
        public boolean supportsDynamicResolution() {
            return true;
        }

        @Override
        public List<String> getOfficialChecksumUrls(OsCatalogModels.OsMediaEntry entry) {
            return Collections.singletonList(INDEX_URL);
        }

        @Override
        public boolean supports(OsCatalogModels.OsMediaEntry entry) {
            return entry != null && "openbsd".equals(entry.osId)
                    && (entry.architecture == OsCatalogModels.CpuArch.ARM64
                    || entry.architecture == OsCatalogModels.CpuArch.X86_64);
        }

        @Override
        public OfficialSourceResolver.ResolutionResult resolveDynamic(OsCatalogModels.OsMediaEntry entry,
                                                                      OfficialSourceResolver resolver) throws IOException {
            Set<String> allowed = resolver.buildAllowedDomains(entry);
            OfficialSourceResolver.RedirectFollowResult rootFetch = resolver.followSafeRedirects(INDEX_URL, allowed);
            if (!rootFetch.ok) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR,
                        "OpenBSD index fetch failed: " + rootFetch.reason);
            }
            String latestVer = pickHighestVersion(rootFetch.body, VERSION_LINK);
            if (latestVer == null) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.MEDIA_UNAVAILABLE,
                        "No OpenBSD release version found on cdn.openbsd.org");
            }
            String archDir = entry.architecture == OsCatalogModels.CpuArch.ARM64 ? "arm64" : "amd64";
            String csumUrl = INDEX_URL + latestVer + "/" + archDir + "/SHA256";
            OfficialSourceResolver.RedirectFollowResult csumFetch = resolver.followSafeRedirects(csumUrl, allowed);
            if (!csumFetch.ok) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR,
                        "OpenBSD SHA256 fetch failed: " + csumFetch.reason);
            }
            Map<String, String> hashes = MediaIntegrityVerifier.parseChecksumManifest(csumFetch.body);
            String pickedFile = null;
            String pickedHash = null;
            for (Map.Entry<String, String> item : hashes.entrySet()) {
                String lower = item.getKey().toLowerCase(Locale.US);
                if (lower.startsWith("install") && (lower.endsWith(".iso") || lower.endsWith(".img"))) {
                    pickedFile = item.getKey();
                    pickedHash = item.getValue();
                    break;
                }
            }
            if (pickedFile == null) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.MEDIA_UNAVAILABLE,
                        "No install*.iso or install*.img found in OpenBSD " + latestVer + " SHA256");
            }
            String mediaUrl = INDEX_URL + latestVer + "/" + archDir + "/" + pickedFile;
            OfficialSourcePolicy.ValidationResult v = OfficialSourcePolicy.validateOfficialUrl(mediaUrl, allowed);
            if (!v.valid || !OfficialSourcePolicy.isDirectMediaUrlPath(v.normalizedUrl)) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.REJECTED_UNSAFE_SOURCE,
                        "OpenBSD media URL rejected: " + v.reason);
            }
            OsCatalogModels.SignatureInfo sig = new OsCatalogModels.SignatureInfo(
                    "MINISIGN/SIGNIFY", csumUrl + ".sig", "", "");
            OsCatalogModels.OsMediaEntry updated = new OsCatalogModels.OsMediaEntry(
                    entry.osId, entry.displayName, entry.family, latestVer, "stable",
                    entry.architecture, OsCatalogModels.MediaType.INSTALLER_ISO,
                    v.normalizedUrl, entry.officialSourceDomain, entry.officialPortalUrl,
                    entry.mirrors, pickedFile, -1L, pickedHash, "", sig,
                    entry.bootMode, entry.requirements, entry.releaseDate, false,
                    OsCatalogModels.SourceVerificationStatus.VERIFIED_OFFICIAL,
                    OsCatalogModels.MediaAvailabilityStatus.AVAILABLE_DIRECT,
                    entry.compatibility, false, entry.notes
            );
            return new OfficialSourceResolver.ResolutionResult(
                    OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL,
                    updated, v.normalizedUrl, entry.officialPortalUrl, pickedFile, pickedHash, "",
                    "Resolved OpenBSD " + latestVer + " from official cdn.openbsd.org",
                    Collections.singletonList(entry.architecture)
            );
        }
    }

    /**
     * Resolves NetBSD release image + official SHA512 from {@code cdn.netbsd.org}.
     */
    public static final class NetBsdAdapter implements OfficialSourceAdapter {
        public static final String INDEX_URL = "https://cdn.netbsd.org/pub/NetBSD/";
        private static final Pattern VERSION_LINK = Pattern.compile("href=\"NetBSD-(\\d+\\.\\d+(?:\\.\\d+)?)/\"");

        @Override
        public Set<String> getSupportedOsIds() {
            return Collections.singleton("netbsd");
        }

        @Override
        public String getAdapterName() {
            return "NetBsdAdapter";
        }

        @Override
        public boolean supportsDynamicResolution() {
            return true;
        }

        @Override
        public List<String> getOfficialChecksumUrls(OsCatalogModels.OsMediaEntry entry) {
            return Collections.singletonList(INDEX_URL);
        }

        @Override
        public boolean supports(OsCatalogModels.OsMediaEntry entry) {
            return entry != null && "netbsd".equals(entry.osId)
                    && (entry.architecture == OsCatalogModels.CpuArch.ARM64
                    || entry.architecture == OsCatalogModels.CpuArch.X86_64);
        }

        @Override
        public OfficialSourceResolver.ResolutionResult resolveDynamic(OsCatalogModels.OsMediaEntry entry,
                                                                      OfficialSourceResolver resolver) throws IOException {
            Set<String> allowed = resolver.buildAllowedDomains(entry);
            OfficialSourceResolver.RedirectFollowResult rootFetch = resolver.followSafeRedirects(INDEX_URL, allowed);
            if (!rootFetch.ok) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR,
                        "NetBSD index fetch failed: " + rootFetch.reason);
            }
            String latestVer = pickHighestVersion(rootFetch.body, VERSION_LINK);
            if (latestVer == null) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.MEDIA_UNAVAILABLE,
                        "No NetBSD release version found on cdn.netbsd.org");
            }
            String csumUrl = INDEX_URL + "NetBSD-" + latestVer + "/images/SHA512";
            OfficialSourceResolver.RedirectFollowResult csumFetch = resolver.followSafeRedirects(csumUrl, allowed);
            if (!csumFetch.ok) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR,
                        "NetBSD SHA512 fetch failed: " + csumFetch.reason);
            }
            String archToken = entry.architecture == OsCatalogModels.CpuArch.ARM64 ? "evbarm-aarch64" : "amd64";
            Map<String, String> hashes = MediaIntegrityVerifier.parseChecksumManifest(csumFetch.body);
            String pickedFile = null;
            String pickedHash = null;
            for (Map.Entry<String, String> item : hashes.entrySet()) {
                String lower = item.getKey().toLowerCase(Locale.US);
                if (lower.contains(archToken) && MediaIntegrityVerifier.isAllowedMediaFilename(lower)) {
                    pickedFile = item.getKey();
                    pickedHash = item.getValue();
                    if (lower.endsWith(".iso")) {
                        break;
                    }
                }
            }
            if (pickedFile == null) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.ARCH_MISMATCH,
                        "No NetBSD " + latestVer + " image found for " + archToken);
            }
            String mediaUrl = INDEX_URL + "NetBSD-" + latestVer + "/images/" + pickedFile;
            OfficialSourcePolicy.ValidationResult v = OfficialSourcePolicy.validateOfficialUrl(mediaUrl, allowed);
            if (!v.valid || !OfficialSourcePolicy.isDirectMediaUrlPath(v.normalizedUrl)) {
                return fail(entry, OfficialSourceResolver.ResolutionStatus.REJECTED_UNSAFE_SOURCE,
                        "NetBSD media URL rejected: " + v.reason);
            }
            OsCatalogModels.OsMediaEntry updated = new OsCatalogModels.OsMediaEntry(
                    entry.osId, entry.displayName, entry.family, latestVer, "stable",
                    entry.architecture, OsCatalogModels.MediaType.INSTALLER_ISO,
                    v.normalizedUrl, entry.officialSourceDomain, entry.officialPortalUrl,
                    entry.mirrors, pickedFile, -1L, "", pickedHash, entry.signature,
                    entry.bootMode, entry.requirements, entry.releaseDate, false,
                    OsCatalogModels.SourceVerificationStatus.VERIFIED_OFFICIAL,
                    OsCatalogModels.MediaAvailabilityStatus.AVAILABLE_DIRECT,
                    entry.compatibility, false, entry.notes
            );
            return new OfficialSourceResolver.ResolutionResult(
                    OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL,
                    updated, v.normalizedUrl, entry.officialPortalUrl, pickedFile, "", pickedHash,
                    "Resolved NetBSD " + latestVer + " from official cdn.netbsd.org",
                    Collections.singletonList(entry.architecture)
            );
        }
    }

    public static Set<String> portalOnlyOtherOsIds() {
        return new HashSet<>(Arrays.asList("reactos", "haiku", "android-x86", "blissos", "freedos"));
    }

    static String pickHighestVersion(String html, Pattern pattern) {
        List<String> versions = new ArrayList<>();
        Matcher m = pattern.matcher(html);
        while (m.find()) {
            versions.add(m.group(1));
        }
        if (versions.isEmpty()) {
            return null;
        }
        versions.sort(OfficialBsdAndOtherAdapters::compareDottedVersions);
        return versions.get(versions.size() - 1);
    }

    static int compareDottedVersions(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int max = Math.max(pa.length, pb.length);
        for (int i = 0; i < max; i++) {
            int va = i < pa.length ? Integer.parseInt(pa[i]) : 0;
            int vb = i < pb.length ? Integer.parseInt(pb[i]) : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }
        return 0;
    }

    private static OfficialSourceResolver.ResolutionResult fail(OsCatalogModels.OsMediaEntry entry,
                                                               OfficialSourceResolver.ResolutionStatus status,
                                                               String reason) {
        return new OfficialSourceResolver.ResolutionResult(
                status, entry, "", entry.officialPortalUrl, "", "", "", reason,
                Collections.singletonList(entry.architecture)
        );
    }
}
