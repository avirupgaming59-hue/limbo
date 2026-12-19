/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.console;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import com.max2idea.android.limbo.security.NetworkSecurityPolicy;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Isolated per-VM serial/UART backend transport supporting local Unix-domain sockets (default)
 * and loopback-only TCP sockets. Provides connect, disconnect, reconnect, live log buffering,
 * and clean shutdown without modifying any XML/UI layout.
 */
public class SerialTransport implements Closeable {
    private static final int MAX_BUFFERED_LINES = 500;
    private static final int READ_BUFFER_SIZE = 4096;
    private static final int CONNECT_TIMEOUT_MS = 5000;

    public interface SerialListener {
        void onConnected(String vmId);
        void onDataReceived(String vmId, String text);
        void onError(String vmId, String error);
        void onDisconnected(String vmId);
    }

    private final String vmId;
    private final String unixSocketPath;
    private final int tcpPort;
    private final boolean useUnixSocket;
    private final boolean lanOptIn;

    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final CopyOnWriteArrayList<SerialListener> listeners = new CopyOnWriteArrayList<>();
    private final Deque<String> lineBuffer = new ArrayDeque<>(MAX_BUFFERED_LINES);

    private LocalSocket localSocket;
    private Socket tcpSocket;
    private InputStream inputStream;
    private OutputStream outputStream;
    private Thread readerThread;

    public SerialTransport(String vmId, String unixSocketPath) {
        this(vmId, unixSocketPath, 0, true, false);
    }

    public SerialTransport(String vmId, String unixSocketPath, int tcpPort, boolean useUnixSocket, boolean lanOptIn) {
        this.vmId = vmId;
        this.unixSocketPath = unixSocketPath;
        this.tcpPort = tcpPort;
        this.useUnixSocket = useUnixSocket;
        this.lanOptIn = lanOptIn;
    }

    public void addListener(SerialListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(SerialListener listener) {
        listeners.remove(listener);
    }

    public boolean isConnected() {
        return connected.get();
    }

    public synchronized void connect() throws IOException {
        if (connected.get()) {
            return;
        }
        if (useUnixSocket) {
            if (unixSocketPath == null || unixSocketPath.trim().isEmpty()) {
                throw new IOException("Serial Unix socket path is empty");
            }
            localSocket = new LocalSocket();
            localSocket.connect(new LocalSocketAddress(unixSocketPath, LocalSocketAddress.Namespace.FILESYSTEM));
            inputStream = localSocket.getInputStream();
            outputStream = localSocket.getOutputStream();
        } else {
            if (!NetworkSecurityPolicy.isValidPort(tcpPort)) {
                throw new IOException("Invalid serial TCP port: " + tcpPort);
            }
            String host = NetworkSecurityPolicy.resolveBindHost(lanOptIn);
            // Clients always connect via loopback even if bound broadly
            String connectHost = NetworkSecurityPolicy.LOOPBACK_HOST;
            tcpSocket = new Socket();
            tcpSocket.connect(new InetSocketAddress(connectHost, tcpPort), CONNECT_TIMEOUT_MS);
            inputStream = tcpSocket.getInputStream();
            outputStream = tcpSocket.getOutputStream();
        }

        connected.set(true);
        notifyConnected();
        startReaderLoop();
    }

    public synchronized void reconnect() throws IOException {
        disconnect();
        connect();
    }

    public synchronized void write(String data) throws IOException {
        if (data == null || !connected.get() || outputStream == null) {
            throw new IOException("Serial transport is not connected");
        }
        outputStream.write(data.getBytes(StandardCharsets.UTF_8));
        outputStream.flush();
    }

    public synchronized void writeLine(String line) throws IOException {
        write((line != null ? line : "") + "\r\n");
    }

    public synchronized void disconnect() {
        boolean wasConnected = connected.getAndSet(false);
        closeQuietly(inputStream);
        closeQuietly(outputStream);
        closeQuietly(localSocket);
        closeQuietly(tcpSocket);
        inputStream = null;
        outputStream = null;
        localSocket = null;
        tcpSocket = null;
        if (readerThread != null) {
            readerThread.interrupt();
            readerThread = null;
        }
        if (wasConnected) {
            notifyDisconnected();
        }
    }

    @Override
    public void close() {
        disconnect();
    }

    public synchronized List<String> getBufferedOutput() {
        return new ArrayList<>(lineBuffer);
    }

    private void startReaderLoop() {
        readerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[READ_BUFFER_SIZE];
                StringBuilder partialLine = new StringBuilder();
                try {
                    while (connected.get() && inputStream != null) {
                        int read = inputStream.read(buf);
                        if (read == -1) {
                            break;
                        }
                        if (read > 0) {
                            String chunk = new String(buf, 0, read, StandardCharsets.UTF_8);
                            appendChunkToBuffer(partialLine, chunk);
                            notifyData(chunk);
                        }
                    }
                } catch (IOException e) {
                    if (connected.get()) {
                        notifyError(e.getMessage() != null ? e.getMessage() : "Serial I/O error");
                    }
                } finally {
                    if (partialLine.length() > 0) {
                        storeLine(partialLine.toString());
                    }
                    if (connected.getAndSet(false)) {
                        notifyDisconnected();
                    }
                }
            }
        }, "SerialReader-" + vmId);
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private void appendChunkToBuffer(StringBuilder partialLine, String chunk) {
        for (int i = 0; i < chunk.length(); i++) {
            char c = chunk.charAt(i);
            if (c == '\n') {
                storeLine(partialLine.toString());
                partialLine.setLength(0);
            } else if (c != '\r') {
                partialLine.append(c);
            }
        }
    }

    private synchronized void storeLine(String line) {
        while (lineBuffer.size() >= MAX_BUFFERED_LINES) {
            lineBuffer.pollFirst();
        }
        lineBuffer.addLast(line);
    }

    private void notifyConnected() {
        for (SerialListener l : listeners) {
            l.onConnected(vmId);
        }
    }

    private void notifyData(String text) {
        for (SerialListener l : listeners) {
            l.onDataReceived(vmId, text);
        }
    }

    private void notifyError(String error) {
        for (SerialListener l : listeners) {
            l.onError(vmId, error);
        }
    }

    private void notifyDisconnected() {
        for (SerialListener l : listeners) {
            l.onDisconnected(vmId);
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }
}
