/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Automatic official download-source resolver foundation.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Never invents direct ISO URLs or guesses unverified URL patterns.</li>
 *   <li>Never silently substitutes an incompatible CPU architecture.</li>
 *   <li>Never confuses non-bootable rootfs archives with bootable install ISOs.</li>
 *   <li>Enforces HTTPS-only hosts and safe redirect chain validation.</li>
 *   <li>Clearly reports when an OS is license-restricted or portal-only.</li>
 * </ul>
 */
public class OfficialSourceResolver {

    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    public static final int DEFAULT_READ_TIMEOUT_MS = 15_000;
    /** Hard cap on metadata response fetches (never downloads ISOs via metadata fetcher). */
    public static final int MAX_METADATA_RESPONSE_BYTES = 2 * 1024 * 1024;

    public enum ResolutionStatus {
        RESOLVED_DIRECT_OFFICIAL,
        RESOLVED_VERIFIED_MIRROR,
        PORTAL_ONLY_MANUAL,
        LICENSE_RESTRICTED,
        ARCH_MISMATCH,
        NOT_BOOTABLE_MEDIA,
        REJECTED_UNSAFE_SOURCE,
        MEDIA_UNAVAILABLE,
        NOT_FOUND,
        RESOLUTION_ERROR
    }

    public static final class FetchResponse {
        public final int statusCode;
        public final String locationHeader;
        public final String body;
        public final Map<String, String> headers;

        public FetchResponse(int statusCode, String locationHeader, String body, Map<String, String> headers) {
            this.statusCode = statusCode;
            this.locationHeader = locationHeader == null ? "" : locationHeader;
            this.body = body == null ? "" : body;
            this.headers = headers == null ? Collections.emptyMap() : headers;
        }

        public boolean isRedirect() {
            return statusCode == 301 || statusCode == 302 || statusCode == 303
                    || statusCode == 307 || statusCode == 308;
        }

        public boolean isSuccess() {
            return statusCode >= 200 && statusCode < 300;
        }
    }

    /**
     * Pluggable HTTP metadata fetcher (mocked in unit tests; zero ISO downloads).
     */
    public interface MetadataFetcher {
        FetchResponse fetch(String httpsUrl, Map<String, String> headers) throws IOException;
    }

    /**
     * Optional dynamic resolver strategy for querying official release APIs or checksum files.
     */
    public interface DynamicSourceStrategy {
        boolean supports(OsCatalogModels.OsMediaEntry entry);

        ResolutionResult resolveDynamic(OsCatalogModels.OsMediaEntry entry,
                                        OfficialSourceResolver resolver) throws IOException;
    }

    public static final class ResolutionResult {
        public final ResolutionStatus status;
        public final OsCatalogModels.OsMediaEntry entry;
        public final String resolvedUrl;
        public final String officialPortalUrl;
        public final String resolvedFileName;
        public final String sha256;
        public final String sha512;
        public final String reason;
        public final List<OsCatalogModels.CpuArch> availableArchitectures;

        public ResolutionResult(ResolutionStatus status,
                                OsCatalogModels.OsMediaEntry entry,
                                String resolvedUrl,
                                String officialPortalUrl,
                                String resolvedFileName,
                                String sha256,
                                String sha512,
                                String reason,
                                List<OsCatalogModels.CpuArch> availableArchitectures) {
            this.status = status;
            this.entry = entry;
            this.resolvedUrl = resolvedUrl == null ? "" : resolvedUrl;
            this.officialPortalUrl = officialPortalUrl == null ? "" : officialPortalUrl;
            this.resolvedFileName = resolvedFileName == null ? "" : resolvedFileName;
            this.sha256 = sha256 == null ? "" : sha256;
            this.sha512 = sha512 == null ? "" : sha512;
            this.reason = reason == null ? "" : reason;
            this.availableArchitectures = availableArchitectures == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(availableArchitectures));
        }

