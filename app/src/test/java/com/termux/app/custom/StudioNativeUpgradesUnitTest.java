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
    public void aiHealthMonitorClampsIntervalsScoresAndDetectsRequests() {
        assertEquals(1, StudioAiHealthMonitor.clampIntervalHours(0));
        assertEquals(1, StudioAiHealthMonitor.clampIntervalHours(-5));
        assertEquals(4, StudioAiHealthMonitor.clampIntervalHours(4));
        assertEquals(24, StudioAiHealthMonitor.clampIntervalHours(99));

        assertEquals(100, StudioAiHealthMonitor.computeHealthScore(10, 0, 0, 0));
        assertEquals(99, StudioAiHealthMonitor.computeHealthScore(8, 2, 0, 0));
        assertTrue(StudioAiHealthMonitor.computeHealthScore(7, 0, 2, 1) < 90);
        assertEquals(0, StudioAiHealthMonitor.computeHealthScore(0, 0, 0, 5));

        assertTrue(StudioAiHealthMonitor.isHealthReportRequest("/health"));
        assertTrue(StudioAiHealthMonitor.isHealthReportRequest("Give me an app health report"));
        assertTrue(StudioAiHealthMonitor.isHealthReportRequest("Can you check all modules and give a status report?"));
        assertFalse(StudioAiHealthMonitor.isHealthReportRequest("how do I grep recursively in linux?"));

        StudioAiHealthMonitor.AuditReport sample = new StudioAiHealthMonitor.AuditReport(
            1700000000000L, 96, 8, 1, 1, 0,
            "Google Pixel 9 Pro (Android 16 / API 36)",
            "Local llama.cpp (Qwen2.5-Coder)", true,
            Arrays.asList(
                new StudioAiHealthMonitor.ModuleCheck("Native Loopback Bridges", StudioAiHealthMonitor.Status.FIXED,
                    "All 4 bridges recovered", "Restarted 1 stopped bridge"),
                new StudioAiHealthMonitor.ModuleCheck("AI Suite & Loaded Model", StudioAiHealthMonitor.Status.OK,
                    "Local llama.cpp ready", null)
            ),
            Collections.singletonList("Restarted 1 stopped bridge")
        );
        String structured = sample.toStructuredReportText();
        assertTrue(structured.contains("Overall Score: 96%"));
        assertTrue(structured.contains("[FIXED] Native Loopback Bridges"));
        assertTrue(structured.contains("Auto-Fixes Applied (1):"));
        assertTrue(sample.toCompactSummaryLine().contains("Health 96%"));
    }

    @Test
    public void aiAppOptimizerTunesHardwareTriagesErrorsAndFormatsTitles() {
        // Hardware auto-tuner (big.LITTLE thermal-safe thread & RAM context sizing)
        assertEquals(4, StudioAiAppOptimizer.computeRecommendedLlamaThreads(8));
        assertEquals(2, StudioAiAppOptimizer.computeRecommendedLlamaThreads(4));
        assertEquals(6, StudioAiAppOptimizer.computeRecommendedLlamaThreads(16));

        assertEquals(2048, StudioAiAppOptimizer.computeRecommendedLlamaContext(6L * 1024L * 1024L * 1024L));
        assertEquals(4096, StudioAiAppOptimizer.computeRecommendedLlamaContext(8L * 1024L * 1024L * 1024L));
        assertEquals(8192, StudioAiAppOptimizer.computeRecommendedLlamaContext(16L * 1024L * 1024L * 1024L));

        // Deterministic error triage
        StudioAiAppOptimizer.ErrorDiagnosis dpkgDiag =
            StudioAiAppOptimizer.triageErrorLocally("apt", "E: Could not get lock /var/lib/dpkg/lock-frontend");
        assertNotNull(dpkgDiag.suggestedCommand);
        assertTrue(dpkgDiag.suggestedCommand.contains("dpkg --configure -a"));

        StudioAiAppOptimizer.ErrorDiagnosis phantomDiag =
            StudioAiAppOptimizer.triageErrorLocally("session", "bash crashed (signal 9, exit 137)");
        assertTrue(phantomDiag.explanation.contains("Phantom Process Killer"));

        StudioAiAppOptimizer.ErrorDiagnosis cmdDiag =
            StudioAiAppOptimizer.triageErrorLocally("bash", "bash: jq: command not found");
        assertEquals("pkg search jq", cmdDiag.suggestedCommand);

        // Smart session titles
        assertEquals("python3 · server.py", StudioAiAppOptimizer.deriveSmartSessionTitle("python3 -u /tmp/server.py --port 8080", "/tmp"));
        assertEquals("termux-app", StudioAiAppOptimizer.deriveSmartSessionTitle("bash", "/data/data/com.termux/files/home/projects/termux-app"));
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

    @Test
    public void quickCommandsCatalogIsCompleteFilteredAndExcludesRemovedTools() {
        java.util.List<StudioQuickCommandsDialog.CommandItem> all = StudioQuickCommandsDialog.getCatalog();
        assertTrue(all.size() >= 20);
        boolean foundRish = false;
        boolean foundPlaceholder = false;
        for (StudioQuickCommandsDialog.CommandItem item : all) {
            assertFalse("Removed watchdog CLI must not appear in Quick Commands",
                item.command.contains("studio-doctor"));
            if ("rish".equals(item.command)) foundRish = true;
            if (item.hasPlaceholder) foundPlaceholder = true;
        }
        assertTrue(foundRish);
        assertTrue(foundPlaceholder);

        java.util.List<StudioQuickCommandsDialog.CommandItem> rishMatches = StudioQuickCommandsDialog.filterCatalog("RISH");
        assertFalse(rishMatches.isEmpty());
        assertEquals(all.size(), StudioQuickCommandsDialog.filterCatalog("   ").size());
        assertTrue(StudioQuickCommandsDialog.filterCatalog("zzznonexistentcommand999").isEmpty());
    }

    @Test
    public void fontSizeConversionClampsAndRoundTripsAcrossDensities() {
        float density = 3.0f;
        int minPx = 12;
        int maxPx = 256;
        int defaultPx = StudioPrefsManager.fontPtToPx(StudioPrefsManager.TERMINAL_FONT_DEFAULT_PT, density, minPx, maxPx);
        assertEquals(36, defaultPx);
        assertEquals(12, StudioPrefsManager.fontPxToPt(defaultPx, density));

        // Clamping extremes
        assertEquals(18, StudioPrefsManager.fontPtToPx(1, density, minPx, maxPx));
        assertEquals(StudioPrefsManager.TERMINAL_FONT_MIN_PT, StudioPrefsManager.fontPxToPt(4, density));
        assertEquals(StudioPrefsManager.TERMINAL_FONT_MAX_PT, StudioPrefsManager.fontPxToPt(256, density));
    }

    @Test
    public void foldableSupportAdaptsForPixelProFoldUnfoldedAndCoverDisplays() {
        android.content.res.Configuration cover = new android.content.res.Configuration();
        cover.screenWidthDp = 412;
        assertFalse(StudioFoldableSupport.isExpandedDisplay(cover));
        assertEquals(-1, StudioFoldableSupport.computeDialogMaxWidthPx(1080, 412, 2.625f));
        assertEquals(Math.round(280f * 2.625f), StudioFoldableSupport.computeDrawerWidthPx(412, 2.625f));
        assertEquals(Math.round(18f * 2.625f), StudioFoldableSupport.computeHudHorizontalPaddingPx(412, 2.625f));

        android.content.res.Configuration unfolded = new android.content.res.Configuration();
        unfolded.screenWidthDp = 790;
        assertTrue(StudioFoldableSupport.isExpandedDisplay(unfolded));
        int dialogMaxW = StudioFoldableSupport.computeDialogMaxWidthPx(2076, 790, 2.625f);
        assertTrue(dialogMaxW > 0 && dialogMaxW < 2076);
        assertEquals(Math.round(320f * 2.625f), StudioFoldableSupport.computeDrawerWidthPx(790, 2.625f));
        assertEquals(Math.round(24f * 2.625f), StudioFoldableSupport.computeHudHorizontalPaddingPx(790, 2.625f));

        int unfoldedSidebar = StudioFoldableSupport.computeSidebarTargetWidthPx(2076, 2.625f, true);
        int coverSidebar = StudioFoldableSupport.computeSidebarTargetWidthPx(1080, 2.625f, false);
        assertTrue(unfoldedSidebar > coverSidebar);
        assertTrue(unfoldedSidebar < 2076 / 2);
    }

    @Test
    public void llamaBackendStripsReasoningTagsAndExtractsShellCommandsSafely() {
        String reply = "<think>User needs to update packages.\nLet's check.</think>\n"
            + "```json\n{\"status\":\"stale\"}\n```\n"
            + "Run this command:\n```sh\n$ pkg update -y\n# apply\npkg upgrade -y\n```";
        assertFalse(StudioLlamaBackend.stripReasoningTags(reply).contains("<think>"));
        assertEquals("pkg update -y && pkg upgrade -y",
            StudioLlamaBackend.extractFirstShellCommand(reply));

        String friendly429 = StudioLlamaBackend.extractFriendlyApiError(
            429, "{\"error\":{\"message\":\"Rate limit exceeded for model\"}}");
        assertTrue(friendly429.contains("Rate limit"));
        assertTrue(friendly429.contains("Rate limit exceeded for model"));
    }

    @Test
    public void optimizerBlocksDangerousCommandsAndRedactsSecretsForAi() {
        assertFalse(StudioAiAppOptimizer.isCommandSafeForOneTap("rm -rf /"));
        assertFalse(StudioAiAppOptimizer.isCommandSafeForOneTap("rm -rf ~"));
        assertFalse(StudioAiAppOptimizer.isCommandSafeForOneTap("dd if=/dev/zero of=/dev/sda"));
        assertFalse(StudioAiAppOptimizer.isCommandSafeForOneTap(":(){ :|:& };:"));
        assertTrue(StudioAiAppOptimizer.isCommandSafeForOneTap("pkg update && pkg upgrade -y"));
        assertTrue(StudioAiAppOptimizer.isCommandSafeForOneTap("chmod +x ./build.sh"));

        String raw = "curl -H 'Authorization: Bearer sk-proj-AbCdEfGhIjKlMnOpQrSt1234' "
            + "https://api.example.com?api_key=supersecret999&password=MyPassword123";
        String redacted = StudioAiAppOptimizer.redactSecretsForAi(raw);
        assertFalse(redacted.contains("sk-proj-AbCdEfGhIjKlMnOpQrSt1234"));
        assertFalse(redacted.contains("supersecret999"));
        assertFalse(redacted.contains("MyPassword123"));
        assertTrue(redacted.contains("[REDACTED"));
    }

    @Test
    public void optimizerLocalTriageCoversExpandedDailyUsageErrors() {
        StudioAiAppOptimizer.ErrorDiagnosis ssl = StudioAiAppOptimizer.triageErrorLocally(
            "curl", "SSL certificate problem: unable to get local issuer certificate");
        assertEquals("pkg install -y ca-certificates", ssl.suggestedCommand);

        StudioAiAppOptimizer.ErrorDiagnosis py = StudioAiAppOptimizer.triageErrorLocally(
            "python3", "ModuleNotFoundError: No module named 'requests'");
        assertEquals("pip install requests", py.suggestedCommand);

        StudioAiAppOptimizer.ErrorDiagnosis port = StudioAiAppOptimizer.triageErrorLocally(
            "node", "Error: listen EADDRINUSE: address already in use :::8080");
        assertEquals("ss -tulpn", port.suggestedCommand);

        StudioAiAppOptimizer.ErrorDiagnosis perm = StudioAiAppOptimizer.triageErrorLocally(
            "bash", "./deploy.sh: Permission denied");
        assertEquals("chmod +x ./deploy.sh", perm.suggestedCommand);
    }

    @Test
    public void commandAutoCorrectScriptHasZeroForkInjectionAndDestructiveGuard() {
        String script = StudioCommandAutoCorrect.buildAutoCorrectShellScript();
        assertFalse("Should not invoke awk system() subshells", script.contains("system("));
        assertTrue(script.contains("_studio_is_destructive_cmd"));
        assertTrue(script.contains("not auto-executed for safety"));
        assertTrue(script.contains("git config --get \"alias.$1\""));
        assertTrue(script.contains("apt() {"));
    }

    @Test
    public void copilotReplyParserStripsThinkBlocksAndRejectsDestructiveCmds() {
        String thinkingReply = "<think>checking error</think>\nTIP: Install missing requests package\nCMD: pip install requests";
        StudioAiCopilotEngine.Suggestion ok = StudioAiCopilotEngine.parseCopilotReply("⚠ AI Fix", thinkingReply, null);
        assertNotNull(ok);
        assertEquals("Install missing requests package", ok.summary);
        assertEquals("pip install requests", ok.command);

        String dangerReply = "TIP: Clear everything\nCMD: rm -rf /";
        StudioAiCopilotEngine.Suggestion blocked = StudioAiCopilotEngine.parseCopilotReply("⚠ AI Fix", dangerReply, null);
        assertNotNull(blocked);
        assertNull(blocked.command);
    }
}
