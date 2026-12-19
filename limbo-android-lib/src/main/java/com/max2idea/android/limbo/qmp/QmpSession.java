/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.qmp;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import com.max2idea.android.limbo.security.NetworkSecurityPolicy;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * Isolated per-VM QMP session supporting Unix-domain sockets (default) and loopback TCP.
 * Uses no global static state so a QMP failure or timeout in one VM never impacts another VM.
 */
public class QmpSession implements Closeable {

    private static final String QMP_CAPABILITIES = "{ \"execute\": \"qmp_capabilities\" }";
    private static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final int MAX_GREETING_LINES = 16;
    private static final int MAX_RESPONSE_LINES = 64;

    private final String vmId;
    private final String unixSocketPath;
    private final String tcpHost;
    private final int tcpPort;
    private final boolean useUnixSocket;
    private final int timeoutMs;

    private LocalSocket localSocket;
    private Socket tcpSocket;
    private PrintWriter writer;
    private BufferedReader reader;
    private volatile boolean connected;

    public QmpSession(String vmId, String unixSocketPath) {
        this(vmId, unixSocketPath, null, 0, true, DEFAULT_TIMEOUT_MS);
    }

    public QmpSession(String vmId, String tcpHost, int tcpPort, int timeoutMs) {
        this(vmId, null, tcpHost, tcpPort, false, timeoutMs);
    }

    private QmpSession(String vmId, String unixSocketPath, String tcpHost, int tcpPort,
                       boolean useUnixSocket, int timeoutMs) {
        this.vmId = vmId != null ? vmId : "vm-unknown";
        this.unixSocketPath = unixSocketPath;
        this.tcpHost = tcpHost != null ? tcpHost : NetworkSecurityPolicy.LOOPBACK_HOST;
        this.tcpPort = tcpPort;
        this.useUnixSocket = useUnixSocket;
        this.timeoutMs = Math.max(250, timeoutMs);
    }

    public String getVmId() {
        return vmId;
    }

    public boolean isConnected() {
        return connected;
    }

    public synchronized void connect() throws IOException {
        if (connected) {
            return;
        }
        try {
            if (useUnixSocket) {
                if (unixSocketPath == null || unixSocketPath.trim().isEmpty()) {
                    throw new IOException("QMP Unix socket path is empty for VM " + vmId);
                }
                localSocket = new LocalSocket();
                localSocket.connect(new LocalSocketAddress(unixSocketPath.trim(), LocalSocketAddress.Namespace.FILESYSTEM));
                localSocket.setSoTimeout(timeoutMs);
                writer = new PrintWriter(new OutputStreamWriter(localSocket.getOutputStream(), StandardCharsets.UTF_8), true);
                reader = new BufferedReader(new InputStreamReader(localSocket.getInputStream(), StandardCharsets.UTF_8));
            } else {
                if (!NetworkSecurityPolicy.isValidPort(tcpPort)) {
                    throw new IOException("Invalid QMP TCP port: " + tcpPort);
                }
                tcpSocket = new Socket();
                tcpSocket.connect(new InetSocketAddress(tcpHost, tcpPort), timeoutMs);
                tcpSocket.setSoTimeout(timeoutMs);
                writer = new PrintWriter(new OutputStreamWriter(tcpSocket.getOutputStream(), StandardCharsets.UTF_8), true);
                reader = new BufferedReader(new InputStreamReader(tcpSocket.getInputStream(), StandardCharsets.UTF_8));
            }

            // Read optional QMP greeting banner before issuing qmp_capabilities
            readUntilGreetingOrResponse(MAX_GREETING_LINES, true);
            JSONObject capResp = executeRaw(QMP_CAPABILITIES);
            if (!capResp.has("return")) {
                throw new IOException("QMP capabilities negotiation failed for VM " + vmId + ": " + capResp);
            }
            connected = true;
        } catch (IOException | RuntimeException e) {
            close();
            if (e instanceof IOException) {
                throw (IOException) e;
            }
            throw new IOException("QMP connect failed for VM " + vmId + ": " + e.getMessage(), e);
        }
    }

    public synchronized void reconnect() throws IOException {
        close();
        connect();
    }

    public synchronized JSONObject execute(String jsonCommand) throws IOException {
        if (!connected) {
            connect();
        }
        if (jsonCommand == null || jsonCommand.trim().isEmpty()) {
            throw new IOException("QMP command is empty");
        }
        // Validate outbound command is valid JSON before sending
        try {
            new JSONObject(jsonCommand);
        } catch (JSONException e) {
            throw new IOException("Malformed outbound QMP JSON command: " + e.getMessage(), e);
        }
        return executeRaw(jsonCommand);
    }

    public JSONObject queryStatus() throws IOException {
        return execute(QmpClient.getStateCommand());
    }

    public JSONObject pause() throws IOException {
        return execute(QmpClient.getStopVMCommand());
    }

    public JSONObject resume() throws IOException {
        return execute(QmpClient.getContinueVMCommand());
    }

    public JSONObject systemPowerDown() throws IOException {
        return execute(QmpClient.getPowerDownCommand());
    }

    public JSONObject systemReset() throws IOException {
        return execute(QmpClient.getResetCommand());
    }

    public JSONObject quit() throws IOException {
        return execute(QmpClient.getQuitCommand());
    }

    private JSONObject executeRaw(String command) throws IOException {
        if (writer == null || reader == null) {
            throw new IOException("QMP stream not initialized for VM " + vmId);
        }
        writer.println(command);
        if (writer.checkError()) {
            connected = false;
            throw new IOException("QMP write failed for VM " + vmId);
        }
        return readUntilGreetingOrResponse(MAX_RESPONSE_LINES, false);
    }

    private JSONObject readUntilGreetingOrResponse(int maxLines, boolean expectGreeting) throws IOException {
        for (int i = 0; i < maxLines; i++) {
            String line = reader.readLine();
            if (line == null) {
                connected = false;
                throw new IOException("QMP connection closed unexpectedly for VM " + vmId);
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            JSONObject obj;
            try {
                obj = new JSONObject(trimmed);
            } catch (JSONException e) {
                throw new IOException("Malformed QMP JSON response from VM " + vmId + ": " + trimmed, e);
            }
            if (expectGreeting && obj.has("QMP")) {
                return obj;
            }
            // Skip asynchronous QMP events while awaiting command response
            if (obj.has("event")) {
                continue;
            }
            if (obj.has("return") || obj.has("error")) {
                return obj;
            }
            if (expectGreeting) {
                return obj;
            }
        }
        throw new IOException("Timed out waiting for QMP JSON reply from VM " + vmId);
    }

    @Override
    public synchronized void close() {
        connected = false;
        closeQuietly(writer);
        closeQuietly(reader);
        closeQuietly(localSocket);
        closeQuietly(tcpSocket);
        writer = null;
        reader = null;
        localSocket = null;
        tcpSocket = null;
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
