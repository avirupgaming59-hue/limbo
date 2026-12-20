/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import com.max2idea.android.limbo.security.NetworkSecurityPolicy;
import com.max2idea.android.limbo.storage.StorageManager;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Enforces HTTPS-only official OS download sources, exact/subdomain hostname matching,
 * safe HTTP redirect validation, SSRF/private-IP blocking, no-cloud-ISO-hosting policy,
 * and safe media filename sanitization.
 */
public final class OfficialSourcePolicy {

    public static final int DEFAULT_MAX_REDIRECT_HOPS = 5;

    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");

    /**
     * Known centralized cloud object-storage domains that must NEVER be accepted as
     * project-hosted ISO repositories.
     */
    private static final Set<String> FORBIDDEN_CLOUD_HOSTING_SUFFIXES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "r2.cloudflarestorage.com",
            "r2.dev",
            "amazonaws.com",
            "storage.googleapis.com",
            "firebasestorage.googleapis.com",
            "blob.core.windows.net",
            "digitaloceanspaces.com",
            "backblazeb2.com"
    )));

    private static final Map<String, Set<String>> OFFICIAL_DOMAINS_BY_OS;

    static {
        Map<String, Set<String>> map = new HashMap<>();
        put(map, "debian", "debian.org");
        put(map, "ubuntu", "ubuntu.com");
        put(map, "kali", "kali.org");
        put(map, "arch", "archlinux.org", "pkgbuild.com");
        put(map, "fedora", "fedoraproject.org", "getfedora.org");
        put(map, "alpine", "alpinelinux.org");
        put(map, "opensuse", "opensuse.org");
        put(map, "manjaro", "manjaro.org");
        put(map, "gentoo", "gentoo.org");
        put(map, "void", "voidlinux.org");
        put(map, "linuxmint", "linuxmint.com");
        put(map, "popos", "system76.com", "pop.system76.com");
        put(map, "rocky", "rockylinux.org");
        put(map, "almalinux", "almalinux.org");
        put(map, "oraclelinux", "oracle.com", "yum.oracle.com");
        put(map, "mxlinux", "mxlinux.org");
        put(map, "elementary", "elementary.io");
        put(map, "zorin", "zorin.com");
        put(map, "slackware", "slackware.com");
        put(map, "nixos", "nixos.org");
        put(map, "windows", "microsoft.com");
        put(map, "windows7", "microsoft.com");
        put(map, "windows8", "microsoft.com");
        put(map, "windows81", "microsoft.com");
        put(map, "windows10", "microsoft.com");
        put(map, "windows11", "microsoft.com");
        put(map, "freebsd", "freebsd.org");
        put(map, "openbsd", "openbsd.org");
        put(map, "netbsd", "netbsd.org");
        put(map, "reactos", "reactos.org");
        put(map, "haiku", "haiku-os.org");
        put(map, "freedos", "freedos.org", "ibiblio.org");
        put(map, "android-x86", "android-x86.org");
        put(map, "blissos", "blissos.org");
        OFFICIAL_DOMAINS_BY_OS = Collections.unmodifiableMap(map);
    }

    private OfficialSourcePolicy() {
    }

    private static void put(Map<String, Set<String>> map, String osId, String... domains) {
        Set<String> set = new HashSet<>();
        for (String d : domains) {
            set.add(d.toLowerCase(Locale.US));
        }
        map.put(osId.toLowerCase(Locale.US), Collections.unmodifiableSet(set));
    }

    public static Set<String> getOfficialDomainsForOs(String osId) {
        if (osId == null) {
            return Collections.emptySet();
        }
        Set<String> found = OFFICIAL_DOMAINS_BY_OS.get(osId.trim().toLowerCase(Locale.US));
        return found == null ? Collections.emptySet() : found;
    }

    public static final class ValidationResult {
        public final boolean valid;
        public final String normalizedUrl;
        public final String host;
        public final String reason;

        private ValidationResult(boolean valid, String normalizedUrl, String host, String reason) {
            this.valid = valid;
            this.normalizedUrl = normalizedUrl;
            this.host = host;
            this.reason = reason;
        }

        public static ValidationResult ok(String normalizedUrl, String host) {
            return new ValidationResult(true, normalizedUrl, host, "OK");
        }

        public static ValidationResult reject(String reason) {
            return new ValidationResult(false, "", "", reason);
        }
    }

    public static boolean isForbiddenCloudHostingDomain(String host) {
        if (host == null || host.trim().isEmpty()) {
            return false;
        }
        String h = normalizeHost(host);
        for (String suffix : FORBIDDEN_CLOUD_HOSTING_SUFFIXES) {
            if (matchesDomainOrSubdomain(h, suffix)) {
                return true;
            }
        }
        return false;
    }

    public static boolean matchesDomainOrSubdomain(String host, String allowedDomain) {
        if (host == null || allowedDomain == null) {
            return false;
        }
        String h = normalizeHost(host);
        String d = normalizeHost(allowedDomain);
        if (h.isEmpty() || d.isEmpty()) {
            return false;
        }
        return h.equals(d) || h.endsWith("." + d);
    }

    public static boolean isHostAllowed(String host, Set<String> allowedDomains) {
        if (host == null || allowedDomains == null || allowedDomains.isEmpty()) {
            return false;
        }
        String h = normalizeHost(host);
        for (String allowed : allowedDomains) {
            if (matchesDomainOrSubdomain(h, allowed)) {
                return true;
            }
        }
        return false;
    }

    public static String extractHost(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return "";
        }
        try {
            URI uri = new URI(rawUrl.trim());
            return uri.getHost() == null ? "" : normalizeHost(uri.getHost());
        } catch (URISyntaxException ex) {
            return "";
        }
    }

    /**
     * Prevents treating HTML portals, directory listings, or generic webpages as direct ISO files.
     */
    public static boolean isDirectMediaUrlPath(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return false;
        }
        try {
            URI uri = new URI(rawUrl.trim());
            String path = uri.getPath();
            if (path == null || path.isEmpty() || path.endsWith("/")) {
                return false;
            }
            String lower = path.toLowerCase(Locale.US);
            if (lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".php")
                    || lower.endsWith(".json") || lower.endsWith(".yaml") || lower.endsWith(".yml")
                    || lower.endsWith(".txt") || lower.endsWith(".torrent") || lower.endsWith(".asc")
                    || lower.endsWith(".sig")) {
                return false;
            }
            return MediaIntegrityVerifier.isAllowedMediaFilename(path.substring(path.lastIndexOf('/') + 1));
        } catch (URISyntaxException ex) {
            return false;
        }
    }

    public static ValidationResult validateOfficialUrl(String rawUrl, Set<String> allowedDomains) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return ValidationResult.reject("URL is empty");
        }
        String trimmed = rawUrl.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                return ValidationResult.reject("URL contains control characters");
            }
        }

        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException ex) {
            return ValidationResult.reject("Malformed URL: " + ex.getMessage());
        }

        String scheme = uri.getScheme();
        if (scheme == null || !scheme.equalsIgnoreCase("https")) {
            return ValidationResult.reject("Only HTTPS official download URLs are allowed (got: " + scheme + ")");
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            return ValidationResult.reject("URL userinfo credentials are not permitted");
        }

        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.trim().isEmpty()) {
            return ValidationResult.reject("URL host is missing");
        }
        String host = normalizeHost(rawHost);

        int port = uri.getPort();
        if (port != -1 && port != 443) {
            return ValidationResult.reject("Non-standard HTTPS port rejected: " + port);
        }

        if (isDisallowedIpOrLoopback(host)) {
            return ValidationResult.reject("Loopback, private, or link-local host rejected: " + host);
        }
        if (isForbiddenCloudHostingDomain(host)) {
            return ValidationResult.reject("Centralized cloud object-storage ISO host forbidden by policy: " + host);
        }
        if (allowedDomains == null || allowedDomains.isEmpty()) {
            return ValidationResult.reject("No official domain allowlist configured for host: " + host);
        }
        if (!isHostAllowed(host, allowedDomains)) {
            return ValidationResult.reject("Host is not in verified official domain allowlist: " + host);
        }

        return ValidationResult.ok(uri.normalize().toString(), host);
    }

    /**
     * Resolves and validates an HTTP redirect response safely:
     * - Enforces max redirect hops
     * - Resolves relative Location headers against current HTTPS URL
     * - Blocks HTTPS -> HTTP downgrade
     * - Re-validates destination host against official domain allowlist & SSRF checks
     */
    public static ValidationResult validateRedirect(String currentUrl,
                                                    String locationHeader,
                                                    Set<String> allowedDomains,
                                                    int currentHopCount,
                                                    int maxHops) {
        if (currentHopCount >= maxHops) {
            return ValidationResult.reject("Maximum redirect hops exceeded (" + maxHops + ")");
        }
        if (locationHeader == null || locationHeader.trim().isEmpty()) {
            return ValidationResult.reject("Redirect Location header is empty");
        }
        String loc = locationHeader.trim();
        for (int i = 0; i < loc.length(); i++) {
            char c = loc.charAt(i);
            if (c <= 0x1F || c == 0x7F) {
                return ValidationResult.reject("Redirect Location contains control characters");
            }
        }

        URI resolved;
        try {
            URI base = new URI(currentUrl.trim());
            resolved = base.resolve(loc);
        } catch (IllegalArgumentException | URISyntaxException ex) {
            return ValidationResult.reject("Malformed redirect target: " + ex.getMessage());
        }

        return validateOfficialUrl(resolved.toString(), allowedDomains);
    }

    /**
     * Sanitizes media filenames against path traversal, null bytes, leading dots,
     * and shell-unsafe characters by reusing {@link StorageManager#sanitizeFilename(String)}.
     */
    public static String sanitizeMediaFilename(String rawName) {
        if (rawName == null || rawName.trim().isEmpty()) {
            return "os-media.iso";
        }
        if (rawName.indexOf('\0') >= 0) {
            throw new SecurityException("Null byte rejected in media filename");
        }
        String normalized = rawName.trim().replace('\\', '/');
        int lastSlash = normalized.lastIndexOf('/');
        String leaf = lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
        if (leaf.isEmpty() || ".".equals(leaf) || "..".equals(leaf)) {
            throw new SecurityException("Invalid media filename: " + rawName);
        }
        return StorageManager.sanitizeFilename(leaf);
    }

    static boolean isDisallowedIpOrLoopback(String host) {
        if (host == null || host.isEmpty()) {
            return true;
        }
        String h = normalizeHost(host);
        if (NetworkSecurityPolicy.isLoopbackHost(h)
                || h.endsWith(".local")
                || h.endsWith(".internal")
                || h.equals("metadata.google.internal")) {
            return true;
        }
        // Bracketed IPv6 literal checks (reject loopback, link-local, unique-local)
        if (h.startsWith("[") && h.endsWith("]")) {
            String v6 = h.substring(1, h.length() - 1).toLowerCase(Locale.US);
            return v6.equals("::1") || v6.equals("::") || v6.startsWith("fe80:") || v6.startsWith("fc") || v6.startsWith("fd");
        }
        java.util.regex.Matcher m = IPV4_PATTERN.matcher(h);
        if (m.matches()) {
            int o1 = Integer.parseInt(m.group(1));
            int o2 = Integer.parseInt(m.group(2));
            if (o1 == 0 || o1 == 10 || o1 == 127) {
                return true;
            }
            if (o1 == 169 && o2 == 254) {
                return true; // Link-local & cloud metadata endpoint
            }
            if (o1 == 172 && o2 >= 16 && o2 <= 31) {
                return true;
            }
            if (o1 == 192 && o2 == 168) {
                return true;
            }
            if (o1 >= 224) {
                return true; // Multicast / reserved
            }
        }
        return false;
    }

    private static String normalizeHost(String host) {
        String h = host.trim().toLowerCase(Locale.US);
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }
}
