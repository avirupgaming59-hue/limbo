/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Structured per-VM diagnostics logger with size-bounded rotation and credential redaction.
 * Writes strictly to the owning VM's isolated instance directory. No telemetry or analytics.
 */
public class VmDiagnosticsLogger {

    public static final long DEFAULT_MAX_LOG_BYTES = 512L * 1024L; // 512 KiB per category file

    public enum Category {
        RUNTIME("runtime.log"),
        QEMU_STARTUP("qemu-startup.log"),
        SERIAL("serial.log"),
        QMP("qmp.log"),
        STORAGE("storage.log"),
        NETWORK("network.log"),
        CRASH("crash.log");

        public final String filename;

        Category(String filename) {
            this.filename = filename;
        }
    }

    private static final Pattern SECRET_KV_PATTERN = Pattern.compile(
            "(?i)(password|passwd|secret|token|authorization|apikey|api_key|passphrase)\\s*([:=])\\s*([^\\s,;\"'}]+)"
    );

    private final String vmId;
    private final File logsDir;
    private final long maxFileBytes;
    private final Object writeLock = new Object();

    public VmDiagnosticsLogger(String vmId, File instanceDir) {
        this(vmId, instanceDir, DEFAULT_MAX_LOG_BYTES);
    }

    public VmDiagnosticsLogger(String vmId, File instanceDir, long maxFileBytes) {
        this.vmId = vmId;
        this.logsDir = new File(instanceDir, "logs");
        this.maxFileBytes = Math.max(4096L, maxFileBytes);
    }

    public File getLogsDir() {
        return logsDir;
    }

    public File getLogFile(Category category) {
        return new File(logsDir, category.filename);
    }

    public long getMaxFileBytes() {
        return maxFileBytes;
    }

    public void info(Category category, String message) {
        log(category, "INFO", message, null);
    }

    public void warn(Category category, String message) {
        log(category, "WARN", message, null);
    }

    public void error(Category category, String message, Throwable throwable) {
        log(category, "ERROR", message, throwable);
    }

    public void log(Category category, String level, String message, Throwable throwable) {
        if (category == null) {
            return;
        }
        String timestamp = formatTimestamp();
        String safeMessage = redactSecrets(message != null ? message : "");
        StringBuilder entry = new StringBuilder();
        entry.append(timestamp)
                .append(" [").append(vmId).append("]")
                .append(" [").append(category.name()).append("]")
                .append(" [").append(level != null ? level : "INFO").append("] ")
                .append(safeMessage)
                .append('\n');

        if (throwable != null) {
            String errMsg = redactSecrets(throwable.getMessage() != null ? throwable.getMessage() : "");
            entry.append("  Exception: ")
                    .append(throwable.getClass().getName())
                    .append(": ")
                    .append(errMsg)
                    .append('\n');
        }

        synchronized (writeLock) {
            if (!logsDir.exists() && !logsDir.mkdirs()) {
                return;
            }
            File target = getLogFile(category);
            rotateIfNeeded(target);
            try (BufferedWriter writer = new BufferedWriter(new FileWriter(target, true))) {
                writer.write(entry.toString());
            } catch (IOException ignored) {
                // Logging must never crash a VM or host process
            }
        }
    }

    private void rotateIfNeeded(File target) {
        if (!target.exists() || target.length() < maxFileBytes) {
            return;
        }
        File backup = new File(logsDir, target.getName() + ".1");
        if (backup.exists()) {
            //noinspection ResultOfMethodCallIgnored
            backup.delete();
        }
        //noinspection ResultOfMethodCallIgnored
        target.renameTo(backup);
    }

    /**
     * Redacts common secret key/value pairs so credentials never land in persisted diagnostics logs.
     */
    public static String redactSecrets(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        return SECRET_KV_PATTERN.matcher(input).replaceAll("$1$2[REDACTED]");
    }

    private static String formatTimestamp() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
        return fmt.format(new Date());
    }
}
