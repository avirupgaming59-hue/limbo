/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Structured metadata models for the universal OS catalog and installation-media
 * discovery foundation. Designed to serialize cleanly with org.json without adding
 * third-party dependencies or cloud ISO hosting.
 */
public final class OsCatalogModels {

    public static final int CURRENT_SCHEMA_VERSION = 1;

    private OsCatalogModels() {
    }

    public enum OsFamily {
        LINUX,
        WINDOWS,
        BSD,
        REACTOS,
        HAIKU,
        DOS,
        ANDROID_X86,
        OTHER;

        public static OsFamily fromString(String value) {
            if (value == null || value.trim().isEmpty()) {
                return OTHER;
            }
            String norm = value.trim().toUpperCase(Locale.US).replace('-', '_').replace(' ', '_');
            try {
                return OsFamily.valueOf(norm);
            } catch (IllegalArgumentException ex) {
                return OTHER;
            }
        }
    }

    public enum CpuArch {
        ARM64("aarch64"),
        X86_64("amd64"),
        X86("i386"),
        ARM32("armhf"),
        UNKNOWN("unknown");

        public final String canonicalAlias;

        CpuArch(String canonicalAlias) {
            this.canonicalAlias = canonicalAlias;
        }

        public static CpuArch fromString(String value) {
            if (value == null || value.trim().isEmpty()) {
                return UNKNOWN;
            }
            String norm = value.trim().toLowerCase(Locale.US);
            switch (norm) {
                case "arm64":
                case "aarch64":
                case "arm64-v8a":
                case "arm64/aarch64":
                    return ARM64;
                case "x86_64":
                case "x86-64":
                case "amd64":
                case "x64":
                    return X86_64;
                case "x86":
                case "i386":
                case "i486":
                case "i586":
                case "i686":
                case "ia32":
                    return X86;
                case "arm":
                case "arm32":
                case "armhf":
                case "armv7":
                case "armeabi-v7a":
                    return ARM32;
                default:
                    return UNKNOWN;
            }
        }

        /**
         * Strict architecture matching. Never silently substitutes an incompatible architecture.
         */
        public boolean matchesExactly(CpuArch other) {
            return other != null && this != UNKNOWN && this == other;
        }
    }

    public enum MediaType {
        INSTALLER_ISO(true),
        LIVE_ISO(true),
        NETINSTALL_ISO(true),
        PREINSTALLED_DISK_IMAGE(true),
        OTHER_OFFICIAL_MEDIA(true),
        /**
         * Explicitly separate from bootable installation ISOs so a root filesystem
         * tarball is never misclassified as bootable install media.
         */
        ROOTFS_ARCHIVE_NOT_BOOTABLE(false);

        private final boolean bootableInstallMedia;

        MediaType(boolean bootableInstallMedia) {
            this.bootableInstallMedia = bootableInstallMedia;
        }

        public boolean isBootableInstallMedia() {
            return bootableInstallMedia;
        }

        public static MediaType fromString(String value) {
            if (value == null || value.trim().isEmpty()) {
                return OTHER_OFFICIAL_MEDIA;
            }
            String norm = value.trim().toUpperCase(Locale.US).replace('-', '_').replace(' ', '_');
            try {
                return MediaType.valueOf(norm);
            } catch (IllegalArgumentException ex) {
                if (norm.contains("ROOTFS") || norm.contains("TARBALL")) {
                    return ROOTFS_ARCHIVE_NOT_BOOTABLE;
                }
                return OTHER_OFFICIAL_MEDIA;
            }
        }
    }

    public enum BootMode {
        UEFI,
        LEGACY_BIOS,
        UEFI_OR_BIOS,
        DIRECT_KERNEL,
        UNKNOWN;

        public static BootMode fromString(String value) {
            if (value == null || value.trim().isEmpty()) {
                return UNKNOWN;
            }
            String norm = value.trim().toUpperCase(Locale.US).replace('-', '_').replace(' ', '_');
            try {
                return BootMode.valueOf(norm);
            } catch (IllegalArgumentException ex) {
                return UNKNOWN;
            }
        }
    }

    public enum SourceVerificationStatus {
        VERIFIED_OFFICIAL,
        VERIFIED_MIRROR,
        OFFICIAL_PORTAL_ONLY,
        LICENSE_RESTRICTED,
        UNVERIFIED,
        REJECTED;

