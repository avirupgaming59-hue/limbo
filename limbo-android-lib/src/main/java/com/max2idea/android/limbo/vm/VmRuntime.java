/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.vm;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Per-VM runtime state container with a bounded log ring buffer tuned for low-RAM Android devices.
 */
public class VmRuntime {
    public static final int DEFAULT_MAX_LOG_LINES = 500;

    public enum State {
        STOPPED, STARTING, RUNNING, PAUSED, STOPPING, ERROR
    }

    private volatile State state = State.STOPPED;
    private volatile long nativeHandleId = -1L;
    private volatile long startedAtMs = 0L;
    private volatile int allocatedRamMB = 0;
    private volatile int exitCode = 0;
    private volatile String lastError = null;
    private volatile Thread workerThread = null;
    private final Deque<String> logBuffer = new ArrayDeque<>(DEFAULT_MAX_LOG_LINES);
    private final int maxLogLines;

    public VmRuntime() {
        this(DEFAULT_MAX_LOG_LINES);
    }

    public VmRuntime(int maxLogLines) {
        this.maxLogLines = Math.max(50, maxLogLines);
    }

    public State getState() {
        return state;
    }

    public void setState(State state) {
        this.state = state;
    }

    public long getNativeHandleId() {
        return nativeHandleId;
    }

    public void setNativeHandleId(long nativeHandleId) {
        this.nativeHandleId = nativeHandleId;
    }

    public long getStartedAtMs() {
        return startedAtMs;
    }

    public void setStartedAtMs(long startedAtMs) {
        this.startedAtMs = startedAtMs;
    }

    public int getAllocatedRamMB() {
        return allocatedRamMB;
    }

    public void setAllocatedRamMB(int allocatedRamMB) {
        this.allocatedRamMB = Math.max(0, allocatedRamMB);
    }

    public int getExitCode() {
        return exitCode;
    }

    public void setExitCode(int exitCode) {
        this.exitCode = exitCode;
    }

    public String getLastError() {
        return lastError;
    }

    public void setLastError(String lastError) {
        this.lastError = lastError;
    }

    public Thread getWorkerThread() {
        return workerThread;
    }

    public void setWorkerThread(Thread workerThread) {
        this.workerThread = workerThread;
    }

    public synchronized void appendLog(String line) {
        if (line == null) {
            return;
        }
        while (logBuffer.size() >= maxLogLines) {
            logBuffer.pollFirst();
        }
        logBuffer.addLast(line);
    }

    public synchronized List<String> getLogsSnapshot() {
        return new ArrayList<>(logBuffer);
    }

    public synchronized void clearLogs() {
        logBuffer.clear();
    }

    public boolean isActive() {
        State s = this.state;
        return s == State.STARTING || s == State.RUNNING || s == State.PAUSED;
    }
}
