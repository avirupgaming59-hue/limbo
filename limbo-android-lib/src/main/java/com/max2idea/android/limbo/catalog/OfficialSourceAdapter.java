/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Modular adapter contract for official OS release metadata, checksum manifests,
 * mirror directories, and verified download-endpoint resolution.
 *
 * <p>Adapters MUST NEVER invent unverified URLs, substitute incompatible architectures,
 * or accept untrusted/cloud-hosted ISO endpoints.
 */
public interface OfficialSourceAdapter extends OfficialSourceResolver.DynamicSourceStrategy {

    /** Canonical OS IDs handled by this adapter (lowercase). */
    Set<String> getSupportedOsIds();

    /** Human-readable adapter name for diagnostics and logging. */
    String getAdapterName();

    /** Whether this adapter implements live metadata resolution (vs portal-only/restricted). */
    boolean supportsDynamicResolution();

    /** Returns official checksum URL(s) associated with an entry when known. */
    List<String> getOfficialChecksumUrls(OsCatalogModels.OsMediaEntry entry);

    /**
     * Validated download specification passed to {@link ResumableIsoDownloader}.
     */
    final class DownloadSpec {
        public final String recordId;
        public final String osId;
        public final String displayName;
        public final String version;
        public final OsCatalogModels.CpuArch mediaArchitecture;
        public final OsCatalogModels.CpuArch requestedGuestArchitecture;
        public final OsCatalogModels.MediaType mediaType;
        public final String directDownloadUrl;
        public final String fileName;
        public final long expectedSizeBytes;
        public final String expectedSha256;
        public final String expectedSha512;
        public final String checksumSourceUrl;
        public final OsCatalogModels.SignatureInfo signatureInfo;
        public final Set<String> allowedDomains;

        public DownloadSpec(String recordId,
                            String osId,
                            String displayName,
                            String version,
                            OsCatalogModels.CpuArch mediaArchitecture,
                            OsCatalogModels.CpuArch requestedGuestArchitecture,
                            OsCatalogModels.MediaType mediaType,
                            String directDownloadUrl,
                            String fileName,
                            long expectedSizeBytes,
                            String expectedSha256,
                            String expectedSha512,
                            String checksumSourceUrl,
                            OsCatalogModels.SignatureInfo signatureInfo,
                            Set<String> allowedDomains) {
            this.recordId = recordId;
            this.osId = osId;
            this.displayName = displayName;
            this.version = version;
            this.mediaArchitecture = mediaArchitecture;
            this.requestedGuestArchitecture = requestedGuestArchitecture;
            this.mediaType = mediaType;
            this.directDownloadUrl = directDownloadUrl;
            this.fileName = fileName;
            this.expectedSizeBytes = expectedSizeBytes;
            this.expectedSha256 = expectedSha256 == null ? "" : expectedSha256;
            this.expectedSha512 = expectedSha512 == null ? "" : expectedSha512;
            this.checksumSourceUrl = checksumSourceUrl == null ? "" : checksumSourceUrl;
            this.signatureInfo = signatureInfo;
            this.allowedDomains = allowedDomains == null
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(allowedDomains));
        }

        public static DownloadSpec fromResolution(OfficialSourceResolver.ResolutionResult resolution,
                                                  OsCatalogModels.CpuArch requestedGuestArch,
                                                  Set<String> allowedDomains) {
            if (resolution == null || !resolution.isDownloadable() || resolution.entry == null) {
                throw new IllegalArgumentException("Cannot build DownloadSpec from non-downloadable resolution");
            }
            if (!resolution.entry.architecture.matchesExactly(requestedGuestArch)) {
                throw new IllegalArgumentException("Media architecture " + resolution.entry.architecture
                        + " does not match requested guest architecture " + requestedGuestArch);
            }
            if (!OfficialSourcePolicy.isDirectMediaUrlPath(resolution.resolvedUrl)) {
                throw new IllegalArgumentException("Resolved URL does not look like a direct OS media file: "
                        + resolution.resolvedUrl);
            }
            String safeRecordId = (resolution.entry.osId + "_" + resolution.entry.version + "_"
                    + resolution.entry.architecture.name() + "_" + resolution.entry.mediaType.name())
                    .toLowerCase(java.util.Locale.US)
                    .replaceAll("[^a-z0-9._-]", "_");
            return new DownloadSpec(
                    safeRecordId,
                    resolution.entry.osId,
                    resolution.entry.displayName,
                    resolution.entry.version,
                    resolution.entry.architecture,
                    requestedGuestArch,
                    resolution.entry.mediaType,
                    resolution.resolvedUrl,
                    resolution.resolvedFileName,
                    resolution.entry.fileSizeBytes,
                    resolution.sha256,
                    resolution.sha512,
                    "",
                    resolution.entry.signature,
                    allowedDomains
            );
        }
    }

    /**
     * Convenience helper for adapters that do not have an automated official direct endpoint.
     */
    abstract class PortalOnlyAdapter implements OfficialSourceAdapter {
        private final String name;
        private final Set<String> osIds;
        private final boolean licenseRestricted;

        protected PortalOnlyAdapter(String name, Set<String> osIds, boolean licenseRestricted) {
            this.name = name;
            this.osIds = Collections.unmodifiableSet(new LinkedHashSet<>(osIds));
            this.licenseRestricted = licenseRestricted;
        }

        @Override
        public Set<String> getSupportedOsIds() {
            return osIds;
        }

        @Override
        public String getAdapterName() {
            return name;
        }

        @Override
        public boolean supportsDynamicResolution() {
            return false;
        }

        @Override
        public List<String> getOfficialChecksumUrls(OsCatalogModels.OsMediaEntry entry) {
            return Collections.emptyList();
        }

        @Override
        public boolean supports(OsCatalogModels.OsMediaEntry entry) {
            return entry != null && osIds.contains(entry.osId);
        }

        @Override
        public OfficialSourceResolver.ResolutionResult resolveDynamic(OsCatalogModels.OsMediaEntry entry,
                                                                      OfficialSourceResolver resolver) throws IOException {
            OfficialSourceResolver.ResolutionStatus status = licenseRestricted
                    ? OfficialSourceResolver.ResolutionStatus.LICENSE_RESTRICTED
                    : OfficialSourceResolver.ResolutionStatus.PORTAL_ONLY_MANUAL;
            String reason = licenseRestricted
                    ? "License-restricted OS: download only via official vendor portal or import user-supplied media."
                    : "No verified automated official ISO index configured; use official portal or user-supplied media.";
            return new OfficialSourceResolver.ResolutionResult(
                    status, entry, "", entry.officialPortalUrl, "", "", "", reason,
                    Collections.singletonList(entry.architecture)
            );
        }
    }
}