        public static SourceVerificationStatus fromString(String value) {
            if (value == null || value.trim().isEmpty()) {
                return UNVERIFIED;
            }
            String norm = value.trim().toUpperCase(Locale.US).replace('-', '_').replace(' ', '_');
            try {
                return SourceVerificationStatus.valueOf(norm);
            } catch (IllegalArgumentException ex) {
                return UNVERIFIED;
            }
        }
    }

    public enum MediaAvailabilityStatus {
        AVAILABLE_DIRECT,
        REQUIRES_DYNAMIC_RESOLUTION,
        PORTAL_ONLY_MANUAL,
        UNAVAILABLE,
        EOL_ARCHIVED;

        public static MediaAvailabilityStatus fromString(String value) {
            if (value == null || value.trim().isEmpty()) {
                return UNAVAILABLE;
            }
            String norm = value.trim().toUpperCase(Locale.US).replace('-', '_').replace(' ', '_');
            try {
                return MediaAvailabilityStatus.valueOf(norm);
            } catch (IllegalArgumentException ex) {
                return UNAVAILABLE;
            }
        }
    }

    public enum CompatibilityLevel {
        VERIFIED,
        COMPATIBLE_UNTESTED,
        PARTIAL,
        INCOMPATIBLE,
        UNKNOWN;

        public static CompatibilityLevel fromString(String value) {
            if (value == null || value.trim().isEmpty()) {
                return UNKNOWN;
            }
            String norm = value.trim().toUpperCase(Locale.US).replace('-', '_').replace(' ', '_');
            try {
                return CompatibilityLevel.valueOf(norm);
            } catch (IllegalArgumentException ex) {
                return UNKNOWN;
            }
        }
    }

    public static final class MirrorInfo {
        public final String name;
        public final String baseUrl;
        public final String region;
        public final boolean official;
        public final boolean verified;

        public MirrorInfo(String name, String baseUrl, String region, boolean official, boolean verified) {
            this.name = safeStr(name);
            this.baseUrl = safeStr(baseUrl);
            this.region = safeStr(region);
            this.official = official;
            this.verified = verified;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("name", name);
            obj.put("baseUrl", baseUrl);
            obj.put("region", region);
            obj.put("official", official);
            obj.put("verified", verified);
            return obj;
        }

        public static MirrorInfo fromJson(JSONObject obj) {
            return new MirrorInfo(
                    obj.optString("name", ""),
                    obj.optString("baseUrl", ""),
                    obj.optString("region", "global"),
                    obj.optBoolean("official", false),
                    obj.optBoolean("verified", false)
            );
        }
    }

    public static final class SignatureInfo {
        public final String format;
        public final String signatureUrl;
        public final String keyFingerprint;
        public final String keyUrl;

        public SignatureInfo(String format, String signatureUrl, String keyFingerprint, String keyUrl) {
            this.format = safeStr(format);
            this.signatureUrl = safeStr(signatureUrl);
            this.keyFingerprint = safeStr(keyFingerprint);
            this.keyUrl = safeStr(keyUrl);
        }

        public boolean hasSignatureMetadata() {
            return !signatureUrl.isEmpty() || !keyFingerprint.isEmpty();
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("format", format);
            obj.put("signatureUrl", signatureUrl);
            obj.put("keyFingerprint", keyFingerprint);
            obj.put("keyUrl", keyUrl);
            return obj;
        }

        public static SignatureInfo fromJson(JSONObject obj) {
            if (obj == null) {
                return null;
            }
            return new SignatureInfo(
                    obj.optString("format", ""),
                    obj.optString("signatureUrl", ""),
                    obj.optString("keyFingerprint", ""),
                    obj.optString("keyUrl", "")
            );
        }
    }

    public static final class ResourceRequirements {
        public final int minRamMb;
        public final long minDiskMb;
        public final int minCpuCores;

        public ResourceRequirements(int minRamMb, long minDiskMb, int minCpuCores) {
            this.minRamMb = Math.max(0, minRamMb);
            this.minDiskMb = Math.max(0L, minDiskMb);
            this.minCpuCores = Math.max(0, minCpuCores);
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("minRamMb", minRamMb);
            obj.put("minDiskMb", minDiskMb);
            obj.put("minCpuCores", minCpuCores);
            return obj;
        }

