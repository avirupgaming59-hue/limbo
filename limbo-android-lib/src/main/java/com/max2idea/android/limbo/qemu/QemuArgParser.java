/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.qemu;

import com.max2idea.android.limbo.security.PathSecurity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Safe tokenizer, directive extractor, and validator for QEMU Extra Params.
 * Never invokes a shell. Rejects command injection, unsafe executable paths,
 * flags that override protected sockets/security settings, and warns on deprecated QEMU 5->9 flags.
 */
public final class QemuArgParser {

    private static final Set<String> PROTECTED_FLAGS = new HashSet<>(Arrays.asList(
            "-qmp", "-qmp-pretty", "-serial", "-monitor", "-vnc", "-fsdev", "-L", "-pidfile", "-daemonize"
    ));

    private static final Set<String> SINGLETON_FLAGS = new HashSet<>(Arrays.asList(
            "-m", "-smp", "-machine", "-M", "-cpu", "-accel", "-enable-kvm",
            "-display", "-nographic", "-rtc", "-boot", "-kernel", "-initrd", "-append", "-bios"
    ));

    private static final Map<String, String> DEPRECATED_FLAGS;
    static {
        Map<String, String> map = new HashMap<>();
        map.put("-soundhw", "Deprecated/removed in QEMU 9.x; use -audiodev and -device.");
        map.put("-realtime", "Removed in QEMU 5+; use -overcommit mem-lock=off.");
        map.put("-localtime", "Deprecated; use -rtc base=localtime.");
        map.put("-tb-size", "Deprecated in QEMU 5+; use -accel tcg,tb-size=<MB>.");
        map.put("-no-hpet", "Deprecated in QEMU 9.x; use -machine hpet=off.");
        map.put("-no-acpi", "Deprecated in QEMU 9.x; use -machine acpi=off.");
        map.put("-usbdevice", "Removed; use -device usb-tablet or -device usb-mouse.");
        DEPRECATED_FLAGS = Collections.unmodifiableMap(map);
    }

    private static String canonicalFlag(String flag) {
        if ("-M".equals(flag)) {
            return "-machine";
        }
        if ("-enable-kvm".equals(flag)) {
            return "-accel";
        }
        return flag;
    }

    public static final class ParseResult {
        public final List<String> args;
        public final Map<String, String> directives;
        public final List<String> warnings;
        public final List<String> errors;

        public ParseResult(List<String> args, Map<String, String> directives,
                           List<String> warnings, List<String> errors) {
            this.args = args;
            this.directives = directives;
            this.warnings = warnings;
            this.errors = errors;
        }

        public boolean isValid() {
            return errors.isEmpty();
        }
    }

    private QemuArgParser() {
    }

    /**
     * Parses Extra Params safely supporting single quotes, double quotes, backslash escapes,
     * and backend directives prefixed with '#' (e.g. #headless=true, #preset=arm64-linux-serial).
     */
    public static ParseResult parse(String rawExtraParams, boolean allowProtectedOverride) {
        List<String> args = new ArrayList<>();
        Map<String, String> directives = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        if (rawExtraParams == null || rawExtraParams.trim().isEmpty()) {
            return new ParseResult(args, directives, warnings, errors);
        }

        List<String> tokens;
        try {
            tokens = tokenize(rawExtraParams);
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
            return new ParseResult(args, directives, warnings, errors);
        }

        Set<String> seenSingletonFlags = new HashSet<>();
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);

            // Backend directives passed through existing Extra Params field (zero UI changes)
            if (token.startsWith("#") && token.contains("=")) {
                int eq = token.indexOf('=');
                String key = token.substring(1, eq).trim().toLowerCase();
                String value = token.substring(eq + 1).trim();
                if (!key.isEmpty()) {
                    directives.put(key, value);
                }
                continue;
            }

            if (containsShellInjectionPattern(token)) {
                errors.add("Rejected potential command injection token: " + token);
                continue;
            }
            if (PathSecurity.isForbiddenExecutablePath(token)) {
                errors.add("Rejected forbidden executable path: " + token);
                continue;
            }
            if (PROTECTED_FLAGS.contains(token) && !allowProtectedOverride) {
                errors.add("Protected flag '" + token + "' cannot be overridden without explicit authorization.");
                // Skip its value token as well if present
                if (i + 1 < tokens.size() && !tokens.get(i + 1).startsWith("-")) {
                    i++;
                }
                continue;
            }
            if (SINGLETON_FLAGS.contains(token)) {
                String canonical = canonicalFlag(token);
                if (!seenSingletonFlags.add(canonical)) {
                    errors.add("Duplicate/conflicting flag rejected: " + token);
                    if (i + 1 < tokens.size() && !tokens.get(i + 1).startsWith("-")) {
                        i++;
                    }
                    continue;
                }
            }
            if (DEPRECATED_FLAGS.containsKey(token)) {
                warnings.add(token + ": " + DEPRECATED_FLAGS.get(token));
            }
            if (token.startsWith("-")) {
                args.add(token);
            } else {
                if (PathSecurity.containsTraversalSegment(token)) {
                    errors.add("Path traversal rejected in argument: " + token);
                    continue;
                }
                args.add(token);
            }
        }

        return new ParseResult(args, directives, warnings, errors);
    }

    static List<String> tokenize(String input) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean escaping = false;
        boolean hasToken = false;

        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (escaping) {
                current.append(c);
                escaping = false;
                hasToken = true;
            } else if (c == '\\' && !inSingle) {
                escaping = true;
                hasToken = true;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                hasToken = true;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                hasToken = true;
            } else if (Character.isWhitespace(c) && !inSingle && !inDouble) {
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
            } else {
                current.append(c);
                hasToken = true;
            }
        }

        if (escaping) {
            throw new IllegalArgumentException("Trailing escape character in extra params");
        }
        if (inSingle || inDouble) {
            throw new IllegalArgumentException("Unterminated quote in extra params");
        }
        if (hasToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    static boolean containsShellInjectionPattern(String token) {
        if (token == null) {
            return false;
        }
        if (token.indexOf('\0') >= 0 || token.indexOf('\n') >= 0 || token.indexOf('\r') >= 0) {
            return true;
        }
        if (token.contains("`") || token.contains("$(") || token.contains("&&") || token.contains("||")) {
            return true;
        }
        if (token.contains(";") || token.contains("|")) {
            return true;
        }
        return false;
    }
}
