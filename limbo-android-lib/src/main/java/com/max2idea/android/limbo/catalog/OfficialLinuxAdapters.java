/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Official Linux distribution source adapters based on verified live upstream metadata formats:
 * Debian, Ubuntu, Kali Linux, Arch Linux, Fedora, Alpine Linux, openSUSE, Rocky Linux,
 * AlmaLinux, Gentoo, Void Linux, and NixOS (plus explicit portal-only/restricted adapters
 * for Manjaro, Linux Mint, and Windows 7/8/8.1/10/11).
 *
 * <p>No adapter invents URLs or substitutes incompatible architectures.
 */
public final class OfficialLinuxAdapters {

    private OfficialLinuxAdapters() {
    }

    /**
     * Reusable adapter for official distributions publishing GNU/BSD SHA-256 checksum
     * manifests alongside ISO files on verified HTTPS official hosts.
     */
    public static final class ChecksumIndexAdapter implements OfficialSourceAdapter {
        private final String adapterName;
        private final String osId;
        private final Map<OsCatalogModels.CpuArch, String> checksumUrlsByArch;
        private final Pattern isoMatchPattern;
        private final String signatureSuffix;

        public ChecksumIndexAdapter(String adapterName,
                                    String osId,
                                    Map<OsCatalogModels.CpuArch, String> checksumUrlsByArch,
                                    Pattern isoMatchPattern,
                                    String signatureSuffix) {
            this.adapterName = adapterName;
            this.osId = osId.toLowerCase(Locale.US);
            this.checksumUrlsByArch = Collections.unmodifiableMap(new HashMap<>(checksumUrlsByArch));
            this.isoMatchPattern = isoMatchPattern;
            this.signatureSuffix = signatureSuffix == null ? "" : signatureSuffix;
        }

        @Override
        public Set<String> getSupportedOsIds() {
            return Collections.singleton(osId);
        }

        @Override
        public String getAdapterName() {
            return adapterName;
        }

        @Override
        public boolean supportsDynamicResolution() {
            return true;
        }

        @Override
        public List<String> getOfficialChecksumUrls(OsCatalogModels.OsMediaEntry entry) {
            String url = checksumUrlsByArch.get(entry.architecture);
            return url == null ? Collections.emptyList() : Collections.singletonList(url);
        }

        @Override
        public boolean supports(OsCatalogModels.OsMediaEntry entry) {
            return entry != null && osId.equals(entry.osId) && checksumUrlsByArch.containsKey(entry.architecture);
        }