        public static ResourceRequirements fromJson(JSONObject obj) {
            if (obj == null) {
                return new ResourceRequirements(0, 0L, 0);
            }
            return new ResourceRequirements(
                    obj.optInt("minRamMb", 0),
                    obj.optLong("minDiskMb", 0L),
                    obj.optInt("minCpuCores", 0)
            );
        }
    }

    /**
     * Tracks media availability, architecture compatibility, QEMU machine compatibility,
     * firmware compatibility, installer boot compatibility, and installation verification
     * completely independently.
     */
    public static final class CompatibilityMatrix {
        public final boolean mediaAvailable;
        public final CompatibilityLevel architectureCompatible;
        public final CompatibilityLevel qemuMachineCompatibility;
        public final CompatibilityLevel firmwareCompatibility;
        public final CompatibilityLevel installerBootCompatibility;
        public final boolean installationVerified;
        public final String recommendedMachine;
        public final String recommendedCpuModel;
        public final String recommendedFirmware;
        public final String notes;

        public CompatibilityMatrix(boolean mediaAvailable,
                                   CompatibilityLevel architectureCompatible,
                                   CompatibilityLevel qemuMachineCompatibility,
                                   CompatibilityLevel firmwareCompatibility,
                                   CompatibilityLevel installerBootCompatibility,
                                   boolean installationVerified,
                                   String recommendedMachine,
                                   String recommendedCpuModel,
                                   String recommendedFirmware,
                                   String notes) {
            this.mediaAvailable = mediaAvailable;
            this.architectureCompatible = architectureCompatible == null ? CompatibilityLevel.UNKNOWN : architectureCompatible;
            this.qemuMachineCompatibility = qemuMachineCompatibility == null ? CompatibilityLevel.UNKNOWN : qemuMachineCompatibility;
            this.firmwareCompatibility = firmwareCompatibility == null ? CompatibilityLevel.UNKNOWN : firmwareCompatibility;
            this.installerBootCompatibility = installerBootCompatibility == null ? CompatibilityLevel.UNKNOWN : installerBootCompatibility;
            this.installationVerified = installationVerified;
            this.recommendedMachine = safeStr(recommendedMachine);
            this.recommendedCpuModel = safeStr(recommendedCpuModel);
            this.recommendedFirmware = safeStr(recommendedFirmware);
            this.notes = safeStr(notes);
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("mediaAvailable", mediaAvailable);
            obj.put("architectureCompatible", architectureCompatible.name());
            obj.put("qemuMachineCompatibility", qemuMachineCompatibility.name());
            obj.put("firmwareCompatibility", firmwareCompatibility.name());
            obj.put("installerBootCompatibility", installerBootCompatibility.name());
            obj.put("installationVerified", installationVerified);
            obj.put("recommendedMachine", recommendedMachine);
            obj.put("recommendedCpuModel", recommendedCpuModel);
            obj.put("recommendedFirmware", recommendedFirmware);
            obj.put("notes", notes);
            return obj;
        }

        public static CompatibilityMatrix fromJson(JSONObject obj) {
            if (obj == null) {
                return new CompatibilityMatrix(
                        false,
                        CompatibilityLevel.UNKNOWN,
                        CompatibilityLevel.UNKNOWN,
                        CompatibilityLevel.UNKNOWN,
                        CompatibilityLevel.UNKNOWN,
                        false,
                        "", "", "", ""
                );
            }
            return new CompatibilityMatrix(
                    obj.optBoolean("mediaAvailable", false),
                    CompatibilityLevel.fromString(obj.optString("architectureCompatible", "UNKNOWN")),
                    CompatibilityLevel.fromString(obj.optString("qemuMachineCompatibility", "UNKNOWN")),
                    CompatibilityLevel.fromString(obj.optString("firmwareCompatibility", "UNKNOWN")),
                    CompatibilityLevel.fromString(obj.optString("installerBootCompatibility", "UNKNOWN")),
                    obj.optBoolean("installationVerified", false),
                    obj.optString("recommendedMachine", ""),
                    obj.optString("recommendedCpuModel", ""),
                    obj.optString("recommendedFirmware", ""),
                    obj.optString("notes", "")
            );
        }
    }

