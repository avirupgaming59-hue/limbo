/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import com.max2idea.android.limbo.catalog.MediaIntegrityVerifier;
import com.max2idea.android.limbo.linux.VirtualDiskManager;
import com.max2idea.android.limbo.security.PathSecurity;
import com.max2idea.android.limbo.vm.VmRuntime;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Genuine QEMU internal snapshot manager (QCOW2 only) and verified low-RAM streaming
 * disk backup/restore manager with interrupted-backup recovery.
 *
 * <p>NEVER simulates snapshots and NEVER claims RAW/IMG/VDI/VMDK support internal snapshots.
 */
public class SnapshotAndBackupManager {

    private static final int STREAM_BUF_BYTES = 64 * 1024;
    private static final Pattern SNAPSHOT_LINE_PATTERN =
            Pattern.compile("^\\s*(\\d+)\\s+(\\S+)\\s+([0-9.]+\\s*[KMGTP]?i?B?)\\s+(.+)$");

    public static final class SnapshotInfo {
        public final String id;
        public final String tag;
        public final String vmSize;
        public final String dateText;

        public SnapshotInfo(String id, String tag, String vmSize, String dateText) {
            this.id = id;
            this.tag = tag;
            this.vmSize = vmSize;
            this.dateText = dateText;
        }
    }

    public static final class BackupManifest {
        public final String sourceDiskName;
        public final String backupFileName;
        public final String format;
        public final long sizeBytes;
        public final String sha256Hex;
        public final long createdAtMs;

        public BackupManifest(String sourceDiskName, String backupFileName, String format,
                              long sizeBytes, String sha256Hex, long createdAtMs) {
            this.sourceDiskName = sourceDiskName;
            this.backupFileName = backupFileName;
            this.format = format;
            this.sizeBytes = sizeBytes;
            this.sha256Hex = sha256Hex.toLowerCase(Locale.US);
            this.createdAtMs = createdAtMs;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("sourceDiskName", sourceDiskName);
            o.put("backupFileName", backupFileName);
            o.put("format", format);
            o.put("sizeBytes", sizeBytes);
            o.put("sha256Hex", sha256Hex);
            o.put("createdAtMs", createdAtMs);
            return o;
        }

        public static BackupManifest fromJson(JSONObject o) {
            return new BackupManifest(
                    o.optString("sourceDiskName", ""),
                    o.optString("backupFileName", ""),
                    o.optString("format", "qcow2"),
                    o.optLong("sizeBytes", 0L),
                    o.optString("sha256Hex", ""),
                    o.optLong("createdAtMs", 0L)
            );
        }
    }

    public static final class RecoveryReport {
        public final int orphanedTempFilesRemoved;
        public final int journalsCleared;
        public final int verifiedBackupsIntact;

        public RecoveryReport(int orphanedTempFilesRemoved, int journalsCleared, int verifiedBackupsIntact) {
            this.orphanedTempFilesRemoved = orphanedTempFilesRemoved;
            this.journalsCleared = journalsCleared;
            this.verifiedBackupsIntact = verifiedBackupsIntact;
        }
    }

    public static final class BackupResult {
        public final boolean success;
        public final boolean cancelled;
        public final File backupFile;
        public final BackupManifest manifest;
        public final String message;

        public BackupResult(boolean success, boolean cancelled, File backupFile,
                            BackupManifest manifest, String message) {
            this.success = success;
            this.cancelled = cancelled;
            this.backupFile = backupFile;
            this.manifest = manifest;
            this.message = message;
        }
    }

    private final VirtualDiskManager.CommandExecutor qemuImgExecutor;
    private final DiskLockRegistry lockRegistry;

    public SnapshotAndBackupManager(VirtualDiskManager.CommandExecutor qemuImgExecutor,
                                    DiskLockRegistry lockRegistry) {
        if (lockRegistry == null) throw new IllegalArgumentException("lockRegistry required");
        this.qemuImgExecutor = qemuImgExecutor;
        this.lockRegistry = lockRegistry;
    }