        public boolean isDownloadable() {
            return (status == ResolutionStatus.RESOLVED_DIRECT_OFFICIAL
                    || status == ResolutionStatus.RESOLVED_VERIFIED_MIRROR)
                    && !resolvedUrl.isEmpty();
        }
    }

    private final OsCatalogModels.OsCatalogDocument catalog;
    private final MetadataFetcher metadataFetcher;
    private final List<DynamicSourceStrategy> strategies;
    private final int maxRedirectHops;

    public OfficialSourceResolver(OsCatalogModels.OsCatalogDocument catalog,
                                  MetadataFetcher metadataFetcher) {
        this(catalog, metadataFetcher, Collections.emptyList(), OfficialSourcePolicy.DEFAULT_MAX_REDIRECT_HOPS);
    }

    public OfficialSourceResolver(OsCatalogModels.OsCatalogDocument catalog,
                                  MetadataFetcher metadataFetcher,
                                  List<DynamicSourceStrategy> strategies,
                                  int maxRedirectHops) {
        if (catalog == null) {
            throw new IllegalArgumentException("catalog must not be null");
        }
        this.catalog = catalog;
        this.metadataFetcher = metadataFetcher;
        this.strategies = strategies == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(strategies));
        this.maxRedirectHops = Math.max(1, maxRedirectHops);
    }

    public OsCatalogModels.OsCatalogDocument getCatalog() {
        return catalog;
    }

    /**
     * Resolves official bootable installation media for the exact OS, version, and CPU architecture.
     */
    public ResolutionResult resolve(String osId, String version, OsCatalogModels.CpuArch targetArch) {
        if (osId == null || osId.trim().isEmpty()) {
            return new ResolutionResult(ResolutionStatus.NOT_FOUND, null, "", "", "", "", "",
                    "OS identifier is empty", Collections.emptyList());
        }
        if (targetArch == null || targetArch == OsCatalogModels.CpuArch.UNKNOWN) {
            return new ResolutionResult(ResolutionStatus.ARCH_MISMATCH, null, "", "", "", "", "",
                    "Target CPU architecture must be explicitly specified", Collections.emptyList());
        }

        List<OsCatalogModels.OsMediaEntry> byOs = catalog.findByOsId(osId);
        if (byOs.isEmpty()) {
            return new ResolutionResult(ResolutionStatus.NOT_FOUND, null, "", "", "", "", "",
                    "Operating system not found in catalog: " + osId, Collections.emptyList());
        }

        List<OsCatalogModels.OsMediaEntry> matching = catalog.findMatching(osId, version, targetArch);
        if (matching.isEmpty()) {
            List<OsCatalogModels.CpuArch> declared = new ArrayList<>(catalog.getDeclaredArchitectures(osId, version));
            return new ResolutionResult(ResolutionStatus.ARCH_MISMATCH, null, "", "", "", "", "",
                    "No compatible " + targetArch.name() + " media found for " + osId
                            + (version == null || version.isEmpty() ? "" : " " + version)
                            + " (refusing to substitute an incompatible architecture).",
                    declared);
        }

        // Prefer bootable installation media over non-bootable rootfs archives
        OsCatalogModels.OsMediaEntry selected = null;
        for (OsCatalogModels.OsMediaEntry candidate : matching) {
            if (candidate.mediaType.isBootableInstallMedia()) {
                selected = candidate;
                break;
            }
        }
        if (selected == null) {
            OsCatalogModels.OsMediaEntry nonBootable = matching.get(0);
            return new ResolutionResult(ResolutionStatus.NOT_BOOTABLE_MEDIA, nonBootable, "",
                    nonBootable.officialPortalUrl, nonBootable.fileName, "", "",
                    "Only non-bootable media (" + nonBootable.mediaType.name()
                            + ") exists; refusing to treat it as a bootable installation ISO.",
                    Collections.singletonList(nonBootable.architecture));
        }

        return resolveEntry(selected);
    }

    public ResolutionResult resolveEntry(OsCatalogModels.OsMediaEntry entry) {
        Set<String> allowedDomains = buildAllowedDomains(entry);

        if (entry.licenseRestricted || entry.sourceVerification == OsCatalogModels.SourceVerificationStatus.LICENSE_RESTRICTED) {
            return new ResolutionResult(ResolutionStatus.LICENSE_RESTRICTED, entry, "",
                    entry.officialPortalUrl, "", "", "",
                    "This OS is subject to licensing/distribution restrictions; use the official vendor portal or import user-supplied media.",
                    Collections.singletonList(entry.architecture));
        }

        if (entry.mediaAvailability == OsCatalogModels.MediaAvailabilityStatus.UNAVAILABLE
                || entry.mediaAvailability == OsCatalogModels.MediaAvailabilityStatus.EOL_ARCHIVED) {
            return new ResolutionResult(ResolutionStatus.MEDIA_UNAVAILABLE, entry, "",
                    entry.officialPortalUrl, "", "", "",
                    "Official installation media is currently unavailable or end-of-life (" + entry.mediaAvailability.name() + ").",
                    Collections.singletonList(entry.architecture));
        }

        // Try registered dynamic resolution strategies first when configured
        if (metadataFetcher != null) {
            for (DynamicSourceStrategy strategy : strategies) {
                if (strategy.supports(entry)) {
                    try {
                        ResolutionResult dyn = strategy.resolveDynamic(entry, this);
                        if (dyn != null) {
                            return dyn;
                        }
                    } catch (IOException ex) {
                        return new ResolutionResult(ResolutionStatus.RESOLUTION_ERROR, entry, "",
                                entry.officialPortalUrl, "", "", "",
                                "Dynamic official source resolution failed: " + ex.getMessage(),
                                Collections.singletonList(entry.architecture));
                    }
                }
            }
        }

        if (entry.mediaAvailability == OsCatalogModels.MediaAvailabilityStatus.PORTAL_ONLY_MANUAL
                || entry.mediaAvailability == OsCatalogModels.MediaAvailabilityStatus.REQUIRES_DYNAMIC_RESOLUTION
                || !entry.hasDirectDownloadUrl()) {
            return new ResolutionResult(ResolutionStatus.PORTAL_ONLY_MANUAL, entry, "",
                    entry.officialPortalUrl, entry.fileName, entry.sha256, entry.sha512,
                    "Direct official ISO endpoint requires live metadata resolution or manual download from the official portal.",
                    Collections.singletonList(entry.architecture));
        }

        // Validate direct endpoint strictly
        OfficialSourcePolicy.ValidationResult primary =
                OfficialSourcePolicy.validateOfficialUrl(entry.downloadUrl, allowedDomains);
        if (!primary.valid) {
            return new ResolutionResult(ResolutionStatus.REJECTED_UNSAFE_SOURCE, entry, "",
                    entry.officialPortalUrl, "", "", "",
                    "Primary download URL rejected: " + primary.reason,
                    Collections.singletonList(entry.architecture));
        }

        String finalUrl = primary.normalizedUrl;
        String finalHost = primary.host;
        if (metadataFetcher != null) {
            RedirectFollowResult follow = followSafeRedirects(finalUrl, allowedDomains);
            if (!follow.ok) {
                return new ResolutionResult(ResolutionStatus.REJECTED_UNSAFE_SOURCE, entry, "",
                        entry.officialPortalUrl, "", "", "",
                        follow.reason,
                        Collections.singletonList(entry.architecture));
            }
            finalUrl = follow.finalUrl;
            finalHost = OfficialSourcePolicy.extractHost(finalUrl);
        }

        String safeFileName;
        try {
            safeFileName = OfficialSourcePolicy.sanitizeMediaFilename(
                    entry.fileName.isEmpty() ? extractLeafFilename(finalUrl) : entry.fileName);
        } catch (SecurityException ex) {
            return new ResolutionResult(ResolutionStatus.REJECTED_UNSAFE_SOURCE, entry, "",
                    entry.officialPortalUrl, "", "", "",
                    "Unsafe media filename rejected: " + ex.getMessage(),
                    Collections.singletonList(entry.architecture));
        }

        if (!MediaIntegrityVerifier.isAllowedMediaFilename(safeFileName)) {
            return new ResolutionResult(ResolutionStatus.REJECTED_UNSAFE_SOURCE, entry, "",
                    entry.officialPortalUrl, safeFileName, "", "",
                    "Resolved filename does not match an allowed OS installation-media extension: " + safeFileName,
                    Collections.singletonList(entry.architecture));
        }

        ResolutionStatus status = entry.officialSourceDomain.isEmpty()
                || OfficialSourcePolicy.matchesDomainOrSubdomain(finalHost, entry.officialSourceDomain)
                ? ResolutionStatus.RESOLVED_DIRECT_OFFICIAL
                : ResolutionStatus.RESOLVED_VERIFIED_MIRROR;

        return new ResolutionResult(status, entry, finalUrl, entry.officialPortalUrl,
                safeFileName, entry.sha256, entry.sha512,
                "Verified official media source resolved.",
                Collections.singletonList(entry.architecture));
    }

    public RedirectFollowResult followSafeRedirects(String initialHttpsUrl, Set<String> allowedDomains) {
        OfficialSourcePolicy.ValidationResult current =
                OfficialSourcePolicy.validateOfficialUrl(initialHttpsUrl, allowedDomains);
        if (!current.valid) {
            return RedirectFollowResult.fail(current.reason);
        }
        String url = current.normalizedUrl;
        for (int hop = 0; hop <= maxRedirectHops; hop++) {
            FetchResponse resp;
            try {
                resp = metadataFetcher.fetch(url, Collections.emptyMap());
            } catch (IOException ex) {
                return RedirectFollowResult.fail("Metadata probe failed: " + ex.getMessage());
            }
            if (resp == null) {
                return RedirectFollowResult.fail("Metadata fetcher returned null response");
            }
            if (resp.isRedirect()) {
                OfficialSourcePolicy.ValidationResult next = OfficialSourcePolicy.validateRedirect(
                        url, resp.locationHeader, allowedDomains, hop, maxRedirectHops);
                if (!next.valid) {
                    return RedirectFollowResult.fail("Redirect rejected: " + next.reason);
                }
                url = next.normalizedUrl;
                continue;
            }
            if (!resp.isSuccess()) {
                return RedirectFollowResult.fail("Unexpected HTTP status " + resp.statusCode + " from " + url);
            }
            return RedirectFollowResult.ok(url, resp.body, hop);
        }
        return RedirectFollowResult.fail("Maximum redirect hops exceeded (" + maxRedirectHops + ")");
    }

    public static final class RedirectFollowResult {
        public final boolean ok;
        public final String finalUrl;
        public final String body;
        public final int hops;
        public final String reason;

        private RedirectFollowResult(boolean ok, String finalUrl, String body, int hops, String reason) {
            this.ok = ok;
            this.finalUrl = finalUrl;
            this.body = body;
            this.hops = hops;
            this.reason = reason;
        }

        public static RedirectFollowResult ok(String finalUrl, String body, int hops) {
            return new RedirectFollowResult(true, finalUrl, body == null ? "" : body, hops, "OK");
        }

        public static RedirectFollowResult fail(String reason) {
            return new RedirectFollowResult(false, "", "", 0, reason);
        }
    }

    public Set<String> buildAllowedDomains(OsCatalogModels.OsMediaEntry entry) {
        Set<String> allowed = new LinkedHashSet<>();
        allowed.addAll(OfficialSourcePolicy.getOfficialDomainsForOs(entry.osId));
        allowed.addAll(entry.getAllowedDomains());
        return allowed;
    }

    private static String extractLeafFilename(String url) {
        String clean = url;
        int q = clean.indexOf('?');
        if (q >= 0) {
            clean = clean.substring(0, q);
        }
        int f = clean.indexOf('#');
        if (f >= 0) {
            clean = clean.substring(0, f);
        }
        int slash = clean.lastIndexOf('/');
        if (slash >= 0 && slash + 1 < clean.length()) {
            return clean.substring(slash + 1).toLowerCase(Locale.US);
        }
        return "os-media.iso";
    }

    /**
     * Phase 2-ready HTTPS metadata fetcher using HttpURLConnection with automatic redirects disabled
     * so every redirect hop can be validated by {@link OfficialSourcePolicy}.
     */
    public static final class StrictHttpsMetadataFetcher implements MetadataFetcher {
        @Override
        public FetchResponse fetch(String httpsUrl, Map<String, String> headers) throws IOException {
            HttpURLConnection conn = (HttpURLConnection) new URL(httpsUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(DEFAULT_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(DEFAULT_READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "text/plain, application/json;q=0.9, */*;q=0.1");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            try {
                int code = conn.getResponseCode();
                String loc = conn.getHeaderField("Location");
                String body = "";
                if (code >= 200 && code < 300) {
                    try (InputStream in = conn.getInputStream();
                         ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                        byte[] buf = new byte[8192];
                        int read;
                        int total = 0;
                        while ((read = in.read(buf)) != -1) {
                            total += read;
                            if (total > MAX_METADATA_RESPONSE_BYTES) {
                                throw new IOException("Metadata response exceeded " + MAX_METADATA_RESPONSE_BYTES + " bytes limit");
                            }
                            bos.write(buf, 0, read);
                        }
                        body = bos.toString("UTF-8");
                    }
                }
                return new FetchResponse(code, loc, body, Collections.emptyMap());
            } finally {
                conn.disconnect();
            }
        }
    }
}
