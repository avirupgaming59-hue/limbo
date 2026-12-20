/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.linux;

import com.max2idea.android.limbo.console.SerialTransport;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Real terminal-only guest serial console session.
 *
 * <p>NEVER simulates commands or a fake shell: strictly shuttles live bytes between
 * the user interface / caller and the actual QEMU guest UART stream (or {@link SerialTransport}).
 * Provides incremental UTF-8 decoding (safe across split multibyte sequences), optional
 * ANSI escape stripping, control-key encoding, backspace/newline handling, resize helper,
 * and clean state clearing after VM shutdown.
 */
public class GuestTerminalSession implements Closeable {

    private static final Pattern ANSI_ESCAPE_PATTERN =
            Pattern.compile("\\u001B\\[[0-9;?=]*[A-Za-z]|\\u001B\\][^\\u0007]*\\u0007");
    private static final int MAX_HISTORY_CHARS = 64 * 1024;
    private static final int READ_BUF_BYTES = 4096;

    public interface OutputListener {
        void onOutput(String text);

        void onClosed(String reason);
    }

    public enum ControlKey {
        ENTER(new byte[]{'\r'}),
        NEWLINE(new byte[]{'\n'}),
        BACKSPACE(new byte[]{0x7F}),
        TAB(new byte[]{'\t'}),
        ESCAPE(new byte[]{0x1B}),
        CTRL_C(new byte[]{0x03}),
        CTRL_D(new byte[]{0x04}),
        CTRL_L(new byte[]{0x0C}),
        CTRL_Z(new byte[]{0x1A}),
        ARROW_UP(new byte[]{0x1B, '[', 'A'}),
        ARROW_DOWN(new byte[]{0x1B, '[', 'B'}),
        ARROW_RIGHT(new byte[]{0x1B, '[', 'C'}),
        ARROW_LEFT(new byte[]{0x1B, '[', 'D'});

        public final byte[] sequence;

        ControlKey(byte[] sequence) {
            this.sequence = sequence;
        }
    }

    private final String vmId;
    private final boolean stripAnsi;
    private final SerialTransport serialTransport;
    private final StringBuilder history = new StringBuilder();
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final CharsetDecoder utf8Decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
    private ByteBuffer carryBytes = ByteBuffer.allocate(16);

    private InputStream inputStream;
    private OutputStream outputStream;
    private Thread pumpThread;
    private OutputListener listener;
    private int terminalCols = 80;
    private int terminalRows = 24;

    public GuestTerminalSession(String vmId, SerialTransport serialTransport, boolean stripAnsi) {
        this.vmId = vmId;
        this.serialTransport = serialTransport;
        this.stripAnsi = stripAnsi;
    }

    public GuestTerminalSession(String vmId, InputStream inputStream, OutputStream outputStream, boolean stripAnsi) {
        this.vmId = vmId;
        this.serialTransport = null;
        this.inputStream = inputStream;
        this.outputStream = outputStream;
        this.stripAnsi = stripAnsi;
    }

    public void setListener(OutputListener listener) {
        this.listener = listener;
    }

    public boolean isActive() {
        return active.get();
    }

    public int getTerminalCols() {
        return terminalCols;
    }

    public int getTerminalRows() {
        return terminalRows;
    }

    public void setTerminalSize(int cols, int rows) {
        this.terminalCols = Math.max(20, Math.min(400, cols));
        this.terminalRows = Math.max(5, Math.min(200, rows));
    }

    public synchronized void start() throws IOException {
        if (active.get()) {
            return;
        }
        if (serialTransport != null) {
            serialTransport.addListener(transportBridge);
            if (!serialTransport.isConnected()) {
                serialTransport.connect();
            }
            active.set(true);
            return;
        }
        if (inputStream == null || outputStream == null) {
            throw new IOException("No live guest console stream attached for VM " + vmId);
        }
        active.set(true);
        pumpThread = new Thread(this::pumpInputLoop, "GuestConsole-" + vmId);
        pumpThread.setDaemon(true);
        pumpThread.start();
    }

    public synchronized void reconnect() throws IOException {
        if (serialTransport != null) {
            serialTransport.reconnect();
            active.set(true);
            return;
        }
        throw new IOException("Direct pipe stream does not support automatic reconnect; restart VM or reattach socket.");
    }

    public synchronized void sendText(String text) throws IOException {
        if (!active.get()) {
            throw new IOException("Guest terminal session is not active");
        }
        if (text == null || text.isEmpty()) {
            return;
        }
        String normalized = text.replace("\r\n", "\r").replace("\n", "\r");
        writeRawBytes(normalized.getBytes(StandardCharsets.UTF_8));
    }