    public static final class OsMediaEntry {
        public final String osId;
        public final String displayName;
        public final OsFamily family;
        public final String version;
        public final String releaseChannel;
        public final CpuArch architecture;
        public final MediaType mediaType;
        public final String downloadUrl;
        public final String officialSourceDomain;
        public final String officialPortalUrl;
        public final List<MirrorInfo> mirrors;
        public final String fileName;
        public final long fileSizeBytes;
        public final String sha256;
        public final String sha512;
        public final SignatureInfo signature;
        public final BootMode bootMode;
        public final ResourceRequirements requirements;
        public final String releaseDate;
        public final boolean eol;
        public final SourceVerificationStatus sourceVerification;
        public final MediaAvailabilityStatus mediaAvailability;
        public final CompatibilityMatrix compatibility;
        public final boolean licenseRestricted;
        public final String notes;

        public OsMediaEntry(String osId,
                            String displayName,
                            OsFamily family,
                            String version,
                            String releaseChannel,
                            CpuArch architecture,
                            MediaType mediaType,
                            String downloadUrl,
                            String officialSourceDomain,
                            String officialPortalUrl,
                            List<MirrorInfo> mirrors,
                            String fileName,
                            long fileSizeBytes,
                            String sha256,
                            String sha512,
                            SignatureInfo signature,
                            BootMode bootMode,
                            ResourceRequirements requirements,
                            String releaseDate,
                            boolean eol,
                            SourceVerificationStatus sourceVerification,
                            MediaAvailabilityStatus mediaAvailability,
                            CompatibilityMatrix compatibility,
                            boolean licenseRestricted,
                            String notes) {
            this.osId = requireNonEmpty(osId, "osId").toLowerCase(Locale.US);
            this.displayName = requireNonEmpty(displayName, "displayName");
            this.family = family == null ? OsFamily.OTHER : family;
            this.version = safeStr(version);
            this.releaseChannel = safeStr(releaseChannel).isEmpty() ? "stable" : releaseChannel.trim().toLowerCase(Locale.US);
            this.architecture = architecture == null ? CpuArch.UNKNOWN : architecture;
            this.mediaType = mediaType == null ? MediaType.OTHER_OFFICIAL_MEDIA : mediaType;
            this.downloadUrl = safeStr(downloadUrl);
            this.officialSourceDomain = safeStr(officialSourceDomain).toLowerCase(Locale.US);
            this.officialPortalUrl = safeStr(officialPortalUrl);
            this.mirrors = mirrors == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(mirrors));
            this.fileName = safeStr(fileName);
            this.fileSizeBytes = Math.max(-1L, fileSizeBytes);
            this.sha256 = normalizeHex(sha256);
            this.sha512 = normalizeHex(sha512);
            this.signature = signature;
            this.bootMode = bootMode == null ? BootMode.UNKNOWN : bootMode;
            this.requirements = requirements == null ? new ResourceRequirements(0, 0L, 0) : requirements;
            this.releaseDate = safeStr(releaseDate);
            this.eol = eol;
            this.sourceVerification = sourceVerification == null ? SourceVerificationStatus.UNVERIFIED : sourceVerification;
            this.mediaAvailability = mediaAvailability == null ? MediaAvailabilityStatus.UNAVAILABLE : mediaAvailability;
            this.compatibility = compatibility == null ? CompatibilityMatrix.fromJson(null) : compatibility;
            this.licenseRestricted = licenseRestricted;
            this.notes = safeStr(notes);
        }

        public boolean hasDirectDownloadUrl() {
            return !downloadUrl.isEmpty();
        }

        public boolean hasVerifiedChecksumMetadata() {
            return sha256.length() == 64 || sha512.length() == 128;
        }

