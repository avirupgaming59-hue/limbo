/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.storage;

import android.content.Context;

import com.max2idea.android.limbo.security.PathSecurity;

import java.io.File;

/**
 * Manages per-VM POSIX staging directories for VirtIO-9P host shared folders.
 * Raw Android content:// URIs are never passed directly to QEMU 9P.
 */
public final class SharedFolderManager {

    public static final String DEFAULT_MOUNT_TAG = "hostshare";
    public static final String GUEST_MOUNT_COMMAND =
            "mount -t 9p -o trans=virtio,version=9p2000.L hostshare /mnt/share";
    public static final String FALLBACK_GUIDANCE =
            "For Windows guests or SAF-only folders without POSIX backing, use SFTP over loopback SSH forwarding or local WebDAV.";

    private SharedFolderManager() {
    }

    public static File getStagingDirForVm(Context context, String vmId) {
        String safeId = PathSecurity.sanitizeVmId(vmId);
        File base = new File(StorageManager.getPrimaryVmsDir(context), safeId);
        File shareDir = new File(base, "share");
        if (!shareDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            shareDir.mkdirs();
        }
        return shareDir;
    }

    public static boolean isValidPosixSharePath(String path) {
        if (!PathSecurity.isSafeBackingChainPath(path)) {
            return false;
        }
        File dir = new File(path);
        return dir.exists() && dir.isDirectory() && dir.canRead();
    }

    public static String build9pSecurityModel(boolean readOnly) {
        return readOnly ? "mapped-xattr,readonly=on" : "mapped-xattr";
    }
}
