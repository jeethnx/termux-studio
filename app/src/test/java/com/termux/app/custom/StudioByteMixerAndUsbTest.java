package com.termux.app.custom;

import android.hardware.usb.UsbConstants;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class StudioByteMixerAndUsbTest {

    @Test
    public void lilacLavenderAndTurtleShellThemePalettesResolveCleanly() {
        assertEquals("Lilac Lavender", StudioThemeEngine.getPaletteDisplayName("lavender"));
        assertEquals("Lilac Lavender", StudioThemeEngine.getPaletteDisplayName("lilac_lavender"));
        assertEquals("Turtle Shell", StudioThemeEngine.getPaletteDisplayName("teal"));
        assertEquals(StudioThemeEngine.PALETTE_LAVENDER, StudioThemeEngine.getPaletteById("lavender").name);
        assertEquals(StudioThemeEngine.PALETTE_LAVENDER, StudioThemeEngine.getPaletteById("lilac_lavender").name);
    }

    @Test
    public void byteMixerDetectsAllMediaArchivesDatabasesAndCodeExtensions() {
        // Audio magic headers
        byte[] mp3Id3 = new byte[]{'I', 'D', '3', 0x04, 0x00, 0x00, 0x00, 0x00};
        byte[] wav = "RIFF\u0010\u0000\u0000\u0000WAVEfmt ".getBytes(StandardCharsets.ISO_8859_1);
        byte[] ogg = "OggS\u0000\u0002\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1);
        byte[] flac = "fLaC\u0000\u0000\u0000\"".getBytes(StandardCharsets.ISO_8859_1);
        assertEquals(StudioCodePreviewDialog.CodeType.MP3,
            StudioCodePreviewEngine.detectBinaryMagic(mp3Id3, 0, mp3Id3.length));
        assertEquals(StudioCodePreviewDialog.CodeType.WAV,
            StudioCodePreviewEngine.detectBinaryMagic(wav, 0, wav.length));
        assertEquals(StudioCodePreviewDialog.CodeType.OGG,
            StudioCodePreviewEngine.detectBinaryMagic(ogg, 0, ogg.length));
        assertEquals(StudioCodePreviewDialog.CodeType.FLAC,
            StudioCodePreviewEngine.detectBinaryMagic(flac, 0, flac.length));

        // Video & Image magic headers
        byte[] mp4 = new byte[]{0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        byte[] heic = new byte[]{0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c'};
        byte[] mkv = new byte[]{0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 0x01, 0x02, 0x03, 0x04};
        byte[] ico = new byte[]{0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x20, 0x20};
        assertEquals(StudioCodePreviewDialog.CodeType.MP4,
            StudioCodePreviewEngine.detectBinaryMagic(mp4, 0, mp4.length));
        assertEquals(StudioCodePreviewDialog.CodeType.HEIF,
            StudioCodePreviewEngine.detectBinaryMagic(heic, 0, heic.length));
        assertEquals(StudioCodePreviewDialog.CodeType.MKV,
            StudioCodePreviewEngine.detectBinaryMagic(mkv, 0, mkv.length));
        assertEquals(StudioCodePreviewDialog.CodeType.ICO,
            StudioCodePreviewEngine.detectBinaryMagic(ico, 0, ico.length));

        // SQLite & Archive magic headers
        byte[] sqlite = "SQLite format 3\0\u0010\u0000".getBytes(StandardCharsets.ISO_8859_1);
        byte[] zip = new byte[]{'P', 'K', 0x03, 0x04, 0x14, 0x00, 0x00, 0x00};
        byte[] gzip = new byte[]{0x1F, (byte) 0x8B, 0x08, 0x00, 0x00, 0x00};
        assertEquals(StudioCodePreviewDialog.CodeType.SQLITE,
            StudioCodePreviewEngine.detectBinaryMagic(sqlite, 0, sqlite.length));
        assertEquals(StudioCodePreviewDialog.CodeType.ARCHIVE,
            StudioCodePreviewEngine.detectBinaryMagic(zip, 0, zip.length));
        assertEquals(StudioCodePreviewDialog.CodeType.ARCHIVE,
            StudioCodePreviewEngine.detectBinaryMagic(gzip, 0, gzip.length));

        // Extensions across code, data, media & archives
        assertEquals(StudioCodePreviewDialog.CodeType.JAVASCRIPT, StudioCodePreviewEngine.detectByExtension("App.jsx"));
        assertEquals(StudioCodePreviewDialog.CodeType.CSS, StudioCodePreviewEngine.detectByExtension("styles.css"));
        assertEquals(StudioCodePreviewDialog.CodeType.CSV, StudioCodePreviewEngine.detectByExtension("metrics.csv"));
        assertEquals(StudioCodePreviewDialog.CodeType.PYTHON, StudioCodePreviewEngine.detectByExtension("main.py"));
        assertEquals(StudioCodePreviewDialog.CodeType.SQLITE, StudioCodePreviewEngine.detectByExtension("vault.sqlite3"));
        assertEquals(StudioCodePreviewDialog.CodeType.ARCHIVE, StudioCodePreviewEngine.detectByExtension("bundle.tar.gz"));
        assertEquals(StudioCodePreviewDialog.CodeType.MP3, StudioCodePreviewEngine.detectByExtension("track.mp3"));
        assertEquals(StudioCodePreviewDialog.CodeType.WEBM, StudioCodePreviewEngine.detectByExtension("clip.webm"));

        // CLI tool invocations themselves must not double-trigger output interception
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("bytemixer demo.html"));
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("usb-bridge status"));
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("adb-bridge devices"));
        assertFalse(StudioCodePreviewEngine.isDisallowedCommand("play song.mp3"));
    }

    @Test
    public void byteMixerCanvasCsvMarkdownAndJsSandboxHtmlBuildersRenderCleanly() {
        String canvasHtml = StudioCodePreviewDialog.buildAssembledHtml(
            StudioCodePreviewDialog.CodeType.CANVAS, "", 0xFFD4A5FF);
        assertTrue(canvasHtml.contains("<canvas id='stage'"));
        assertTrue(canvasHtml.contains("#D4A5FF"));

        String csvHtml = StudioCodePreviewDialog.buildAssembledHtml(
            StudioCodePreviewDialog.CodeType.CSV, "month,revenue\nJan,120\nFeb,240", 0xFF7CC8FF);
        assertTrue(csvHtml.contains("month"));
        assertTrue(csvHtml.contains("revenue"));
        assertTrue(csvHtml.contains("<canvas id='ch'"));

        String mdHtml = StudioCodePreviewDialog.buildAssembledHtml(
            StudioCodePreviewDialog.CodeType.MARKDOWN,
            "# Title\n- [x] Done\n- [ ] Todo\n\n| A | B |\n|---|---|\n| 1 | 2 |", 0xFF7CC8FF);
        assertTrue(mdHtml.contains("<h1>Title</h1>"));
        assertTrue(mdHtml.contains("<li>☑ Done</li>"));
        assertTrue(mdHtml.contains("<li>☐ Todo</li>"));
        assertTrue(mdHtml.contains("<table>"));

        String jsHtml = StudioCodePreviewDialog.buildAssembledHtml(
            StudioCodePreviewDialog.CodeType.JAVASCRIPT,
            "root.innerHTML = '<button>Click</button>';", 0xFFD4A5FF);
        assertTrue(jsHtml.contains("id='root'"));
        assertTrue(jsHtml.contains("id='canvas'"));
    }

    @Test
    public void usbOtgBridgeDecodesVendorsClassesCdcCodingAndHexPayloads() {
        assertEquals("FTDI", StudioUsbOtgBridge.lookupUsbVendorName(0x0403));
        assertEquals("Silicon Labs (CP210x)", StudioUsbOtgBridge.lookupUsbVendorName(0x10C4));
        assertEquals("QinHeng (CH340/CH341)", StudioUsbOtgBridge.lookupUsbVendorName(0x1A86));
        assertEquals("Google", StudioUsbOtgBridge.lookupUsbVendorName(0x18D1));
        assertEquals("Espressif (ESP32)", StudioUsbOtgBridge.lookupUsbVendorName(0x303A));

        assertEquals("FTDI", StudioUsbOtgBridge.detectSerialDriverProfile(0x0403, 0x6001, null));
        assertEquals("CP210X", StudioUsbOtgBridge.detectSerialDriverProfile(0x10C4, 0xEA60, null));
        assertEquals("CH340", StudioUsbOtgBridge.detectSerialDriverProfile(0x1A86, 0x7523, null));
        assertEquals("CDC_ACM", StudioUsbOtgBridge.detectSerialDriverProfile(0x2341, 0x0043, null));
        assertEquals("GENERIC_BULK", StudioUsbOtgBridge.detectSerialDriverProfile(0x9999, 0x0001, null));

        // 115200 = 0x0001C200 -> little-endian: 00 C2 01 00, stopBits=0, parity=0, dataBits=8
        byte[] cdc = StudioUsbOtgBridge.buildCdcLineCoding(115200, 0, 0, 8);
        assertArrayEquals(new byte[]{0x00, (byte) 0xC2, 0x01, 0x00, 0x00, 0x00, 0x08}, cdc);

        assertEquals(0x81, StudioUsbOtgBridge.parseIntFlex("0x81", 0));
        assertEquals(115200, StudioUsbOtgBridge.parseIntFlex("115200", 9600));
        assertEquals(9600, StudioUsbOtgBridge.parseIntFlex("invalid", 9600));

        byte[] parsed = StudioUsbOtgBridge.parseHexBytes("DE AD BE EF");
        assertArrayEquals(new byte[]{(byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF}, parsed);

        String dump = StudioUsbOtgBridge.formatHexDump("HELLO USB".getBytes(StandardCharsets.US_ASCII));
        assertNotNull(dump);
        assertTrue(dump.contains("HELLO USB"));
        assertEquals("Bulk", StudioUsbOtgBridge.decodeEndpointType(UsbConstants.USB_ENDPOINT_XFER_BULK));
    }
}
