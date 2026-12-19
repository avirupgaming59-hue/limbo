/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.console;

import com.max2idea.android.limbo.qmp.QmpSession;

import org.json.JSONObject;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Real loopback TCP socket integration tests for isolated per-VM QMP sessions
 * and serial console transports.
 */
public class QmpAndSerialIntegrationTest {

    @Test
    public void qmpSessionsAreIsolatedAndHandleCommandsMalformedJsonAndDisconnect() throws Exception {
        try (ServerSocket serverA = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
             ServerSocket serverB = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {

            Thread threadA = new Thread(() -> serveMockQmp(serverA, "running", false), "MockQmpA");
            Thread threadB = new Thread(() -> serveMockQmp(serverB, "paused", true), "MockQmpB");
            threadA.setDaemon(true);
            threadB.setDaemon(true);
            threadA.start();
            threadB.start();

            try (QmpSession sessionA = new QmpSession("vm-a", "127.0.0.1", serverA.getLocalPort(), 2000);
                 QmpSession sessionB = new QmpSession("vm-b", "127.0.0.1", serverB.getLocalPort(), 2000)) {

                sessionA.connect();
                sessionB.connect();

                JSONObject statusA = sessionA.queryStatus();
                assertEquals("running", statusA.getJSONObject("return").getString("status"));

                // VM-B returns malformed JSON; must fail cleanly without affecting VM-A
                try {
                    sessionB.queryStatus();
                    fail("Expected IOException for malformed QMP JSON");
                } catch (Exception expected) {
                    // Expected
                }

                // VM-A remains completely healthy after VM-B failure
                JSONObject pauseA = sessionA.pause();
                assertTrue(pauseA.has("return"));
                assertTrue(sessionA.isConnected());
            }
        }
    }

    @Test
    public void serialTransportsDoNotMixOutputAndFireSingleDisconnect() throws Exception {
        try (ServerSocket serialSrvA = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
             ServerSocket serialSrvB = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {

            Thread tA = new Thread(() -> serveMockSerial(serialSrvA, "ALPHA_BOOT_OK\n"), "MockSerialA");
            Thread tB = new Thread(() -> serveMockSerial(serialSrvB, "BETA_BOOT_OK\n"), "MockSerialB");
            tA.setDaemon(true);
            tB.setDaemon(true);
            tA.start();
            tB.start();

            CountDownLatch dataLatchA = new CountDownLatch(1);
            CountDownLatch dataLatchB = new CountDownLatch(1);
            AtomicInteger disconnectCountA = new AtomicInteger(0);

            SerialTransport serialA = new SerialTransport("vm-a", null, serialSrvA.getLocalPort(), false, false);
            SerialTransport serialB = new SerialTransport("vm-b", null, serialSrvB.getLocalPort(), false, false);

            serialA.addListener(new SerialTransport.SerialListener() {
                @Override public void onConnected(String vmId) {}
                @Override public void onDataReceived(String vmId, String text) { dataLatchA.countDown(); }
                @Override public void onError(String vmId, String error) {}
                @Override public void onDisconnected(String vmId) { disconnectCountA.incrementAndGet(); }
            });
            serialB.addListener(new SerialTransport.SerialListener() {
                @Override public void onConnected(String vmId) {}
                @Override public void onDataReceived(String vmId, String text) { dataLatchB.countDown(); }
                @Override public void onError(String vmId, String error) {}
                @Override public void onDisconnected(String vmId) {}
            });

            serialA.connect();
            serialB.connect();
            assertTrue(dataLatchA.await(3, TimeUnit.SECONDS));
            assertTrue(dataLatchB.await(3, TimeUnit.SECONDS));

            serialA.writeLine("uname -a");
            Thread.sleep(100);

            List<String> linesA = serialA.getBufferedOutput();
            List<String> linesB = serialB.getBufferedOutput();
            assertTrue(linesA.contains("ALPHA_BOOT_OK"));
            assertFalse(linesA.contains("BETA_BOOT_OK"));
            assertTrue(linesB.contains("BETA_BOOT_OK"));
            assertFalse(linesB.contains("ALPHA_BOOT_OK"));

            serialA.disconnect();
            serialB.disconnect();
            Thread.sleep(100);
            // Must fire onDisconnected exactly once per connection lifecycle
            assertEquals(1, disconnectCountA.get());
        }
    }

    private static void serveMockQmp(ServerSocket server, String status, boolean sendMalformedAfterCaps) {
        try (Socket client = server.accept();
             BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8), true)) {

            out.println("{\"QMP\":{\"version\":{\"qemu\":{\"major\":9,\"minor\":1,\"micro\":2}}}}");
            String line;
            while ((line = in.readLine()) != null) {
                if (line.contains("qmp_capabilities")) {
                    out.println("{\"return\":{}}");
                } else if (sendMalformedAfterCaps) {
                    out.println("{not-valid-json");
                } else if (line.contains("query-status")) {
                    out.println("{\"return\":{\"status\":\"" + status + "\"}}");
                } else {
                    out.println("{\"return\":{}}");
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void serveMockSerial(ServerSocket server, String banner) {
        try (Socket client = server.accept();
             BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8), true)) {
            out.print(banner);
            out.flush();
            String line;
            while ((line = in.readLine()) != null) {
                out.println("ECHO:" + line);
                out.flush();
            }
        } catch (Exception ignored) {
        }
    }
}
