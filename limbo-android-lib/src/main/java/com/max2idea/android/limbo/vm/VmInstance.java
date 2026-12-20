/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import com.max2idea.android.limbo.security.PathSecurity;

import java.io.File;

/**
 * Isolated virtual machine instance owning dedicated sockets, logs, notification identity,
 * profile configuration, and runtime state.
 */
public class VmInstance {
    private static final int BASE_NOTIFICATION_ID = 2000;

    private final String vmId;
    private volatile VmProfile profile;
    private final VmRuntime runtime;
    private final File instanceDir;
    private final File serialSocketFile;
    private final File qmpSocketFile;
    private final File logFile;
    private final int notificationId;

    public VmInstance(VmProfile profile, File vmsBaseDir) {
        this.vmId = PathSecurity.sanitizeVmId(profile.vmId);
        this.profile = profile;
        this.runtime = new VmRuntime();
        this.instanceDir = new File(vmsBaseDir, this.vmId);
        this.serialSocketFile = new File(this.instanceDir, "serial.sock");
        this.qmpSocketFile = new File(this.instanceDir, "qmp.sock");
        this.logFile = new File(this.instanceDir, "console.log");
        this.notificationId = BASE_NOTIFICATION_ID + (Math.abs(this.vmId.hashCode()) % 10000);
    }

    public String getVmId() {
        return vmId;
    }

    public VmProfile getProfile() {
        return profile;
    }

    /**
     * Replaces configuration only after the manager has verified that this VM is stopped.
     * The instance and its runtime controller continue to reference the same VM identity.
     */
    void replaceProfile(VmProfile replacement) {
        if (replacement == null) {
            throw new IllegalArgumentException("Replacement VM profile must not be null");
        }
        if (!vmId.equals(PathSecurity.sanitizeVmId(replacement.vmId))) {
            throw new IllegalArgumentException("Replacement profile belongs to a different VM");
        }
        java.util.List<String> errors = replacement.validate();
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Invalid replacement VM profile: " + errors.get(0));
        }
        this.profile = replacement;
    }

    public VmRuntime getRuntime() {
        return runtime;
    }

    public File getInstanceDir() {
        return instanceDir;
    }

    public String getSerialSocketPath() {
        return serialSocketFile.getAbsolutePath();
    }

    public String getQmpSocketPath() {
        return qmpSocketFile.getAbsolutePath();
    }

    public String getLogFilePath() {
        return logFile.getAbsolutePath();
    }

    public int getNotificationId() {
        return notificationId;
    }

    public boolean ensureDirectories() {
        return instanceDir.exists() || instanceDir.mkdirs();
    }
}
