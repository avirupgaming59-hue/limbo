/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.security;

import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Security utilities for path canonicalization, traversal prevention,
 * zip-slip protection, and safe VM identifier sanitization.
 */
public final class PathSecurity {

    private static final Pattern SAFE_VM_ID_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,64}$");

    private PathSecurity() {
    }

    /**
     * Sanitizes a VM identifier so it can safely be used in filesystem paths and socket names.
     */
    public static String sanitizeVmId(String rawId) {
        if (rawId == null || rawId.trim().isEmpty()) {
            return "vm-default";
        }
        String cleaned = rawId.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
        while (cleaned.contains("..")) {
            cleaned = cleaned.replace("..", "_");
        }
        if (cleaned.startsWith(".")) {
            cleaned = "vm" + cleaned;
        }
        if (cleaned.length() > 64) {
            cleaned = cleaned.substring(0, 64);
        }
        return cleaned.isEmpty() ? "vm-default" : cleaned;
    }

    public static boolean isValidVmId(String vmId) {
        return vmId != null && SAFE_VM_ID_PATTERN.matcher(vmId).matches() && !vmId.contains("..");
    }

    /**
     * Ensures {@code target} resolves strictly within {@code baseDir} (prevents path traversal & zip-slip).
     */
    public static File resolveContainedFile(File baseDir, String relativePath) throws IOException {
        if (baseDir == null || relativePath == null || relativePath.trim().isEmpty()) {
            throw new SecurityException("Empty base directory or relative path");
        }
        if (relativePath.indexOf('\0') >= 0) {
            throw new SecurityException("Null byte rejected in path");
        }
        String canonicalBase = baseDir.getCanonicalPath();
        File candidate = new File(baseDir, relativePath);
        String canonicalCandidate = candidate.getCanonicalPath();

        String basePrefix = canonicalBase.endsWith(File.separator)
                ? canonicalBase
                : canonicalBase + File.separator;

        if (!canonicalCandidate.equals(canonicalBase) && !canonicalCandidate.startsWith(basePrefix)) {
            throw new SecurityException("Path traversal detected: " + relativePath);
        }
        return candidate;
    }

    /**
     * Rejects raw /proc/self/fd/N paths or relative traversal paths for backing-chain / disk operations.
     */
    public static boolean isSafeBackingChainPath(String path) {
        if (path == null || path.trim().isEmpty()) {
            return false;
        }
        String normalized = path.trim().toLowerCase(Locale.US);
        if (normalized.startsWith("/proc/self/fd/") || normalized.startsWith("/dev/fd/")) {
            return false;
        }
        if (normalized.startsWith("content://") || normalized.startsWith("/content//")) {
            return false;
        }
        if (path.indexOf('\0') >= 0) {
            return false;
        }
        return !containsTraversalSegment(path);
    }

    public static boolean containsTraversalSegment(String path) {
        if (path == null) {
            return false;
        }
        String[] segments = path.replace('\\', '/').split("/");
        for (String seg : segments) {
            if ("..".equals(seg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rejects unsafe shell/executable paths in user-supplied arguments.
     */
    public static boolean isForbiddenExecutablePath(String token) {
        if (token == null || token.trim().isEmpty()) {
            return false;
        }
        String lower = token.trim().toLowerCase(Locale.US);
        return lower.equals("/bin/sh")
                || lower.equals("/system/bin/sh")
                || lower.equals("/bin/bash")
                || lower.equals("/system/xbin/su")
                || lower.equals("/system/bin/su")
                || lower.endsWith("/su");
    }
}