    public synchronized void sendLine(String line) throws IOException {
        sendText((line == null ? "" : line) + "\r");
    }

    public synchronized void sendControlKey(ControlKey key) throws IOException {
        if (!active.get() || key == null) {
            throw new IOException("Guest terminal session is not active");
        }
        writeRawBytes(key.sequence);
    }

    /**
     * Feeds raw bytes through the incremental UTF-8 decoder (handles split multibyte sequences).
     */
    public synchronized String decodeChunk(byte[] bytes, int offset, int length) {
        if (length <= 0) {
            return "";
        }
        int needed = carryBytes.position() + length;
        if (needed > carryBytes.capacity()) {
            ByteBuffer expanded = ByteBuffer.allocate(Math.max(needed, carryBytes.capacity() * 2));
            carryBytes.flip();
            expanded.put(carryBytes);
            carryBytes = expanded;
        }
        carryBytes.put(bytes, offset, length);
        carryBytes.flip();

        CharBuffer out = CharBuffer.allocate(carryBytes.remaining() * 2 + 4);
        utf8Decoder.decode(carryBytes, out, false);
        carryBytes.compact();
        out.flip();

        String text = out.toString();
        if (stripAnsi && !text.isEmpty()) {
            text = stripAnsiEscapes(text);
        }
        appendHistory(text);
        return text;
    }

    public static String stripAnsiEscapes(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        return ANSI_ESCAPE_PATTERN.matcher(input).replaceAll("");
    }

    /** Returns an explicit serial stty resize command string when the guest shell is ready. */
    public String buildGuestResizeCommand() {
        return "stty cols " + terminalCols + " rows " + terminalRows + "\r";
    }

    public synchronized String getHistorySnapshot() {
        return history.toString();
    }

    /**
     * Clears buffered terminal history, decoder state, and closes streams cleanly after VM shutdown.
     */
    @Override
    public synchronized void close() {
        boolean wasActive = active.getAndSet(false);
        if (serialTransport != null) {
            serialTransport.removeListener(transportBridge);
            serialTransport.disconnect();
        }
        if (pumpThread != null) {
            pumpThread.interrupt();
            pumpThread = null;
        }
        closeQuietly(inputStream);
        closeQuietly(outputStream);
        inputStream = null;
        outputStream = null;
        history.setLength(0);
        carryBytes.clear();
        utf8Decoder.reset();
        if (wasActive && listener != null) {
            listener.onClosed("Console closed and cleared");
        }
    }

    private void writeRawBytes(byte[] bytes) throws IOException {
        if (serialTransport != null) {
            serialTransport.write(new String(bytes, StandardCharsets.UTF_8));
            return;
        }
        if (outputStream == null) {
            throw new IOException("Guest console output stream unavailable");
        }
        outputStream.write(bytes);
        outputStream.flush();
    }

    private void pumpInputLoop() {
        byte[] buf = new byte[READ_BUF_BYTES];
        String reason = "Guest closed serial console";
        try {
            while (active.get() && inputStream != null) {
                int read = inputStream.read(buf);
                if (read < 0) {
                    break;
                }
                if (read > 0) {
                    String decoded = decodeChunk(buf, 0, read);
                    OutputListener l = listener;
                    if (l != null && !decoded.isEmpty()) {
                        l.onOutput(decoded);
                    }
                }
            }
        } catch (IOException ex) {
            reason = ex.getMessage() != null ? ex.getMessage() : "Console I/O error";
        } finally {
            if (active.getAndSet(false)) {
                OutputListener l = listener;
                if (l != null) {
                    l.onClosed(reason);
                }
            }
        }
    }

    private void appendHistory(String text) {
        if (text.isEmpty()) return;
        history.append(text);
        if (history.length() > MAX_HISTORY_CHARS) {
            history.delete(0, history.length() - MAX_HISTORY_CHARS);
        }
    }

    private final SerialTransport.SerialListener transportBridge = new SerialTransport.SerialListener() {
        @Override
        public void onConnected(String id) {
        }

        @Override
        public void onDataReceived(String id, String text) {
            String out = stripAnsi ? stripAnsiEscapes(text) : text;
            synchronized (GuestTerminalSession.this) {
                appendHistory(out);
            }
            OutputListener l = listener;
            if (l != null && !out.isEmpty()) {
                l.onOutput(out);
            }
        }

        @Override
        public void onError(String id, String error) {
            OutputListener l = listener;
            if (l != null) {
                l.onClosed(error);
            }
        }

        @Override
        public void onDisconnected(String id) {
            active.set(false);
            OutputListener l = listener;
            if (l != null) {
                l.onClosed("Serial transport disconnected");
            }
        }
    };

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignore) {
            }
        }
    }
}
