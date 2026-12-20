/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.catalog;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Streaming SHA-256 / SHA-512 checksum verification, official checksum-manifest parsing
 * (GNU sha256sum/sha512sum and BSD SHA256/SHA512 formats), safe media extension filtering,
 * and honest digital-signature verification state reporting.
 *
 * <p>Never executes downloaded OS media on Android.
 */
public final class MediaIntegrityVerifier {

    private static final int BUFFER_SIZE = 64 * 1024;
    private static final Pattern HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]+$");
    private static final Pattern GNU_CHECKSUM_LINE = Pattern.compile("^([0-9a-fA-F]{64}|[0-9a-fA-F]{128})\\s+[\\* ]?(.+)$");
    private static final Pattern BSD_CHECKSUM_LINE = Pattern.compile("^(SHA256|SHA512)\\s*\\((.+)\\)\\s*=\\s*([0-9a-fA-F]{64}|[0-9a-fA-F]{128})$");

    private static final Set<String> ALLOWED_MEDIA_EXTENSIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            ".iso", ".img", ".qcow2", ".raw", ".vhd", ".vhdx", ".vmdk",
            ".iso.xz", ".iso.gz", ".iso.bz2", ".iso.zst",
            ".img.xz", ".img.gz", ".img.bz2", ".img.zst",
            ".qcow2.xz", ".qcow2.gz", ".raw.xz", ".raw.gz"
    )));

    private MediaIntegrityVerifier() {
    }

    public enum VerificationState {
        PENDING,
        DOWNLOADING,
        DOWNLOADED,
        CHECKSUM_VERIFIED,
        SIGNATURE_VERIFIED,
        VERIFICATION_FAILED,
        VERIFICATION_UNAVAILABLE
    }

    public interface SignatureVerifier {
        /**
         * Verifies an official detached digital signature against {@code targetFile}
         * using trusted vendor key material. Must return {@link SignatureVerificationState#NOT_AVAILABLE}
         * or {@link SignatureVerificationState#INVALID} when verification cannot succeed.
         */
        SignatureVerificationState verifyDetachedSignature(File targetFile,
                                                           byte[] signatureBytes,
                                                           OsCatalogModels.SignatureInfo info);
    }

    public enum SignatureVerificationState {
        NOT_AVAILABLE,
        /**
         * Official signature metadata is recorded, but full OpenPGP verification
         * is deferred to a later phase once a signature verifier library is integrated.
         */
        METADATA_PRESENT_NOT_VERIFIED,
        VERIFIED,
        INVALID
    }

    public static final class ChecksumVerificationResult {
        public final boolean verified;
        public final String algorithm;
        public final String expectedHex;
        public final String actualHex;
        public final SignatureVerificationState signatureState;
        public final String message;

        private ChecksumVerificationResult(boolean verified,
                                           String algorithm,
                                           String expectedHex,
                                           String actualHex,
                                           SignatureVerificationState signatureState,
                                           String message) {
            this.verified = verified;
            this.algorithm = algorithm == null ? "" : algorithm;
            this.expectedHex = expectedHex == null ? "" : expectedHex;
            this.actualHex = actualHex == null ? "" : actualHex;
            this.signatureState = signatureState == null ? SignatureVerificationState.NOT_AVAILABLE : signatureState;
            this.message = message == null ? "" : message;
        }

        public static ChecksumVerificationResult pass(String algorithm,
                                                      String expectedHex,
                                                      String actualHex,
                                                      SignatureVerificationState signatureState) {
            return new ChecksumVerificationResult(true, algorithm, expectedHex, actualHex, signatureState, "Checksum verified");
        }

        public static ChecksumVerificationResult fail(String algorithm,
                                                      String expectedHex,
                                                      String actualHex,
                                                      SignatureVerificationState signatureState,
                                                      String message) {
            return new ChecksumVerificationResult(false, algorithm, expectedHex, actualHex, signatureState, message);
        }
    }

    public static boolean isValidSha256Hex(String value) {
        return value != null && value.length() == 64 && HEX_PATTERN.matcher(value).matches();
    }

    public static boolean isValidSha512Hex(String value) {
        return value != null && value.length() == 128 && HEX_PATTERN.matcher(value).matches();
    }

    public static boolean isAllowedMediaFilename(String fileName) {
        if (fileName == null || fileName.trim().isEmpty()) {
            return false;
        }
        String lower = fileName.trim().toLowerCase(Locale.US);
        // Reject executable/script/package extensions explicitly
        if (lower.endsWith(".apk") || lower.endsWith(".dex") || lower.endsWith(".so")
                || lower.endsWith(".sh") || lower.endsWith(".exe") || lower.endsWith(".bat")
                || lower.endsWith(".jar")) {
            return false;
        }
        for (String ext : ALLOWED_MEDIA_EXTENSIONS) {
            if (lower.endsWith(ext)) {
                return true;
            }
        }
        return false;
    }

    public static String computeFileDigest(File file, String algorithm) throws IOException {
        if (file == null || !file.isFile()) {
            throw new IOException("Media file does not exist or is not a regular file: " + file);
        }
        try (InputStream in = new FileInputStream(file)) {
            return computeDigest(in, algorithm);
        }
    }

    public static String computeDigest(InputStream in, String algorithm) throws IOException {
        if (in == null) {
            throw new IllegalArgumentException("InputStream must not be null");
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalArgumentException("Unsupported digest algorithm: " + algorithm, ex);
        }
        byte[] buffer = new byte[BUFFER_SIZE];
        int read;
        while ((read = in.read(buffer)) != -1) {
            digest.update(buffer, 0, read);
        }
        return toHex(digest.digest());
    }

    public static ChecksumVerificationResult verifyFileChecksums(File file,
                                                                 String expectedSha256,
                                                                 String expectedSha512,
                                                                 OsCatalogModels.SignatureInfo signatureInfo) {
        SignatureVerificationState sigState = (signatureInfo != null && signatureInfo.hasSignatureMetadata())
                ? SignatureVerificationState.METADATA_PRESENT_NOT_VERIFIED
                : SignatureVerificationState.NOT_AVAILABLE;

        if (file == null || !file.isFile()) {
            return ChecksumVerificationResult.fail("", "", "", sigState, "File missing or not a regular file");
        }

        String exp256 = expectedSha256 == null ? "" : expectedSha256.trim().toLowerCase(Locale.US);
        String exp512 = expectedSha512 == null ? "" : expectedSha512.trim().toLowerCase(Locale.US);

        if (exp256.isEmpty() && exp512.isEmpty()) {
            return ChecksumVerificationResult.fail("", "", "", sigState,
                    "No official SHA-256 or SHA-512 checksum provided; refusing to mark media as verified");
        }
        if (!exp256.isEmpty() && !isValidSha256Hex(exp256)) {
            return ChecksumVerificationResult.fail("SHA-256", exp256, "", sigState, "Malformed SHA-256 checksum metadata");
        }
        if (!exp512.isEmpty() && !isValidSha512Hex(exp512)) {
            return ChecksumVerificationResult.fail("SHA-512", exp512, "", sigState, "Malformed SHA-512 checksum metadata");
        }

        try {
            if (!exp512.isEmpty()) {
                String actual512 = computeFileDigest(file, "SHA-512");
                if (!constantTimeEqualsHex(exp512, actual512)) {
                    return ChecksumVerificationResult.fail("SHA-512", exp512, actual512, sigState,
                            "SHA-512 checksum mismatch");
                }
            }
            if (!exp256.isEmpty()) {
                String actual256 = computeFileDigest(file, "SHA-256");
                if (!constantTimeEqualsHex(exp256, actual256)) {
                    return ChecksumVerificationResult.fail("SHA-256", exp256, actual256, sigState,
                            "SHA-256 checksum mismatch");
                }
                return ChecksumVerificationResult.pass("SHA-256", exp256, actual256, sigState);
            }
            return ChecksumVerificationResult.pass("SHA-512", exp512, exp512, sigState);
        } catch (IOException ex) {
            return ChecksumVerificationResult.fail(
                    !exp256.isEmpty() ? "SHA-256" : "SHA-512",
                    !exp256.isEmpty() ? exp256 : exp512,
                    "",
                    sigState,
                    "Failed reading media file for verification: " + ex.getMessage()
            );
        }
    }

    /**
     * Parses GNU sha256sum/sha512sum and BSD SHA256/SHA512 checksum manifests.
     * Filenames are sanitized against path traversal before inserting into the result map.
     */
    public static Map<String, String> parseChecksumManifest(String manifestContent) {
        Map<String, String> result = new LinkedHashMap<>();
        if (manifestContent == null || manifestContent.trim().isEmpty()) {
            return result;
        }
        String[] lines = manifestContent.split("\\r?\\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            Matcher gnu = GNU_CHECKSUM_LINE.matcher(line);
            if (gnu.matches()) {
                String hash = gnu.group(1).toLowerCase(Locale.US);
                String rawName = gnu.group(2).trim();
                try {
                    String safeName = OfficialSourcePolicy.sanitizeMediaFilename(rawName);
                    result.put(safeName, hash);
                } catch (SecurityException ignore) {
                    // Reject malicious filenames in untrusted manifests
                }
                continue;
            }
            Matcher bsd = BSD_CHECKSUM_LINE.matcher(line);
            if (bsd.matches()) {
                String hash = bsd.group(3).toLowerCase(Locale.US);
                String rawName = bsd.group(2).trim();
                try {
                    String safeName = OfficialSourcePolicy.sanitizeMediaFilename(rawName);
                    result.put(safeName, hash);
                } catch (SecurityException ignore) {
                    // Reject malicious filenames
                }
            }
        }
        return result;
    }

    /**
     * Extracts optional declared byte sizes from Rocky/AlmaLinux CHECKSUM comment lines:
     * {@code # Rocky-9-latest-aarch64-boot.iso: 1502394368 bytes}
     */
    public static Map<String, Long> parseChecksumSizes(String manifestContent) {
        Map<String, Long> sizes = new LinkedHashMap<>();
        if (manifestContent == null || manifestContent.trim().isEmpty()) {
            return sizes;
        }
        Pattern sizePattern = Pattern.compile("^#\\s+([^:\\s]+):\\s+(\\d+)\\s+bytes\\s*$");
        for (String rawLine : manifestContent.split("\\r?\\n")) {
            Matcher m = sizePattern.matcher(rawLine.trim());
            if (m.matches()) {
                try {
                    String safeName = OfficialSourcePolicy.sanitizeMediaFilename(m.group(1));
                    sizes.put(safeName, Long.parseLong(m.group(2)));
                } catch (SecurityException | NumberFormatException ignore) {
                    // Skip unsafe/malformed size comments
                }
            }
        }
        return sizes;
    }

    public static boolean constantTimeEqualsHex(String expectedHex, String actualHex) {
        if (expectedHex == null || actualHex == null) {
            return false;
        }
        byte[] a = expectedHex.trim().toLowerCase(Locale.US).getBytes(StandardCharsets.US_ASCII);
        byte[] b = actualHex.trim().toLowerCase(Locale.US).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(a, b);
    }

    private static String toHex(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }
}
