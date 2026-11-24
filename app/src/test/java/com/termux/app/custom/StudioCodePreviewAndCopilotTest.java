package com.termux.app.custom;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class StudioCodePreviewAndCopilotTest {

    @Test
    public void detectsStreamingHtmlSvgXmlImmediately() {
        assertEquals(StudioCodePreviewDialog.CodeType.HTML,
            StudioCodePreviewEngine.detectStreamingStart("<!DOCTYPE html><html><body><h1>Hi</h1></body></html>"));
        assertEquals(StudioCodePreviewDialog.CodeType.HTML,
            StudioCodePreviewEngine.detectStreamingStart("\n  <html lang=\"en\"><head>"));
        assertEquals(StudioCodePreviewDialog.CodeType.SVG,
            StudioCodePreviewEngine.detectStreamingStart("<svg viewBox=\"0 0 100 100\"><circle cx=\"50\" cy=\"50\" r=\"40\"/></svg>"));
        assertEquals(StudioCodePreviewDialog.CodeType.XML,
            StudioCodePreviewEngine.detectStreamingStart("<?xml version=\"1.0\"?><manifest><app/></manifest>"));
        assertNull(StudioCodePreviewEngine.detectStreamingStart("total 24\ndrwxr-xr-x 2 u0_a1 u0_a1 4096 file.txt"));
    }

    @Test
    public void detectsBinaryMediaAndPdfMagicHeaders() {
        byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00};
        byte[] ptyPng = new byte[]{0x0D, 0x0A, (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0D, 0x0A, 0x1A, 0x0D, 0x0A};
        byte[] jpg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00};
        byte[] gif = "GIF89a\0\0".getBytes(StandardCharsets.US_ASCII);
        byte[] pdf = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
        byte[] webp = "RIFF1234WEBP".getBytes(StandardCharsets.US_ASCII);
        byte[] text = "hello world".getBytes(StandardCharsets.US_ASCII);

        assertEquals(StudioCodePreviewDialog.CodeType.PNG, StudioCodePreviewEngine.detectBinaryMagic(png, 0, png.length));
        assertEquals(StudioCodePreviewDialog.CodeType.PNG, StudioCodePreviewEngine.detectBinaryMagic(ptyPng, 0, ptyPng.length));
        assertEquals(StudioCodePreviewDialog.CodeType.JPEG, StudioCodePreviewEngine.detectBinaryMagic(jpg, 0, jpg.length));
        assertEquals(StudioCodePreviewDialog.CodeType.GIF, StudioCodePreviewEngine.detectBinaryMagic(gif, 0, gif.length));
        assertEquals(StudioCodePreviewDialog.CodeType.PDF, StudioCodePreviewEngine.detectBinaryMagic(pdf, 0, pdf.length));
        assertEquals(StudioCodePreviewDialog.CodeType.WEBP, StudioCodePreviewEngine.detectBinaryMagic(webp, 0, webp.length));
        assertNull(StudioCodePreviewEngine.detectBinaryMagic(text, 0, text.length));

        assertEquals(StudioCodePreviewDialog.CodeType.PDF, StudioCodePreviewEngine.detectByExtension("report.pdf"));
        assertEquals(StudioCodePreviewDialog.CodeType.GIF, StudioCodePreviewEngine.detectByExtension("anim.GIF"));
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("ls -la photo.png"));
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("rm photo.png"));
        assertFalse(StudioCodePreviewEngine.isDisallowedCommand("cat photo.png"));
        assertFalse(StudioCodePreviewEngine.isDisallowedCommand("open report.pdf"));
    }

    @Test
    public void detectsCompleteMarkdownAndRejectsPlainText() {
        String md = "# Termux Studio\n\n## Features\n- Native Render Engine\n- AI Copilot\n```bash\necho hi\n```";
        assertEquals(StudioCodePreviewDialog.CodeType.MARKDOWN,
            StudioCodePreviewEngine.detectCompleteDocument(md));
        assertNull(StudioCodePreviewEngine.detectCompleteDocument("hello world from terminal"));
    }

    @Test
    public void extractsCleanHtmlDocument() {
        String raw = "noise\n<!DOCTYPE html><html><body>OK</body></html>\ntrailing";
        assertEquals("<!DOCTYPE html><html><body>OK</body></html>",
            StudioCodePreviewEngine.extractCleanDocument(StudioCodePreviewDialog.CodeType.HTML, raw));
    }

    @Test
    public void guardsAgainstShellErrorsAndPipedCommands() throws Exception {
        byte[] bashErr = "bash: bat: command not found\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] catErr = "cat: missing.png: No such file or directory\r\n".getBytes(StandardCharsets.UTF_8);
        byte[] pngBytes = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00};
        byte[] asciiText = "Hello plain ASCII text!\n".getBytes(StandardCharsets.UTF_8);

        assertTrue(StudioCodePreviewEngine.looksLikeShellErrorOutput(bashErr, 0, bashErr.length));
        assertTrue(StudioCodePreviewEngine.looksLikeShellErrorOutput(catErr, 0, catErr.length));
        assertFalse(StudioCodePreviewEngine.looksLikeShellErrorOutput(pngBytes, 0, pngBytes.length));

        assertTrue(StudioCodePreviewEngine.looksLikeBinaryStream(pngBytes, 0, pngBytes.length));
        assertFalse(StudioCodePreviewEngine.looksLikeBinaryStream(bashErr, 0, bashErr.length));
        assertFalse(StudioCodePreviewEngine.looksLikeBinaryStream(asciiText, 0, asciiText.length));

        java.io.File tmpDir = java.nio.file.Files.createTempDirectory("render_test").toFile();
        java.io.File sample = new java.io.File(tmpDir, "demo.png");
        java.nio.file.Files.write(sample.toPath(), pngBytes);
        try {
            assertEquals(sample, StudioCodePreviewEngine.resolveOpenedLocalFile("cat demo.png", tmpDir.getAbsolutePath()));
            assertEquals(sample, StudioCodePreviewEngine.resolveOpenedLocalFile("command cat demo.png", tmpDir.getAbsolutePath()));
            assertNull(StudioCodePreviewEngine.resolveOpenedLocalFile("cat demo.png | wc -c", tmpDir.getAbsolutePath()));
            assertNull(StudioCodePreviewEngine.resolveOpenedLocalFile("cat demo.png > copy.png", tmpDir.getAbsolutePath()));
        } finally {
            java.nio.file.Files.deleteIfExists(sample.toPath());
            java.nio.file.Files.deleteIfExists(tmpDir.toPath());
        }
    }

    @Test
    public void copilotGhostTextRespectsInstalledCommandsAndPackages() {
        // Environment where python3, cat, pkg are installed, but git is NOT installed!
        Set<String> installed = new HashSet<>(Arrays.asList("ls", "cat", "pkg", "python3", "curl"));
        StudioSystemInventory.Snapshot snap = StudioSystemInventory.createTestSnapshot(
            "native", installed, new HashSet<>(Arrays.asList("python", "curl")));

        // 1. Typing "git status" when git is NOT installed suggests installing git via pkg!
        StudioAiCopilotEngine.Suggestion missingPkg = StudioAiCopilotEngine.computeLiveSuggestion(
            "git status", snap, Collections.emptyList(), Collections.emptyMap(), Collections.emptyList());
        assertNotNull(missingPkg);
        assertEquals("pkg install -y git", missingPkg.command);
        assertNotNull(missingPkg.ghostDisplay);
        assertTrue(missingPkg.ghostDisplay.contains("pkg install -y git"));

        // 2. Prefix completion on installed binary ("pyt" -> ghost "hon3")
        StudioAiCopilotEngine.Suggestion binGhost = StudioAiCopilotEngine.computeLiveSuggestion(
            "pyt", snap, Collections.emptyList(), Collections.emptyMap(), Collections.emptyList());
        assertNotNull(binGhost);
        assertEquals("python3", binGhost.command);
        assertEquals("hon3", binGhost.ghostDisplay);
        assertFalse(binGhost.replacesInput);

        // 3. Typo correction against installed binaries ("pyhton3" -> "python3")
        StudioAiCopilotEngine.Suggestion typoGhost = StudioAiCopilotEngine.computeLiveSuggestion(
            "pyhton3", snap, Collections.emptyList(), Collections.emptyMap(), Collections.emptyList());
        assertNotNull(typoGhost);
        assertEquals("python3", typoGhost.command);
        assertTrue(typoGhost.replacesInput);
        assertTrue(typoGhost.isAutocorrect);

        // 4. Current-directory file completion ("cat de" -> ghost "mo.html")
        StudioAiCopilotEngine.Suggestion fileGhost = StudioAiCopilotEngine.computeLiveSuggestion(
            "cat de", snap, Arrays.asList("README.md", "demo.html", "models/"), Collections.emptyMap(), Collections.emptyList());
        assertNotNull(fileGhost);
        assertEquals("mo.html", fileGhost.ghostDisplay);
        assertEquals("cat demo.html", fileGhost.command);
        assertFalse(fileGhost.replacesInput);
    }

    @Test
    public void copilotPredictsTyposAndLearnedCommands() {
        Map<String, Integer> freq = new HashMap<>();
        freq.put("git log --oneline -n 10", 5);
        freq.put("python3 server.py", 3);

        StudioAiCopilotEngine.Suggestion typo = StudioAiCopilotEngine.computeLiveSuggestion(
            "gt status", freq, Collections.emptyList());
        assertNotNull(typo);
        assertEquals("git status", typo.command);

        StudioAiCopilotEngine.Suggestion subTypo = StudioAiCopilotEngine.computeLiveSuggestion(
            "git stauts", freq, Collections.emptyList());
        assertNotNull(subTypo);
        assertEquals("git status", subTypo.command);

        StudioAiCopilotEngine.Suggestion learned = StudioAiCopilotEngine.computeLiveSuggestion(
            "pyth", freq, Arrays.asList("python3 server.py"));
        assertNotNull(learned);
        assertEquals("python3 server.py", learned.command);
        assertEquals("on3 server.py", learned.ghostDisplay);
    }

    @Test
    public void copilotBuildsErrorFixesAndSanitizesSudoOnTermux() {
        StudioSystemInventory.Snapshot termuxSnap = StudioSystemInventory.createTestSnapshot(
            "native", new HashSet<>(Arrays.asList("pkg", "pip", "python3", "chmod")), Collections.emptySet());

        StudioAiCopilotEngine.Suggestion pyFix = StudioAiCopilotEngine.buildHeuristicErrorFix(
            "python3 app.py", 1, "Traceback...\nModuleNotFoundError: No module named 'flask'", termuxSnap);
        assertNotNull(pyFix);
        assertEquals("pip install flask", pyFix.command);

        StudioAiCopilotEngine.Suggestion permFix = StudioAiCopilotEngine.buildHeuristicErrorFix(
            "./deploy.sh", 126, "bash: ./deploy.sh: Permission denied", termuxSnap);
        assertNotNull(permFix);
        assertNotNull(permFix.command);
        assertTrue(permFix.command.contains("chmod +x ./deploy.sh"));

        // Sanitizer strips hallucinated `sudo ` on native Termux!
        StudioAiCopilotEngine.Suggestion parsed = StudioAiCopilotEngine.parseCopilotReply(
            "⚠ AI Fix", "TIP: Install curl before downloading\nCMD: `sudo pkg install -y curl`", termuxSnap);
        assertNotNull(parsed);
        assertEquals("Install curl before downloading", parsed.summary);
        assertEquals("pkg install -y curl", parsed.command);
    }
}