        @Override
        public OfficialSourceResolver.ResolutionResult resolveDynamic(OsCatalogModels.OsMediaEntry entry,
                                                                      OfficialSourceResolver resolver) throws IOException {
            String checksumUrl = checksumUrlsByArch.get(entry.architecture);
            if (checksumUrl == null) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.ARCH_MISMATCH, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "No official checksum manifest configured for " + entry.architecture.name(),
                        Collections.list(Collections.enumeration(checksumUrlsByArch.keySet()))
                );
            }
            Set<String> allowed = resolver.buildAllowedDomains(entry);
            OfficialSourceResolver.RedirectFollowResult fetch = resolver.followSafeRedirects(checksumUrl, allowed);
            if (!fetch.ok) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "Official checksum index fetch failed: " + fetch.reason,
                        Collections.singletonList(entry.architecture)
                );
            }
            Map<String, String> hashes = MediaIntegrityVerifier.parseChecksumManifest(fetch.body);
            Map<String, Long> sizes = MediaIntegrityVerifier.parseChecksumSizes(fetch.body);

            String matchedFile = null;
            String matchedHash = null;
            for (Map.Entry<String, String> item : hashes.entrySet()) {
                String fname = item.getKey();
                if (!MediaIntegrityVerifier.isAllowedMediaFilename(fname)) {
                    continue;
                }
                if (fname.toUpperCase(Locale.US).contains("ROOTFS")) {
                    continue;
                }
                if (isoMatchPattern.matcher(fname).matches()) {
                    matchedFile = fname;
                    matchedHash = item.getValue();
                    break;
                }
            }
            if (matchedFile == null) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.MEDIA_UNAVAILABLE, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "No matching bootable " + entry.architecture.name() + " ISO found in official checksum index: " + fetch.finalUrl,
                        Collections.singletonList(entry.architecture)
                );
            }

            String baseDir = fetch.finalUrl.substring(0, fetch.finalUrl.lastIndexOf('/') + 1);
            String candidateUrl = baseDir + matchedFile;
            OfficialSourcePolicy.ValidationResult validated = OfficialSourcePolicy.validateOfficialUrl(candidateUrl, allowed);
            if (!validated.valid || !OfficialSourcePolicy.isDirectMediaUrlPath(validated.normalizedUrl)) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.REJECTED_UNSAFE_SOURCE, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "Resolved ISO URL rejected: " + validated.reason,
                        Collections.singletonList(entry.architecture)
                );
            }

            long size = sizes.containsKey(matchedFile) ? sizes.get(matchedFile) : entry.fileSizeBytes;
            String sha256 = matchedHash.length() == 64 ? matchedHash : "";
            String sha512 = matchedHash.length() == 128 ? matchedHash : "";
            OsCatalogModels.SignatureInfo sig = signatureSuffix.isEmpty()
                    ? entry.signature
                    : new OsCatalogModels.SignatureInfo("PGP", fetch.finalUrl + signatureSuffix, "", "");

            OsCatalogModels.OsMediaEntry updated = new OsCatalogModels.OsMediaEntry(
                    entry.osId, entry.displayName, entry.family, entry.version, entry.releaseChannel,
                    entry.architecture, entry.mediaType, validated.normalizedUrl,
                    entry.officialSourceDomain, entry.officialPortalUrl, entry.mirrors,
                    matchedFile, size, sha256, sha512, sig, entry.bootMode, entry.requirements,
                    entry.releaseDate, entry.eol,
                    OsCatalogModels.SourceVerificationStatus.VERIFIED_OFFICIAL,
                    OsCatalogModels.MediaAvailabilityStatus.AVAILABLE_DIRECT,
                    entry.compatibility, entry.licenseRestricted, entry.notes
            );

            return new OfficialSourceResolver.ResolutionResult(
                    OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL,
                    updated, validated.normalizedUrl, entry.officialPortalUrl,
                    matchedFile, sha256, sha512,
                    "Resolved from official checksum index: " + fetch.finalUrl,
                    Collections.singletonList(entry.architecture)
            );
        }
    }

    /**
     * Parses Alpine Linux's official {@code latest-releases.yaml}, selecting specifically
     * {@code flavor: alpine-virt} ISO (never minirootfs tarball or Raspberry Pi archive).
     */
    public static final class AlpineYamlAdapter implements OfficialSourceAdapter {
        private static final String ARM64_YAML =
                "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64/latest-releases.yaml";
        private static final String X86_64_YAML =
                "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/x86_64/latest-releases.yaml";

        @Override
        public Set<String> getSupportedOsIds() {
            return Collections.singleton("alpine");
        }

        @Override
        public String getAdapterName() {
            return "AlpineYamlAdapter";
        }

        @Override
        public boolean supportsDynamicResolution() {
            return true;
        }

        @Override
        public List<String> getOfficialChecksumUrls(OsCatalogModels.OsMediaEntry entry) {
            String url = yamlUrlFor(entry.architecture);
            return url == null ? Collections.emptyList() : Collections.singletonList(url);
        }

        @Override
        public boolean supports(OsCatalogModels.OsMediaEntry entry) {
            return entry != null && "alpine".equals(entry.osId) && yamlUrlFor(entry.architecture) != null;
        }

        private String yamlUrlFor(OsCatalogModels.CpuArch arch) {
            if (arch == OsCatalogModels.CpuArch.ARM64) return ARM64_YAML;
            if (arch == OsCatalogModels.CpuArch.X86_64) return X86_64_YAML;
            return null;
        }

        @Override
        public OfficialSourceResolver.ResolutionResult resolveDynamic(OsCatalogModels.OsMediaEntry entry,
                                                                      OfficialSourceResolver resolver) throws IOException {
            String yamlUrl = yamlUrlFor(entry.architecture);
            Set<String> allowed = resolver.buildAllowedDomains(entry);
            OfficialSourceResolver.RedirectFollowResult fetch = resolver.followSafeRedirects(yamlUrl, allowed);
            if (!fetch.ok) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "Alpine latest-releases.yaml fetch failed: " + fetch.reason,
                        Collections.singletonList(entry.architecture)
                );
            }

            Map<String, String> parsed = parseVirtEntry(fetch.body);
            if (parsed == null) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.MEDIA_UNAVAILABLE, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "No alpine-virt ISO entry found in latest-releases.yaml",
                        Collections.singletonList(entry.architecture)
                );
            }
            String file = OfficialSourcePolicy.sanitizeMediaFilename(parsed.get("file"));
            if (!MediaIntegrityVerifier.isAllowedMediaFilename(file) || !file.endsWith(".iso")) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.NOT_BOOTABLE_MEDIA, entry, "",
                        entry.officialPortalUrl, file, "", "",
                        "Alpine entry is not a bootable ISO: " + file,
                        Collections.singletonList(entry.architecture)
                );
            }
            String baseDir = fetch.finalUrl.substring(0, fetch.finalUrl.lastIndexOf('/') + 1);
            String isoUrl = baseDir + file;
            OfficialSourcePolicy.ValidationResult v = OfficialSourcePolicy.validateOfficialUrl(isoUrl, allowed);
            if (!v.valid) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.REJECTED_UNSAFE_SOURCE, entry, "",
                        entry.officialPortalUrl, "", "", "", v.reason,
                        Collections.singletonList(entry.architecture)
                );
            }
            long size = -1L;
            try {
                if (parsed.containsKey("size")) size = Long.parseLong(parsed.get("size"));
            } catch (NumberFormatException ignore) { }
            String sha256 = parsed.getOrDefault("sha256", "").toLowerCase(Locale.US);
            String sha512 = parsed.getOrDefault("sha512", "").toLowerCase(Locale.US);
            String ver = parsed.getOrDefault("version", entry.version);
            String date = parsed.getOrDefault("date", entry.releaseDate);
            OsCatalogModels.SignatureInfo sig = new OsCatalogModels.SignatureInfo(
                    "PGP", isoUrl + ".asc", "", "https://alpinelinux.org/keys/");

            OsCatalogModels.OsMediaEntry updated = new OsCatalogModels.OsMediaEntry(
                    entry.osId, entry.displayName, entry.family, ver, entry.releaseChannel,
                    entry.architecture, OsCatalogModels.MediaType.INSTALLER_ISO,
                    v.normalizedUrl, entry.officialSourceDomain, entry.officialPortalUrl,
                    entry.mirrors, file, size, sha256, sha512, sig, entry.bootMode,
                    entry.requirements, date, false,
                    OsCatalogModels.SourceVerificationStatus.VERIFIED_OFFICIAL,
                    OsCatalogModels.MediaAvailabilityStatus.AVAILABLE_DIRECT,
                    entry.compatibility, false, entry.notes
            );
            return new OfficialSourceResolver.ResolutionResult(
                    OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL,
                    updated, v.normalizedUrl, entry.officialPortalUrl,
                    file, sha256, sha512, "Resolved alpine-virt ISO from official latest-releases.yaml",
                    Collections.singletonList(entry.architecture)
            );
        }

        public static Map<String, String> parseVirtEntry(String yaml) {
            if (yaml == null || yaml.isEmpty()) {
                return null;
            }
            String[] docs = yaml.split("(?m)^-\\s+");
            for (String block : docs) {
                Map<String, String> fields = new HashMap<>();
                for (String rawLine : block.split("\\r?\\n")) {
                    String line = rawLine.trim();
                    int colon = line.indexOf(':');
                    if (colon <= 0) continue;
                    String key = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    String val = line.substring(colon + 1).trim();
                    if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
                        val = val.substring(1, val.length() - 1);
                    }
                    fields.put(key, val);
                }
                if ("alpine-virt".equals(fields.get("flavor")) && fields.containsKey("file")) {
                    return fields;
                }
            }
            return null;
        }
    }

    /**
     * Parses Fedora's official {@code https://getfedora.org/releases.json} feed.
     */
    public static final class FedoraJsonAdapter implements OfficialSourceAdapter {
        public static final String RELEASES_JSON_URL = "https://getfedora.org/releases.json";

        @Override
        public Set<String> getSupportedOsIds() {
            return Collections.singleton("fedora");
        }

        @Override
        public String getAdapterName() {
            return "FedoraJsonAdapter";
        }

        @Override
        public boolean supportsDynamicResolution() {
            return true;
        }

        @Override
        public List<String> getOfficialChecksumUrls(OsCatalogModels.OsMediaEntry entry) {
            return Collections.singletonList(RELEASES_JSON_URL);
        }

        @Override
        public boolean supports(OsCatalogModels.OsMediaEntry entry) {
            return entry != null && "fedora".equals(entry.osId)
                    && (entry.architecture == OsCatalogModels.CpuArch.ARM64
                    || entry.architecture == OsCatalogModels.CpuArch.X86_64);
        }

        @Override
        public OfficialSourceResolver.ResolutionResult resolveDynamic(OsCatalogModels.OsMediaEntry entry,
                                                                      OfficialSourceResolver resolver) throws IOException {
            Set<String> allowed = resolver.buildAllowedDomains(entry);
            OfficialSourceResolver.RedirectFollowResult fetch = resolver.followSafeRedirects(RELEASES_JSON_URL, allowed);
            if (!fetch.ok) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "Fedora releases.json fetch failed: " + fetch.reason,
                        Collections.singletonList(entry.architecture)
                );
            }
            String wantArch = entry.architecture == OsCatalogModels.CpuArch.ARM64 ? "aarch64" : "x86_64";
            JSONObject picked;
            try {
                picked = selectBestRelease(fetch.body, wantArch);
            } catch (JSONException ex) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "Failed parsing Fedora releases.json: " + ex.getMessage(),
                        Collections.singletonList(entry.architecture)
                );
            }
            if (picked == null) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.MEDIA_UNAVAILABLE, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "No stable bootable Fedora ISO found for " + wantArch,
                        Collections.singletonList(entry.architecture)
                );
            }
            String link = picked.optString("link", "");
            String sha256 = picked.optString("sha256", "").toLowerCase(Locale.US);
            String ver = picked.optString("version", entry.version);
            OfficialSourcePolicy.ValidationResult v = OfficialSourcePolicy.validateOfficialUrl(link, allowed);
            if (!v.valid || !OfficialSourcePolicy.isDirectMediaUrlPath(v.normalizedUrl)) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.REJECTED_UNSAFE_SOURCE, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "Fedora ISO link rejected: " + v.reason,
                        Collections.singletonList(entry.architecture)
                );
            }
            String fileName = OfficialSourcePolicy.sanitizeMediaFilename(
                    v.normalizedUrl.substring(v.normalizedUrl.lastIndexOf('/') + 1));
            OsCatalogModels.OsMediaEntry updated = new OsCatalogModels.OsMediaEntry(
                    entry.osId, entry.displayName, entry.family, ver, "stable",
                    entry.architecture, OsCatalogModels.MediaType.NETINSTALL_ISO,
                    v.normalizedUrl, entry.officialSourceDomain, entry.officialPortalUrl,
                    entry.mirrors, fileName, entry.fileSizeBytes, sha256, "",
                    entry.signature, entry.bootMode, entry.requirements, entry.releaseDate, false,
                    OsCatalogModels.SourceVerificationStatus.VERIFIED_OFFICIAL,
                    OsCatalogModels.MediaAvailabilityStatus.AVAILABLE_DIRECT,
                    entry.compatibility, false, entry.notes
            );
            return new OfficialSourceResolver.ResolutionResult(
                    OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL,
                    updated, v.normalizedUrl, entry.officialPortalUrl, fileName, sha256, "",
                    "Resolved stable Fedora ISO from official releases.json",
                    Collections.singletonList(entry.architecture)
            );
        }

        public static JSONObject selectBestRelease(String jsonBody, String wantArch) throws JSONException {
            JSONArray arr = new JSONArray(jsonBody);
            JSONObject best = null;
            int bestScore = -1;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String ver = obj.optString("version", "");
                if (ver.toLowerCase(Locale.US).contains("beta") || ver.toLowerCase(Locale.US).contains("rawhide")) {
                    continue;
                }
                if (!wantArch.equalsIgnoreCase(obj.optString("arch", ""))) continue;
                String link = obj.optString("link", "");
                if (!link.toLowerCase(Locale.US).endsWith(".iso")) continue;
                String sha = obj.optString("sha256", "");
                if (!MediaIntegrityVerifier.isValidSha256Hex(sha)) continue;

                int score = 1;
                String variant = obj.optString("variant", "").toLowerCase(Locale.US);
                if (variant.contains("server")) score += 4;
                if (link.toLowerCase(Locale.US).contains("netinst")) score += 3;
                if (score > bestScore) {
                    bestScore = score;
                    best = obj;
                }
            }
            return best;
        }
    }

    /**
     * Parses Gentoo's PGP-signed {@code latest-install-<arch>-minimal.txt} autobuild pointer.
     */
    public static final class GentooAutobuildAdapter implements OfficialSourceAdapter {
        private static final String ARM64_URL =
                "https://distfiles.gentoo.org/releases/arm64/autobuilds/latest-install-arm64-minimal.txt";
        private static final String AMD64_URL =
                "https://distfiles.gentoo.org/releases/amd64/autobuilds/latest-install-amd64-minimal.txt";
        private static final Pattern LINE_PATTERN =
                Pattern.compile("^([0-9TZ]+/[A-Za-z0-9._-]+\\.iso)\\s+(\\d+)\\s*$");

        @Override
        public Set<String> getSupportedOsIds() {
            return Collections.singleton("gentoo");
        }

        @Override
        public String getAdapterName() {
            return "GentooAutobuildAdapter";
        }

        @Override
        public boolean supportsDynamicResolution() {
            return true;
        }

        @Override
        public List<String> getOfficialChecksumUrls(OsCatalogModels.OsMediaEntry entry) {
            String url = urlFor(entry.architecture);
            return url == null ? Collections.emptyList() : Collections.singletonList(url);
        }

        @Override
        public boolean supports(OsCatalogModels.OsMediaEntry entry) {
            return entry != null && "gentoo".equals(entry.osId) && urlFor(entry.architecture) != null;
        }

        private String urlFor(OsCatalogModels.CpuArch arch) {
            if (arch == OsCatalogModels.CpuArch.ARM64) return ARM64_URL;
            if (arch == OsCatalogModels.CpuArch.X86_64) return AMD64_URL;
            return null;
        }

        @Override
        public OfficialSourceResolver.ResolutionResult resolveDynamic(OsCatalogModels.OsMediaEntry entry,
                                                                      OfficialSourceResolver resolver) throws IOException {
            String ptrUrl = urlFor(entry.architecture);
            Set<String> allowed = resolver.buildAllowedDomains(entry);
            OfficialSourceResolver.RedirectFollowResult fetch = resolver.followSafeRedirects(ptrUrl, allowed);
            if (!fetch.ok) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.RESOLUTION_ERROR, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "Gentoo autobuild pointer fetch failed: " + fetch.reason,
                        Collections.singletonList(entry.architecture)
                );
            }
            String relPath = null;
            long size = -1L;
            for (String raw : fetch.body.split("\\r?\\n")) {
                Matcher m = LINE_PATTERN.matcher(raw.trim());
                if (m.matches()) {
                    relPath = m.group(1);
                    size = Long.parseLong(m.group(2));
                    break;
                }
            }
            if (relPath == null) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.MEDIA_UNAVAILABLE, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        "No minimal install ISO entry found in Gentoo autobuild pointer",
                        Collections.singletonList(entry.architecture)
                );
            }
            String baseDir = fetch.finalUrl.substring(0, fetch.finalUrl.lastIndexOf('/') + 1);
            String isoUrl = baseDir + relPath;
            OfficialSourcePolicy.ValidationResult v = OfficialSourcePolicy.validateOfficialUrl(isoUrl, allowed);
            if (!v.valid || !OfficialSourcePolicy.isDirectMediaUrlPath(v.normalizedUrl)) {
                return new OfficialSourceResolver.ResolutionResult(
                        OfficialSourceResolver.ResolutionStatus.REJECTED_UNSAFE_SOURCE, entry, "",
                        entry.officialPortalUrl, "", "", "", v.reason,
                        Collections.singletonList(entry.architecture)
                );
            }
            String fileName = OfficialSourcePolicy.sanitizeMediaFilename(relPath);
            // Attempt to fetch companion .DIGESTS file for official SHA-512
            String sha512 = "";
            String sha256 = "";
            OfficialSourceResolver.RedirectFollowResult digestsFetch =
                    resolver.followSafeRedirects(v.normalizedUrl + ".DIGESTS", allowed);
            if (digestsFetch.ok) {
                Map<String, String> parsed = MediaIntegrityVerifier.parseChecksumManifest(digestsFetch.body);
                String h = parsed.get(fileName);
                if (h != null) {
                    if (h.length() == 512 / 4) sha512 = h;
                    else if (h.length() == 64) sha256 = h;
                }
            }
            OsCatalogModels.SignatureInfo sig = new OsCatalogModels.SignatureInfo(
                    "PGP", v.normalizedUrl + ".DIGESTS", "", "");
            OsCatalogModels.OsMediaEntry updated = new OsCatalogModels.OsMediaEntry(
                    entry.osId, entry.displayName, entry.family, entry.version, entry.releaseChannel,
                    entry.architecture, OsCatalogModels.MediaType.INSTALLER_ISO,
                    v.normalizedUrl, entry.officialSourceDomain, entry.officialPortalUrl,
                    entry.mirrors, fileName, size, sha256, sha512, sig, entry.bootMode,
                    entry.requirements, entry.releaseDate, false,
                    OsCatalogModels.SourceVerificationStatus.VERIFIED_OFFICIAL,
                    OsCatalogModels.MediaAvailabilityStatus.AVAILABLE_DIRECT,
                    entry.compatibility, false, entry.notes
            );
            return new OfficialSourceResolver.ResolutionResult(
                    OfficialSourceResolver.ResolutionStatus.RESOLVED_DIRECT_OFFICIAL,
                    updated, v.normalizedUrl, entry.officialPortalUrl, fileName, sha256, sha512,
                    "Resolved Gentoo minimal install ISO from official autobuild pointer",
                    Collections.singletonList(entry.architecture)
            );
        }
    }

    public static Set<String> windowsOsIds() {
        Set<String> s = new LinkedHashSet<>();
        s.add("windows7");
        s.add("windows8");
        s.add("windows81");
        s.add("windows10");
        s.add("windows11");
        return s;
    }

    public static Map<OsCatalogModels.CpuArch, String> mapOf(OsCatalogModels.CpuArch k1, String v1) {
        Map<OsCatalogModels.CpuArch, String> m = new HashMap<>();
        m.put(k1, v1);
        return m;
    }

    public static Map<OsCatalogModels.CpuArch, String> mapOf(OsCatalogModels.CpuArch k1, String v1,
                                                             OsCatalogModels.CpuArch k2, String v2) {
        Map<OsCatalogModels.CpuArch, String> m = new HashMap<>();
        m.put(k1, v1);
        m.put(k2, v2);
        return m;
    }
}