    // --- Genuine QEMU Internal Snapshots (QCOW2 ONLY) ---

    public List<SnapshotInfo> listSnapshots(String qemuImgPath, File diskFile, String format)
            throws IOException, InterruptedException {
        ensureSnapshotSupport(qemuImgPath, diskFile, format);
        String[] argv = QemuImgManager.buildSnapshotListArgv(qemuImgPath, diskFile.getAbsolutePath());
        QemuImgManager.ExecResult res = qemuImgExecutor.run(argv);
        if (!res.isSuccess()) {
            throw new IOException("qemu-img snapshot -l failed: " + res.stderr);
        }
        return parseSnapshotListOutput(res.stdout);
    }

    public QemuImgManager.ExecResult createSnapshot(String qemuImgPath, File diskFile, String format,
                                                    String tag, VmRuntime.State vmState, String ownerId)
            throws IOException, InterruptedException {
        requireStopped(vmState, "creating snapshot");
        ensureSnapshotSupport(qemuImgPath, diskFile, format);
        lockRegistry.acquire(diskFile, ownerId, "snapshot-create", DiskLockRegistry.LockMode.READ_WRITE);
        try {
            String[] argv = QemuImgManager.buildSnapshotCreateArgv(qemuImgPath, diskFile.getAbsolutePath(), tag);
            return qemuImgExecutor.run(argv);
        } finally {
            lockRegistry.release(diskFile, ownerId, "snapshot-create");
        }
    }

    public QemuImgManager.ExecResult restoreSnapshot(String qemuImgPath, File diskFile, String format,
                                                     String tag, VmRuntime.State vmState, String ownerId)
            throws IOException, InterruptedException {
        requireStopped(vmState, "restoring snapshot");
        ensureSnapshotSupport(qemuImgPath, diskFile, format);
        lockRegistry.acquire(diskFile, ownerId, "snapshot-restore", DiskLockRegistry.LockMode.READ_WRITE);
        try {
            String[] argv = QemuImgManager.buildSnapshotApplyArgv(qemuImgPath, diskFile.getAbsolutePath(), tag);
            return qemuImgExecutor.run(argv);
        } finally {
            lockRegistry.release(diskFile, ownerId, "snapshot-restore");
        }
    }

    public QemuImgManager.ExecResult deleteSnapshot(String qemuImgPath, File diskFile, String format,
                                                    String tag, VmRuntime.State vmState, String ownerId)
            throws IOException, InterruptedException {
        requireStopped(vmState, "deleting snapshot");
        ensureSnapshotSupport(qemuImgPath, diskFile, format);
        lockRegistry.acquire(diskFile, ownerId, "snapshot-delete", DiskLockRegistry.LockMode.READ_WRITE);
        try {
            String[] argv = QemuImgManager.buildSnapshotDeleteArgv(qemuImgPath, diskFile.getAbsolutePath(), tag);
            return qemuImgExecutor.run(argv);
        } finally {
            lockRegistry.release(diskFile, ownerId, "snapshot-delete");
        }
    }

