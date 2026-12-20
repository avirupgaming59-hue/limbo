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

    /**
     * Hardware-calibrated resource caps (e.g., OPPO CPH2269 / OPPO A16 / Helio P35 / Android 11).
     */
    public static final class DeviceResourceProfile {
        public static final DeviceResourceProfile OPPO_CPH2269_LOW_RAM = new DeviceResourceProfile(
                "OPPO CPH2269 / Helio P35 (Android 11 low-RAM)",
                1024, 1536, 2, 4, DEFAULT_SAFETY_MARGIN_MB, false);

        public final String label;
        public final int recommendedMaxGuestRamMB;
        public final int hardMaxGuestRamMB;
        public final int recommendedMaxCpuThreads;
        public final int hardMaxCpuThreads;
        public final int safetyMarginMB;
        public final boolean allowMultipleHeavyVms;

        public DeviceResourceProfile(String label,
                                     int recommendedMaxGuestRamMB,
                                     int hardMaxGuestRamMB,
                                     int recommendedMaxCpuThreads,
                                     int hardMaxCpuThreads,
                                     int safetyMarginMB,
                                     boolean allowMultipleHeavyVms) {
            this.label = label;
            this.recommendedMaxGuestRamMB = recommendedMaxGuestRamMB;
            this.hardMaxGuestRamMB = hardMaxGuestRamMB;
            this.recommendedMaxCpuThreads = recommendedMaxCpuThreads;
            this.hardMaxCpuThreads = hardMaxCpuThreads;
            this.safetyMarginMB = Math.max(128, safetyMarginMB);
            this.allowMultipleHeavyVms = allowMultipleHeavyVms;
        }
    }

    /**
     * Evaluates guest RAM, CPU thread count, and concurrent heavy-VM safety for constrained devices.
     * Never promises multiple resource-intensive VMs can run concurrently on low-RAM Helio P35 hardware.
     */
    public static Decision evaluateResourcePlan(long availableHostMB,
                                                long reservedByRunningVmsMB,
                                                int activeVmCount,
                                                int requestedRamMB,
                                                int requestedCpuThreads,
                                                DeviceResourceProfile profile,
                                                boolean lowMemoryFlag) {
        DeviceResourceProfile p = profile != null ? profile : DeviceResourceProfile.OPPO_CPH2269_LOW_RAM;
        if (requestedCpuThreads < 1 || requestedCpuThreads > p.hardMaxCpuThreads) {
            return new Decision(Status.REJECT, availableHostMB, reservedByRunningVmsMB, requestedRamMB, 0,
                    "CPU thread request " + requestedCpuThreads + " exceeds limit (1-" + p.hardMaxCpuThreads
                            + ") for " + p.label + ".");
        }
        if (requestedRamMB > p.hardMaxGuestRamMB) {
            return new Decision(Status.REJECT, availableHostMB, reservedByRunningVmsMB, requestedRamMB, 0,
                    "Guest RAM " + requestedRamMB + " MB exceeds hard safe limit ("
                            + p.hardMaxGuestRamMB + " MB) for " + p.label + ".");
        }
        if (!p.allowMultipleHeavyVms && activeVmCount >= 1 && (requestedRamMB >= 512 || reservedByRunningVmsMB >= 512)) {
            return new Decision(Status.REJECT, availableHostMB, reservedByRunningVmsMB, requestedRamMB, 0,
                    "Concurrent heavy VMs are blocked on " + p.label
                            + " (activeVms=" + activeVmCount + ", reservedMB=" + reservedByRunningVmsMB + ").");
        }
        Decision ram = evaluate(availableHostMB, reservedByRunningVmsMB, requestedRamMB, p.safetyMarginMB, lowMemoryFlag);
        if (!ram.isAllowed()) {
            return ram;
        }
        if (requestedRamMB > p.recommendedMaxGuestRamMB || requestedCpuThreads > p.recommendedMaxCpuThreads) {
            return new Decision(Status.WARN, availableHostMB, reservedByRunningVmsMB, requestedRamMB,
                    ram.remainingAfterLaunchMB,
                    "Above recommended limits for " + p.label + " (ram=" + requestedRamMB + "/"
                            + p.recommendedMaxGuestRamMB + " MB, vcpu=" + requestedCpuThreads + "/"
                            + p.recommendedMaxCpuThreads + "); performance/stability may degrade.");
        }
        return ram;
    }

    /**
     * Maps Android ComponentCallbacks2 TRIM_MEMORY_* level to an honest safe runtime action.
     */
    public static String recommendTrimAction(int trimLevel) {
        if (trimLevel >= 15 /* TRIM_MEMORY_RUNNING_CRITICAL */ || trimLevel >= 80 /* TRIM_MEMORY_COMPLETE */) {
            return "CRITICAL: Release inactive caches and prompt user to stop running VM gracefully to avoid LMK kill.";
        }
        if (trimLevel >= 10 /* TRIM_MEMORY_RUNNING_LOW */ || trimLevel >= 60 /* TRIM_MEMORY_MODERATE */) {
            return "LOW: Trim inactive VM controller caches and block launching additional VMs.";
        }
        if (trimLevel >= 5 /* TRIM_MEMORY_RUNNING_MODERATE */) {
            return "MODERATE: Release cached diagnostic buffers only; keep active VM running.";
        }
        return "NORMAL: No memory trim action required.";
    }
}