        public Set<String> getAllowedDomains() {
            Set<String> domains = new LinkedHashSet<>();
            if (!officialSourceDomain.isEmpty()) {
                domains.add(officialSourceDomain);
            }
            for (MirrorInfo mirror : mirrors) {
                if (mirror.official && mirror.verified && !mirror.baseUrl.isEmpty()) {
                    String host = OfficialSourcePolicy.extractHost(mirror.baseUrl);
                    if (!host.isEmpty()) {
                        domains.add(host);
                    }
                }
            }
            return domains;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("osId", osId);
            obj.put("displayName", displayName);
            obj.put("family", family.name());
            obj.put("version", version);
            obj.put("releaseChannel", releaseChannel);
            obj.put("architecture", architecture.name());
            obj.put("mediaType", mediaType.name());
            obj.put("downloadUrl", downloadUrl);
            obj.put("officialSourceDomain", officialSourceDomain);
            obj.put("officialPortalUrl", officialPortalUrl);
            JSONArray mirrorsArr = new JSONArray();
            for (MirrorInfo m : mirrors) {
                mirrorsArr.put(m.toJson());
            }
            obj.put("mirrors", mirrorsArr);
            obj.put("fileName", fileName);
            obj.put("fileSizeBytes", fileSizeBytes);
            obj.put("sha256", sha256);
            obj.put("sha512", sha512);
            if (signature != null) {
                obj.put("signature", signature.toJson());
            }
            obj.put("bootMode", bootMode.name());
            obj.put("requirements", requirements.toJson());
            obj.put("releaseDate", releaseDate);
            obj.put("eol", eol);
            obj.put("sourceVerification", sourceVerification.name());
            obj.put("mediaAvailability", mediaAvailability.name());
            obj.put("compatibility", compatibility.toJson());
            obj.put("licenseRestricted", licenseRestricted);
            obj.put("notes", notes);
            return obj;
        }