    public static List<SnapshotInfo> parseSnapshotListOutput(String stdout) {
        List<SnapshotInfo> list = new ArrayList<>();
        if (stdout == null || stdout.isEmpty()) return list;
        for (String rawLine : stdout.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("Snapshot list:") || line.startsWith("ID")) {
                continue;
            }
            Matcher m = SNAPSHOT_LINE_PATTERN.matcher(line);
            if (m.matches()) {
                list.add(new SnapshotInfo(m.group(1), m.group(2), m.group(3), m.group(4).trim()));
            }
        }
        return list;
    }

    // --- Streaming Backup, SHA-256 Verification & Interrupted-Backup Recovery ---

    public BackupResult backupDisk(File sourceDisk,
                                   String format,
                                   File backupDir,
                                   String backupFileName,
                                   String fsType,
                                   long freeBytes,
                                   boolean allowOverwrite,
                                   VmRuntime.State vmState,
                                   String ownerId,
                                   AtomicBoolean cancelFlag,
                                   SafDiskStorageManager.TransferProgressListener listener) {
        if (vmState != null && vmState != VmRuntime.State.STOPPED && vmState != VmRuntime.State.ERROR) {
            return new BackupResult(false, false, null, null,
                    "VM must be stopped before backing up its virtual disk (state=" + vmState + ")");
        }
        DiskFormatCapabilities.IntegrityReport health = DiskFormatCapabilities.inspectImage(sourceDisk, format);
        if (!health.isHealthy()) {
            return new BackupResult(false, false, null, null, "Cannot back up invalid disk: " + health.message);
        }
        if (!backupDir.exists() && !backupDir.mkdirs()) {
            return new BackupResult(false, false, null, null, "Failed creating backup dir");
        }
        String safeName = StorageManager.sanitizeFilename(backupFileName);
        if (safeName.toLowerCase(Locale.US).endsWith(".iso")) {
            return new BackupResult(false, false, null, null, "Backup filename must not end with .iso");
        }
        File target;
        try {
            target = PathSecurity.resolveContainedFile(backupDir, safeName);
        } catch (IOException | SecurityException ex) {
            return new BackupResult(false, false, null, null, ex.getMessage());
        }
        if (target.exists() && !allowOverwrite) {
            return new BackupResult(false, false, null, null,
                    "Refusing to overwrite existing backup: " + target.getName());
        }

        long totalBytes = sourceDisk.length();
        StorageManager.FitCheckResult fit = StorageManager.checkFileFits(totalBytes, fsType, freeBytes);
        if (!fit.ok) {
            return new BackupResult(false, false, null, null, fit.reason);
        }

        File partFile = new File(backupDir, safeName + ".backup.part");
        File journalFile = new File(backupDir, safeName + ".inprogress.json");
        long copied = 0L;
        boolean completed = false;
        boolean locked = false;
        try {
            lockRegistry.acquire(sourceDisk, ownerId, "backup", DiskLockRegistry.LockMode.READ_ONLY);
            locked = true;
            writeJsonAtomic(journalFile, new JSONObject()
                    .put("source", sourceDisk.getName())
                    .put("part", partFile.getName())
                    .put("startedAtMs", System.currentTimeMillis()));

            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream in = new DigestInputStream(new FileInputStream(sourceDisk), sha);
                 FileOutputStream out = new FileOutputStream(partFile)) {
                byte[] buf = new byte[STREAM_BUF_BYTES];
                int r;
                while ((r = in.read(buf)) != -1) {
                    if (cancelFlag != null && cancelFlag.get()) {
                        return new BackupResult(false, true, null, null, "Backup cancelled by user");
                    }
                    out.write(buf, 0, r);
                    copied += r;
                    if (listener != null) {
                        listener.onProgress(copied, totalBytes);
                    }
                }
                out.flush();
                out.getFD().sync();
            }
            if (copied != totalBytes) {
                return new BackupResult(false, false, null, null,
                        "Incomplete backup: expected " + totalBytes + " bytes, wrote " + copied);
            }
            String shaHex = bytesToHex(sha.digest());
            if (target.exists() && allowOverwrite && !target.delete()) {
                return new BackupResult(false, false, null, null, "Failed replacing existing backup file");
            }
            if (!partFile.renameTo(target)) {
                return new BackupResult(false, false, null, null, "Atomic rename failed for backup file");
            }
            BackupManifest manifest = new BackupManifest(
                    sourceDisk.getName(), target.getName(), format, copied, shaHex, System.currentTimeMillis());
            writeJsonAtomic(manifestFileFor(target), manifest.toJson());
            completed = true;
            return new BackupResult(true, false, target, manifest, "Backup created and SHA-256 verified");
        } catch (IOException | JSONException | IllegalStateException | NoSuchAlgorithmException ex) {
            return new BackupResult(false, false, null, null, "Backup failed: " + ex.getMessage());
        } finally {
            if (locked) {
                lockRegistry.release(sourceDisk, ownerId, "backup");
            }
            if (!completed && partFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                partFile.delete();
            }
            if (journalFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                journalFile.delete();
            }
        }
    }

    public boolean verifyBackup(File backupFile) {
        if (backupFile == null || !backupFile.isFile()) return false;
        BackupManifest manifest = loadManifest(backupFile);
        if (manifest == null) return false;
        if (backupFile.length() != manifest.sizeBytes) return false;
        if (!DiskFormatCapabilities.inspectImage(backupFile, manifest.format).isHealthy()) return false;
        try {
            String actualSha = MediaIntegrityVerifier.computeFileDigest(backupFile, "SHA-256");
            return MediaIntegrityVerifier.constantTimeEqualsHex(manifest.sha256Hex, actualSha);
        } catch (IOException ex) {
            return false;
        }
    }

    public BackupManifest loadManifest(File backupFile) {
        File mf = manifestFileFor(backupFile);
        if (!mf.isFile()) return null;
        try (FileInputStream in = new FileInputStream(mf)) {
            byte[] buf = new byte[(int) mf.length()];
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return BackupManifest.fromJson(new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * Cleans up orphaned {@code .backup.part} and {@code .inprogress.json} artifacts left
     * behind by a crash or power loss without touching any verified backups.
     */
    public RecoveryReport recoverInterruptedBackups(File backupDir) {
        if (backupDir == null || !backupDir.isDirectory()) {
            return new RecoveryReport(0, 0, 0);
        }
        File[] files = backupDir.listFiles();
        if (files == null) {
            return new RecoveryReport(0, 0, 0);
        }
        int removedParts = 0;
        int removedJournals = 0;
        int intact = 0;
        for (File f : files) {
            String n = f.getName();
            if (n.endsWith(".backup.part")) {
                if (f.delete()) removedParts++;
            } else if (n.endsWith(".inprogress.json")) {
                if (f.delete()) removedJournals++;
            } else if (!n.endsWith(".backup.json") && !n.endsWith(".tmp")) {
                if (verifyBackup(f)) intact++;
            }
        }
        return new RecoveryReport(removedParts, removedJournals, intact);
    }

    private void ensureSnapshotSupport(String qemuImgPath, File diskFile, String format) throws IOException {
        DiskFormatCapabilities.FormatSpec spec = DiskFormatCapabilities.getSpec(format);
        if (spec == null) {
            throw new IllegalArgumentException("Unsupported disk format: " + format);
        }
        if (!spec.supportsInternalSnapshots) {
            throw new UnsupportedOperationException(
                    "Internal QEMU snapshots are NOT supported for format '" + spec.id + "'. "
                            + spec.limitationNote);
        }
        if (qemuImgExecutor == null || qemuImgPath == null || qemuImgPath.trim().isEmpty()) {
            throw new IOException("Genuine QEMU snapshots require an executable qemu-img binary (libqemu-img.so)");
        }
        DiskFormatCapabilities.IntegrityReport report = DiskFormatCapabilities.inspectImage(diskFile, format);
        if (!report.isHealthy()) {
            throw new IOException("Cannot operate on unhealthy disk: " + report.message);
        }
    }

    private static void requireStopped(VmRuntime.State vmState, String op) {
        if (vmState != null && vmState != VmRuntime.State.STOPPED && vmState != VmRuntime.State.ERROR) {
            throw new IllegalStateException("VM must be stopped before " + op + " (state=" + vmState + ")");
        }
    }

    private static File manifestFileFor(File backupFile) {
        return new File(backupFile.getParentFile(), backupFile.getName() + ".backup.json");
    }

    private static void writeJsonAtomic(File target, JSONObject json) throws IOException, JSONException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(json.toString(2).getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (target.exists()) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Atomic rename failed for " + target.getName());
        }
    }

    private static String bytesToHex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }
}
