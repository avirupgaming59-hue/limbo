/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import com.max2idea.android.limbo.security.PathSecurity;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Thread-safe disk lock registry preventing accidental deletion of active VM disks
 * and conflicting concurrent writable attachments across VMs or storage operations.
 *
 * <p>Allows multiple concurrent READ-ONLY locks on the same disk image, while enforcing
 * strict mutual exclusion for any READ-WRITE attachment or destructive operation
 * (resize, backup restore, delete, move, rename, snapshot mutation).
 */
public class DiskLockRegistry {

    public enum LockMode {
        READ_ONLY,
        READ_WRITE
    }

    public static final class LockEntry {
        public final String ownerId;
        public final String operation;
        public final LockMode mode;
        public final long acquiredAtMs;

        public LockEntry(String ownerId, String operation, LockMode mode, long acquiredAtMs) {
            this.ownerId = ownerId;
            this.operation = operation;
            this.mode = mode;
            this.acquiredAtMs = acquiredAtMs;
        }
    }

    private final Map<String, List<LockEntry>> locksByCanonicalPath = new HashMap<>();

    public synchronized void acquire(File diskFile, String ownerId, String operation, LockMode mode)
            throws IOException {
        if (diskFile == null || ownerId == null || ownerId.trim().isEmpty()) {
            throw new IllegalArgumentException("diskFile and ownerId are required");
        }
        String key = canonicalKey(diskFile);
        String safeOwner = PathSecurity.sanitizeVmId(ownerId);
        List<LockEntry> current = locksByCanonicalPath.computeIfAbsent(key, k -> new ArrayList<>());

        if (mode == LockMode.READ_WRITE && !current.isEmpty()) {
            LockEntry holder = current.get(0);
            throw new IllegalStateException("Disk is already locked by " + holder.ownerId
                    + " (" + holder.operation + ", " + holder.mode + "): " + diskFile.getName());
        }
        if (mode == LockMode.READ_ONLY) {
            for (LockEntry e : current) {
                if (e.mode == LockMode.READ_WRITE) {
                    throw new IllegalStateException("Disk is exclusively locked for write by "
                            + e.ownerId + " (" + e.operation + "): " + diskFile.getName());
                }
            }
        }
        current.add(new LockEntry(safeOwner, operation == null ? "use" : operation, mode,
                System.currentTimeMillis()));
    }

    public synchronized void release(File diskFile, String ownerId, String operation) {
        if (diskFile == null || ownerId == null) return;
        String key = canonicalKey(diskFile);
        List<LockEntry> current = locksByCanonicalPath.get(key);
        if (current == null) return;
        String safeOwner = PathSecurity.sanitizeVmId(ownerId);
        current.removeIf(e -> e.ownerId.equals(safeOwner)
                && (operation == null || e.operation.equals(operation)));
        if (current.isEmpty()) {
            locksByCanonicalPath.remove(key);
        }
    }

    /**
     * Releases every lock held by {@code ownerId} across all disks (e.g., on VM stop or crash).
     */
    public synchronized int releaseAllForOwner(String ownerId) {
        if (ownerId == null || ownerId.trim().isEmpty()) return 0;
        String safeOwner = PathSecurity.sanitizeVmId(ownerId);
        int released = 0;
        List<String> emptyKeys = new ArrayList<>();
        for (Map.Entry<String, List<LockEntry>> entry : locksByCanonicalPath.entrySet()) {
            int before = entry.getValue().size();
            entry.getValue().removeIf(e -> e.ownerId.equals(safeOwner));
            released += (before - entry.getValue().size());
            if (entry.getValue().isEmpty()) {
                emptyKeys.add(entry.getKey());
            }
        }
        for (String key : emptyKeys) {
            locksByCanonicalPath.remove(key);
        }
        return released;
    }

    public synchronized boolean isLocked(File diskFile) {
        if (diskFile == null) return false;
        List<LockEntry> current = locksByCanonicalPath.get(canonicalKey(diskFile));
        return current != null && !current.isEmpty();
    }

    public synchronized boolean isWriteLocked(File diskFile) {
        if (diskFile == null) return false;
        List<LockEntry> current = locksByCanonicalPath.get(canonicalKey(diskFile));
        if (current == null) return false;
        for (LockEntry e : current) {
            if (e.mode == LockMode.READ_WRITE) return true;
        }
        return false;
    }

    public synchronized List<LockEntry> getLocks(File diskFile) {
        if (diskFile == null) return Collections.emptyList();
        List<LockEntry> current = locksByCanonicalPath.get(canonicalKey(diskFile));
        return current == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(current));
    }

    private static String canonicalKey(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException ex) {
            return file.getAbsolutePath();
        }
    }
}