        public static OsMediaEntry fromJson(JSONObject obj) throws JSONException {
            String osId = obj.getString("osId");
            String displayName = obj.getString("displayName");
            List<MirrorInfo> mirrorList = new ArrayList<>();
            JSONArray mirrorsArr = obj.optJSONArray("mirrors");
            if (mirrorsArr != null) {
                for (int i = 0; i < mirrorsArr.length(); i++) {
                    JSONObject mObj = mirrorsArr.optJSONObject(i);
                    if (mObj != null) {
                        mirrorList.add(MirrorInfo.fromJson(mObj));
                    }
                }
            }
            return new OsMediaEntry(
                    osId,
                    displayName,
                    OsFamily.fromString(obj.optString("family", "OTHER")),
                    obj.optString("version", ""),
                    obj.optString("releaseChannel", "stable"),
                    CpuArch.fromString(obj.optString("architecture", "UNKNOWN")),
                    MediaType.fromString(obj.optString("mediaType", "OTHER_OFFICIAL_MEDIA")),
                    obj.optString("downloadUrl", ""),
                    obj.optString("officialSourceDomain", ""),
                    obj.optString("officialPortalUrl", ""),
                    mirrorList,
                    obj.optString("fileName", ""),
                    obj.optLong("fileSizeBytes", -1L),
                    obj.optString("sha256", ""),
                    obj.optString("sha512", ""),
                    SignatureInfo.fromJson(obj.optJSONObject("signature")),
                    BootMode.fromString(obj.optString("bootMode", "UNKNOWN")),
                    ResourceRequirements.fromJson(obj.optJSONObject("requirements")),
                    obj.optString("releaseDate", ""),
                    obj.optBoolean("eol", false),
                    SourceVerificationStatus.fromString(obj.optString("sourceVerification", "UNVERIFIED")),
                    MediaAvailabilityStatus.fromString(obj.optString("mediaAvailability", "UNAVAILABLE")),
                    CompatibilityMatrix.fromJson(obj.optJSONObject("compatibility")),
                    obj.optBoolean("licenseRestricted", false),
                    obj.optString("notes", "")
            );
        }
    }

    public static final class OsCatalogDocument {
        public final int schemaVersion;
        public final String catalogUpdatedAt;
        public final String policyNote;
        public final List<OsMediaEntry> entries;

        public OsCatalogDocument(int schemaVersion, String catalogUpdatedAt, String policyNote, List<OsMediaEntry> entries) {
            this.schemaVersion = schemaVersion;
            this.catalogUpdatedAt = safeStr(catalogUpdatedAt);
            this.policyNote = safeStr(policyNote);
            this.entries = entries == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(entries));
        }

        public static OsCatalogDocument parse(String jsonText) throws JSONException {
            if (jsonText == null || jsonText.trim().isEmpty()) {
                throw new JSONException("Catalog JSON is empty");
            }
            JSONObject root = new JSONObject(jsonText);
            int schema = root.optInt("schemaVersion", -1);
            if (schema <= 0) {
                throw new JSONException("Missing or invalid schemaVersion");
            }
            if (schema > CURRENT_SCHEMA_VERSION) {
                throw new JSONException("Unsupported catalog schemaVersion: " + schema);
            }
            String updatedAt = root.optString("catalogUpdatedAt", "");
            String policyNote = root.optString("policyNote", "");
            JSONArray arr = root.getJSONArray("entries");
            List<OsMediaEntry> parsed = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                parsed.add(OsMediaEntry.fromJson(arr.getJSONObject(i)));
            }
            return new OsCatalogDocument(schema, updatedAt, policyNote, parsed);
        }

        public JSONObject toJson() throws JSONException {
            JSONObject root = new JSONObject();
            root.put("schemaVersion", schemaVersion);
            root.put("catalogUpdatedAt", catalogUpdatedAt);
            root.put("policyNote", policyNote);
            JSONArray arr = new JSONArray();
            for (OsMediaEntry e : entries) {
                arr.put(e.toJson());
            }
            root.put("entries", arr);
            return root;
        }

        public List<OsMediaEntry> findByOsId(String osId) {
            if (osId == null || osId.trim().isEmpty()) {
                return Collections.emptyList();
            }
            String needle = osId.trim().toLowerCase(Locale.US);
            List<OsMediaEntry> matches = new ArrayList<>();
            for (OsMediaEntry e : entries) {
                if (e.osId.equals(needle)) {
                    matches.add(e);
                }
            }
            return matches;
        }

        public List<OsMediaEntry> findByFamily(OsFamily family) {
            List<OsMediaEntry> matches = new ArrayList<>();
            for (OsMediaEntry e : entries) {
                if (e.family == family) {
                    matches.add(e);
                }
            }
            return matches;
        }

        /**
         * Returns entries strictly matching OS ID, optional version, and exact CPU architecture.
         * Never substitutes a different architecture.
         */
        public List<OsMediaEntry> findMatching(String osId, String version, CpuArch targetArch) {
            List<OsMediaEntry> matches = new ArrayList<>();
            if (osId == null || targetArch == null || targetArch == CpuArch.UNKNOWN) {
                return matches;
            }
            String idNeedle = osId.trim().toLowerCase(Locale.US);
            String verNeedle = version == null ? "" : version.trim().toLowerCase(Locale.US);
            for (OsMediaEntry e : entries) {
                if (!e.osId.equals(idNeedle)) {
                    continue;
                }
                if (!verNeedle.isEmpty() && !e.version.toLowerCase(Locale.US).equals(verNeedle)) {
                    continue;
                }
                if (e.architecture.matchesExactly(targetArch)) {
                    matches.add(e);
                }
            }
            return matches;
        }

        public Set<CpuArch> getDeclaredArchitectures(String osId, String version) {
            Set<CpuArch> archs = new LinkedHashSet<>();
            String idNeedle = osId == null ? "" : osId.trim().toLowerCase(Locale.US);
            String verNeedle = version == null ? "" : version.trim().toLowerCase(Locale.US);
            for (OsMediaEntry e : entries) {
                if (!e.osId.equals(idNeedle)) {
                    continue;
                }
                if (!verNeedle.isEmpty() && !e.version.toLowerCase(Locale.US).equals(verNeedle)) {
                    continue;
                }
                archs.add(e.architecture);
            }
            return archs;
        }

        public Set<String> getDistinctOsIds() {
            Set<String> ids = new LinkedHashSet<>();
            for (OsMediaEntry e : entries) {
                ids.add(e.osId);
            }
            return ids;
        }
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String requireNonEmpty(String s, String field) {
        String cleaned = safeStr(s);
        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be empty");
        }
        return cleaned;
    }

    private static String normalizeHex(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().toLowerCase(Locale.US);
    }

    public static boolean isSameEntryIdentity(OsMediaEntry a, OsMediaEntry b) {
        if (a == null || b == null) {
            return false;
        }
        return Objects.equals(a.osId, b.osId)
                && Objects.equals(a.version, b.version)
                && a.architecture == b.architecture
                && a.mediaType == b.mediaType;
    }
}
