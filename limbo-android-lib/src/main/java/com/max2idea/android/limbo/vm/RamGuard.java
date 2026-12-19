/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import android.app.ActivityManager;
import android.content.Context;

/**
 * Memory safety guard for constrained Android 11 (3-4 GB RAM) devices.
 * Evaluates available host RAM, existing VM allocations, and a safety margin
 * before allowing another VM to start.
 */
public final class RamGuard {

    public static final int DEFAULT_SAFETY_MARGIN_MB = 512;
    public static final int DEFAULT_WARN_HEADROOM_MB = 256;
    private static final long BYTES_PER_MB = 1024L * 1024L;

    public enum Status {
        SAFE, WARN, REJECT
    }

    public static final class Decision {
        public final Status status;
        public final long availableHostMB;
        public final long reservedByRunningVmsMB;
        public final long requestedMB;
        public final long remainingAfterLaunchMB;
        public final String message;

        public Decision(Status status, long availableHostMB, long reservedByRunningVmsMB,
                        long requestedMB, long remainingAfterLaunchMB, String message) {
            this.status = status;
            this.availableHostMB = availableHostMB;
            this.reservedByRunningVmsMB = reservedByRunningVmsMB;
            this.requestedMB = requestedMB;
            this.remainingAfterLaunchMB = remainingAfterLaunchMB;
            this.message = message;
        }

        public boolean isAllowed() {
            return status != Status.REJECT;
        }
    }

    private RamGuard() {
    }

    /**
     * Pure-Java RAM evaluation suitable for JVM unit testing and runtime enforcement.
     */
    public static Decision evaluate(long availableHostMB,
                                    long reservedByRunningVmsMB,
                                    long requestedMB,
                                    long safetyMarginMB,
                                    boolean lowMemoryFlag) {
        if (requestedMB <= 0) {
            return new Decision(Status.REJECT, availableHostMB, reservedByRunningVmsMB,
                    requestedMB, 0, "Invalid VM RAM request: " + requestedMB + " MB");
        }
        long safeMargin = Math.max(128L, safetyMarginMB);
        long safeAvailable = Math.max(0L, availableHostMB - reservedByRunningVmsMB);
        long remaining = safeAvailable - requestedMB - safeMargin;

        if (lowMemoryFlag) {
            return new Decision(Status.REJECT, availableHostMB, reservedByRunningVmsMB,
                    requestedMB, remaining,
                    "Android reports low-memory state; stop running apps/VMs before launching "
                            + requestedMB + " MB VM.");
        }
        if (remaining < 0) {
            return new Decision(Status.REJECT, availableHostMB, reservedByRunningVmsMB,
                    requestedMB, remaining,
                    "Insufficient RAM: requested " + requestedMB + " MB with " + safeMargin
                            + " MB safety margin, available=" + safeAvailable + " MB.");
        }
        if (remaining < DEFAULT_WARN_HEADROOM_MB) {
            return new Decision(Status.WARN, availableHostMB, reservedByRunningVmsMB,
                    requestedMB, remaining,
                    "Tight memory headroom (" + remaining + " MB remaining after launch). Consider lowering RAM.");
        }
        return new Decision(Status.SAFE, availableHostMB, reservedByRunningVmsMB,
                requestedMB, remaining,
                "RAM check OK (" + remaining + " MB headroom after safety margin).");
    }

    /**
     * Queries Android ActivityManager.MemoryInfo and evaluates launch safety.
     */
    public static Decision checkLaunch(Context context, long reservedByRunningVmsMB,
                                       long requestedMB, long safetyMarginMB) {
        ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) {
            return new Decision(Status.WARN, 0, reservedByRunningVmsMB, requestedMB, 0,
                    "Unable to query ActivityManager.MemoryInfo; proceeding with caution.");
        }
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        long availMB = info.availMem / BYTES_PER_MB;
        return evaluate(availMB, reservedByRunningVmsMB, requestedMB, safetyMarginMB, info.lowMemory);
    }
}
