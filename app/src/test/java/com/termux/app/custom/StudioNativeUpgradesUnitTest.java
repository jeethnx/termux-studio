package com.termux.app.custom;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class StudioNativeUpgradesUnitTest {

    @Test
    public void tunnelTargetSpecParsingHandlesValidAndInvalidInputs() {
        assertArrayEquals(new String[]{"127.0.0.1", "3000"}, StudioTunnelManager.parseTargetSpec("3000"));
        assertArrayEquals(new String[]{"127.0.0.1", "8080"}, StudioTunnelManager.parseTargetSpec("127.0.0.1:8080"));
        assertArrayEquals(new String[]{"192.168.1.42", "5173"}, StudioTunnelManager.parseTargetSpec("192.168.1.42:5173"));
        assertArrayEquals(new String[]{"127.0.0.1", "9000"}, StudioTunnelManager.parseTargetSpec(":9000"));

        assertNull(StudioTunnelManager.parseTargetSpec(""));
        assertNull(StudioTunnelManager.parseTargetSpec("0"));
        assertNull(StudioTunnelManager.parseTargetSpec("70000"));
        assertNull(StudioTunnelManager.parseTargetSpec("notaport"));
        assertNull(StudioTunnelManager.parseTargetSpec("127.0.0.1:abc"));
    }

    @Test
    public void procNetTcpParserDecodesIpv4AndIpv6ListenSockets() {
        List<String> ipv4Lines = Arrays.asList(
            "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode",
            "   0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10200 0 12345",
            "   1: 00000000:0BB8 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10200 0 12346",
            "   2: 0100007F:9999 0100007F:1F90 01 00000000:00000000 00:00000000 00000000 10200 0 12347"
        );
        List<StudioTunnelManager.ListeningPort> v4 = StudioTunnelManager.parseProcNetTcpLines(ipv4Lines, false);
        assertEquals(2, v4.size());
        assertEquals(8080, v4.get(0).port);
        assertEquals("127.0.0.1", v4.get(0).address);
        assertFalse(v4.get(0).lanExposed);

        assertEquals(3000, v4.get(1).port);
        assertEquals("0.0.0.0", v4.get(1).address);
        assertTrue(v4.get(1).lanExposed);

        List<String> ipv6Lines = Arrays.asList(
            "  sl  local_address                         remote_address                        st",
            "   0: 00000000000000000000000000000000:1435 00000000000000000000000000000000:0000 0A",
            "   1: 00000000000000000000000001000000:22B8 00000000000000000000000000000000:0000 0A"
        );
        List<StudioTunnelManager.ListeningPort> v6 = StudioTunnelManager.parseProcNetTcpLines(ipv6Lines, true);
        assertEquals(2, v6.size());
        assertEquals(5173, v6.get(0).port);
        assertEquals("::", v6.get(0).address);
        assertTrue(v6.get(0).lanExposed);

        assertEquals(8888, v6.get(1).port);
        assertEquals("::1", v6.get(1).address);
        assertFalse(v6.get(1).lanExposed);
    }

    @Test
    public void liveLoopbackTunnelRelaysBidirectionalTcpTraffic() throws Exception {
        StudioTunnelManager mgr = StudioTunnelManager.getInstance();
        int forwardPort = -1;
        try (ServerSocket echoServer = new ServerSocket(0, 4, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}))) {
            int backendPort = echoServer.getLocalPort();
            Thread echoThread = new Thread(() -> {
                try (Socket s = echoServer.accept()) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    String line = br.readLine();
                    if (line != null) {
                        s.getOutputStream().write(("ECHO:" + line + "\n").getBytes(StandardCharsets.UTF_8));
                        s.getOutputStream().flush();
                    }
                } catch (Throwable ignored) {}
            });
            echoThread.setDaemon(true);
            echoThread.start();

            // Reserve a free ephemeral local port and immediately hand it to StudioTunnelManager
            try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}))) {
                forwardPort = probe.getLocalPort();
            }

            StudioTunnelManager.ActiveTunnel tunnel = mgr.startForward(forwardPort, "127.0.0.1", backendPort, false);
            assertNotNull(tunnel);
            assertEquals("127.0.0.1", tunnel.bindAddress);

            try (Socket client = new Socket("127.0.0.1", forwardPort)) {
                client.setSoTimeout(5_000);
                OutputStream out = client.getOutputStream();
                out.write("hello-studio\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
                BufferedReader in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                assertEquals("ECHO:hello-studio", in.readLine());
            }

            assertTrue(tunnel.getBytesOut() >= 13);
            assertTrue(tunnel.getBytesIn() >= 18);
            assertTrue(mgr.stopForward(forwardPort));
            forwardPort = -1;
        } finally {
            if (forwardPort > 0) mgr.stopForward(forwardPort);
        }
    }

    @Test
    public void clipboardSecretGuardDetectsKeysAndMasksPreviews() {
        assertTrue(StudioClipboardManager.isLikelySecret("sk-proj-1234567890abcdefABCDEF123456"));
        assertTrue(StudioClipboardManager.isLikelySecret("AIzaSyD1234567890abcdefghijkLMNOP"));
        assertTrue(StudioClipboardManager.isLikelySecret("ghp_1234567890abcdefghij1234567890"));
        assertTrue(StudioClipboardManager.isLikelySecret("AKIAIOSFODNN7EXAMPLE"));
        assertTrue(StudioClipboardManager.isLikelySecret("-----BEGIN OPENSSH PRIVATE KEY-----\nabc"));
        assertTrue(StudioClipboardManager.isLikelySecret("Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload"));

        assertFalse(StudioClipboardManager.isLikelySecret("ls -la /sdcard"));
        assertFalse(StudioClipboardManager.isLikelySecret("git status --short"));
        assertFalse(StudioClipboardManager.isLikelySecret("pkg install python git"));

        String masked = StudioClipboardManager.formatPreview("sk-proj-1234567890abcdef", true);
        assertTrue(masked.contains("••••••"));
        assertFalse(masked.contains("sk-proj"));

        String plain = StudioClipboardManager.formatPreview("echo\nhello world", false);
        assertEquals("echo hello world", plain);
    }

    @Test
    public void diagnosticsDoctorParsesRssAndFormatsSamsungPixelReports() {
        assertEquals(24576L, StudioDiagnosticsDoctor.parseVmRssKbLine("VmRSS:\t   24576 kB"));
        assertEquals(0L, StudioDiagnosticsDoctor.parseVmRssKbLine(null));
        assertEquals(0L, StudioDiagnosticsDoctor.parseVmRssKbLine("VmRSS: invalid"));

        StudioDiagnosticsDoctor.Snapshot pixelSnap = new StudioDiagnosticsDoctor.Snapshot(
            "Google", "Pixel 9 Pro", "16", 36, "arm64-v8a", 16384L, 8, "8 cores (1.20–3.10 GHz)",
            6400, 16384, false, 84, 31.2f, false, false, true, true, false, true,
            Collections.singletonList(new StudioNativeServices.BridgeStatus("Shizuku / rish Bridge", true, 41234, "librish.so ELF • Shizuku ready")),
            Collections.singletonList(new StudioDiagnosticsDoctor.ChildProcessInfo(4242, 12288, "bash -l")),
            2
        );
        String pixelReport = StudioDiagnosticsDoctor.formatPlainReport(pixelSnap);
        assertTrue(pixelReport.contains("16 KB page size"));
        assertTrue(pixelReport.contains("Google Pixel tip"));
        assertTrue(pixelReport.contains("[UP] Shizuku / rish Bridge"));

        StudioDiagnosticsDoctor.Snapshot samsungSnap = new StudioDiagnosticsDoctor.Snapshot(
            "samsung", "SM-S938B", "15", 35, "arm64-v8a", 4096L, 8, "8 cores",
            5120, 12288, false, 90, 30.0f, true, false, true, true, true, false,
            Collections.emptyList(), Collections.emptyList(), 0
        );
        String samsungReport = StudioDiagnosticsDoctor.formatPlainReport(samsungSnap);
        assertTrue(samsungReport.contains("Samsung One UI tip"));
    }

    @Test
    public void shizukuShellServerRejectsBadAuthTokenOverLoopback() throws Exception {
        ShizukuShellServer server = new ShizukuShellServer();
        int port = server.start();
        try {
            assertTrue(port > 0);
            assertTrue(server.isRunning());
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(5_000);
                s.getOutputStream().write("AUTH totally-wrong-token\n".getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
                BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String line = br.readLine();
                assertNotNull(line);
                assertTrue(line.startsWith("ERR"));
            }
        } finally {
            server.stop();
            assertFalse(server.isRunning());
        }
    }
}
