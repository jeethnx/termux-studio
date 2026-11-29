package com.termux.app.custom;

import android.hardware.usb.UsbConstants;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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

        // Extensions across code, data, media & archives + in-memory payload classifier
        assertEquals(StudioCodePreviewDialog.CodeType.JAVASCRIPT, StudioCodePreviewEngine.detectByExtension("App.jsx"));
        assertEquals(StudioCodePreviewDialog.CodeType.CSS, StudioCodePreviewEngine.detectByExtension("styles.css"));
        assertEquals(StudioCodePreviewDialog.CodeType.CSV, StudioCodePreviewEngine.detectByExtension("metrics.csv"));
        assertEquals(StudioCodePreviewDialog.CodeType.PYTHON, StudioCodePreviewEngine.detectByExtension("main.py"));
        assertEquals(StudioCodePreviewDialog.CodeType.SQLITE, StudioCodePreviewEngine.detectByExtension("vault.sqlite3"));
        assertEquals(StudioCodePreviewDialog.CodeType.ARCHIVE, StudioCodePreviewEngine.detectByExtension("bundle.tar.gz"));
        assertEquals(StudioCodePreviewDialog.CodeType.MP3, StudioCodePreviewEngine.detectByExtension("track.mp3"));
        assertEquals(StudioCodePreviewDialog.CodeType.WEBM, StudioCodePreviewEngine.detectByExtension("clip.webm"));
        assertEquals(StudioCodePreviewDialog.CodeType.JSON,
            StudioCodePreviewEngine.classifyPayload("config.json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8)));

        // CLI tool invocations themselves must not double-trigger output interception
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("bytemixer demo.html"));
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("usb-bridge status"));
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("adb-bridge devices"));
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("nfc-bridge status"));
        assertTrue(StudioCodePreviewEngine.isDisallowedCommand("hw-bridge sensors"));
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

    @Test
    public void adaptiveUsbConnectionRoleAndNativeAdbWireProtocolWorkCleanly() {
        assertEquals(StudioUsbOtgBridge.ConnectionRole.HOSTING_OTG_ADB,
            StudioUsbOtgBridge.classifyConnectionRole(1, true, 0, false, false, "[host] device"));
        assertEquals(StudioUsbOtgBridge.ConnectionRole.HOSTING_OTG_PERIPHERAL,
            StudioUsbOtgBridge.classifyConnectionRole(2, false, 0, false, false, "[host] device"));
        assertEquals(StudioUsbOtgBridge.ConnectionRole.ACCESSORY_MODE,
            StudioUsbOtgBridge.classifyConnectionRole(0, false, 1, true, true, "host [device]"));
        assertEquals(StudioUsbOtgBridge.ConnectionRole.CONNECTED_TO_HOST_MACHINE,
            StudioUsbOtgBridge.classifyConnectionRole(0, false, 0, true, true, "host [device]"));
        assertEquals(StudioUsbOtgBridge.ConnectionRole.IDLE_STANDALONE,
            StudioUsbOtgBridge.classifyConnectionRole(0, false, 0, false, false, "none"));

        byte[] cnxn = StudioUsbOtgBridge.buildAdbCnxnPacket("host::features=shell_v2,cmd\0");
        assertTrue(cnxn.length > 24);
        ByteBuffer hdr = ByteBuffer.wrap(cnxn, 0, 24).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0x4E584E43, hdr.getInt(0)); // "CNXN"
        assertEquals(0x01000001, hdr.getInt(4)); // A_VERSION (skip-checksum modern ADB)
        assertEquals(~0x4E584E43, hdr.getInt(20)); // magic = ~cmd

        byte[] payload = new byte[cnxn.length - 24];
        System.arraycopy(cnxn, 24, payload, 0, payload.length);
        String summary = StudioUsbOtgBridge.parseAdbPacketSummary(cnxn, payload);
        assertTrue(summary.contains("CNXN"));
        assertTrue(summary.contains("shell_v2"));
    }

    @Test
    public void removableStorageMbrAndFat32BootSectorBuildersProduceValidSignatures() {
        assertEquals("STUDIO-SD", StudioUsbOtgBridge.sanitizeVolumeLabel("studio-sd!"));
        assertEquals("STUDIO_SD", StudioUsbOtgBridge.sanitizeVolumeLabel("studio sd!"));
        assertEquals("STUDIO_USB", StudioUsbOtgBridge.sanitizeVolumeLabel("   "));

        byte[] mbr = StudioUsbOtgBridge.buildMbrSector(2048L, 1_000_000L, (byte) 0x0C);
        assertEquals(512, mbr.length);
        assertEquals((byte) 0x55, mbr[510]);
        assertEquals((byte) 0xAA, mbr[511]);
        assertEquals((byte) 0x0C, mbr[446 + 4]); // FAT32 LBA type

        byte[] vbr = StudioUsbOtgBridge.buildFat32BootSector(
            1_000_000L, 512, 8, 32, 977, 2048L, "STUDIO_SD");
        assertEquals(512, vbr.length);
        assertEquals((byte) 0xEB, vbr[0]);
        assertEquals((byte) 0x55, vbr[510]);
        assertEquals((byte) 0xAA, vbr[511]);
        String fsType = new String(vbr, 82, 8, StandardCharsets.US_ASCII);
        assertEquals("FAT32   ", fsType);
    }

    @Test
    public void nfcHardwareEngineUidNdefAndTaskPayloadsRoundTripCleanly() {
        byte[] uid = new byte[]{0x04, (byte) 0xA1, (byte) 0xB2, 0x7F};
        assertEquals("04:A1:B2:7F", StudioNfcHardwareEngine.formatUidHex(uid));
        assertEquals("04:A1:B2:7F", StudioNfcHardwareEngine.normalizeUidHex("04a1b27f"));
        assertEquals("*", StudioNfcHardwareEngine.normalizeUidHex("*"));

        byte[] wellKnownText = StudioNfcHardwareEngine.buildWellKnownTextPayload("en", "Hello Termux NFC!");
        assertEquals("Hello Termux NFC!", StudioNfcHardwareEngine.decodeWellKnownTextPayload(wellKnownText));

        byte[] wellKnownUri = new byte[]{(byte) 0x04, 'g', 'i', 't', 'h', 'u', 'b', '.', 'c', 'o', 'm'};
        assertEquals("https://github.com", StudioNfcHardwareEngine.decodeWellKnownUriPayload(wellKnownUri));

        String taskJson = StudioNfcHardwareEngine.encodeTaskPayloadJson("Deploy", "echo \"nfc-ok\"");
        assertTrue(taskJson.contains("\"label\":\"Deploy\""));
        assertTrue(taskJson.contains("\"command\":\"echo \\\"nfc-ok\\\"\""));

        StudioNfcHardwareEngine.NfcTaskRule rule =
            new StudioNfcHardwareEngine.NfcTaskRule("04a1b27f", "Backup", "tar -czf ~/b.tgz ~/src", true);
        assertEquals("04:A1:B2:7F", rule.uidHex);
        assertEquals("Backup", rule.label);
        assertEquals("tar -czf ~/b.tgz ~/src", rule.command);
        assertTrue(rule.autoExecute);

        // Wi-Fi WSC TLV builder (WPA2-Personal & Open)
        byte[] wscWpa = StudioNfcHardwareEngine.buildWifiWscPayload("StudioNet", "Secret1234", false);
        assertTrue(wscWpa.length > 20);
        // Credential TLV header = 0x10 0x0E
        assertEquals(0x10, wscWpa[0] & 0xFF);
        assertEquals(0x0E, wscWpa[1] & 0xFF);
        String wscText = new String(wscWpa, StandardCharsets.UTF_8);
        assertTrue(wscText.contains("StudioNet"));
        assertTrue(wscText.contains("Secret1234"));

        byte[] wscOpen = StudioNfcHardwareEngine.buildWifiWscPayload("GuestWiFi", "", true);
        assertTrue(new String(wscOpen, StandardCharsets.UTF_8).contains("GuestWiFi"));

        // vCard 3.0 payload builder
        String vc = StudioNfcHardwareEngine.buildVcardPayload("TJ Studio", "+15551234", "tj@termux.dev");
        assertTrue(vc.contains("BEGIN:VCARD"));
        assertTrue(vc.contains("FN:TJ Studio"));
        assertTrue(vc.contains("TEL:+15551234"));
        assertTrue(vc.contains("EMAIL:tj@termux.dev"));
        assertTrue(vc.contains("END:VCARD"));
    }

    @Test
    public void vaultCryptographicGeneratorsProduceValidHighEntropySecrets() {
        String pwd = NativeSecretSafeStore.generateStrongPassword(24, true);
        assertEquals(24, pwd.length());
        assertTrue(pwd.matches(".*[A-Z].*"));
        assertTrue(pwd.matches(".*[a-z].*"));
        assertTrue(pwd.matches(".*[0-9].*"));

        String pin = NativeSecretSafeStore.generateNumericPin(6);
        assertEquals(6, pin.length());
        assertTrue(pin.matches("[0-9]{6}"));

        String api = NativeSecretSafeStore.generateApiToken("ts_live_", 32);
        assertTrue(api.startsWith("ts_live_"));
        assertEquals("ts_live_".length() + 32, api.length());

        String key256 = NativeSecretSafeStore.generateEncryptionKeyHex(256);
        assertEquals(64, key256.length());
        assertTrue(key256.matches("[0-9A-F]{64}"));
    }

    @Test
    public void perServerSshKeyBindingCanonicalKeysAndVaultRefsValidateCleanly() {
        assertEquals("tj@192.168.1.50:22",
            NativeSecretSafeStore.buildServerConnectionKey("tj", "192.168.1.50", 22));
        assertEquals("tj@prod.example.com:2222",
            NativeSecretSafeStore.buildServerConnectionKey("tj", "PROD.Example.COM", 2222));
        assertEquals("10.0.0.5:22",
            NativeSecretSafeStore.buildServerConnectionKey("", "10.0.0.5", 0));
        assertEquals("root@2001:db8::1:2200",
            NativeSecretSafeStore.buildServerConnectionKey("root", "[2001:db8::1]", 2200));

        assertTrue(NativeSecretSafeStore.isVaultKeyRef("vault:a1b2c3d4-e5f6"));
        assertFalse(NativeSecretSafeStore.isVaultKeyRef("vault:"));
        assertFalse(NativeSecretSafeStore.isVaultKeyRef("~/.ssh/id_ed25519"));
        assertFalse(NativeSecretSafeStore.isVaultKeyRef(null));

        assertTrue(RemoteServerManager.isValidKeyPath("~/.ssh/prod_key"));
        assertFalse(RemoteServerManager.isValidKeyPath("~/.ssh/bad;rm -rf /"));
        assertTrue(RemoteServerManager.isValidKeyPath(""));
        assertEquals("~/.ssh/id_ed25519", RemoteServerManager.normalizeKeyPath("$HOME/.ssh/id_ed25519"));
    }

    @Test
    public void wirelessAdbBeaconMatchingAndMdnsParsersWorkAcrossAndroidOems() {
        // Android 11-17 / Samsung One UI often prepend a leading dot or append .local.
        assertTrue(WirelessAdbEngine.matchesNsdServiceType("._adb-tls-connect._tcp", WirelessAdbEngine.SERVICE_TYPE_CONNECT_BASE));
        assertTrue(WirelessAdbEngine.matchesNsdServiceType("_adb-tls-connect._tcp.", WirelessAdbEngine.SERVICE_TYPE_CONNECT_BASE));
        assertTrue(WirelessAdbEngine.matchesNsdServiceType("_adb-tls-connect._tcp.local.", WirelessAdbEngine.SERVICE_TYPE_CONNECT_BASE));
        assertTrue(WirelessAdbEngine.matchesNsdServiceType("._adb-tls-pairing._tcp", WirelessAdbEngine.SERVICE_TYPE_PAIRING_BASE));
        assertFalse(WirelessAdbEngine.matchesNsdServiceType("._adb-tls-pairing._tcp", WirelessAdbEngine.SERVICE_TYPE_CONNECT_BASE));
        assertFalse(WirelessAdbEngine.matchesNsdServiceType("", WirelessAdbEngine.SERVICE_TYPE_CONNECT_BASE));
        assertFalse(WirelessAdbEngine.matchesNsdServiceType(null, WirelessAdbEngine.SERVICE_TYPE_CONNECT_BASE));

        String mdnsOut = "List of discovered mdns services\n"
            + "adb-OTHER-123\t_adb-tls-connect._tcp\t192.168.1.99:41111\n"
            + "adb-MINE-456\t_adb-tls-connect._tcp\t[fe80::1]:42222\n"
            + "adb-MINE-456\t_adb-tls-connect._tcp\t192.168.1.42:37891\n"
            + "studio-pair\t_adb-tls-pairing._tcp\t192.168.1.42:40123\n";
        java.util.List<WirelessAdbEngine.DiscoveredEndpoint> endpoints =
            WirelessAdbEngine.parseMdnsServicesOutput(mdnsOut, "192.168.1.42");
        // Local device IPv4 endpoints prioritized ahead of other LAN devices; IPv6 skipped
        assertEquals(3, endpoints.size());
        assertEquals("192.168.1.42", endpoints.get(0).host);
        assertEquals(37891, endpoints.get(0).port);
        assertFalse(endpoints.get(0).isPairing);
        assertEquals("192.168.1.42", endpoints.get(1).host);
        assertEquals(40123, endpoints.get(1).port);
        assertTrue(endpoints.get(1).isPairing);
        assertEquals("192.168.1.99", endpoints.get(2).host);

        String devicesOut = "List of devices attached\n"
            + "192.168.1.99:37000\toffline\n"
            + "192.168.1.42:38123\tdevice\n"
            + "R3GL303WWNE\tdevice\n";
        assertEquals("192.168.1.42:38123",
            WirelessAdbEngine.parseAlreadyConnectedTarget(devicesOut, "192.168.1.42"));

        String mdnsAutoOut = "List of devices attached\n"
            + "adb-R3GL303WWNE-abc123._adb-tls-connect._tcp\tdevice\n";
        assertEquals("adb-R3GL303WWNE-abc123._adb-tls-connect._tcp",
            WirelessAdbEngine.parseAlreadyConnectedTarget(mdnsAutoOut, "192.168.1.42"));

        // Pure-Java RFC 6762 mDNS PTR query builder + SRV/A response packet parser (with compression pointer)
        byte[] query = WirelessAdbEngine.buildMdnsPtrQuery(true, "_adb-tls-connect._tcp.local");
        assertTrue(query.length > 20);
        assertEquals(0x00, query[0]);
        assertEquals(0x01, query[5]); // QDCOUNT = 1

        // Construct a real DNS-SD response with SRV (port 39421) + A (192.168.1.42)
        java.io.ByteArrayOutputStream resp = new java.io.ByteArrayOutputStream();
        // Header: ID=0, Flags=0x8400 (response+AA), QD=0, AN=2, NS=0, AR=0
        resp.write(new byte[]{0, 0, (byte) 0x84, 0, 0, 0, 0, 2, 0, 0, 0, 0}, 0, 12);
        // Answer 1 (SRV): adb-phone._adb-tls-connect._tcp.local -> target "phone.local", port 39421 (0x99FD)
        for (String lbl : new String[]{"adb-phone", "_adb-tls-connect", "_tcp", "local"}) {
            byte[] b = lbl.getBytes(StandardCharsets.UTF_8);
            resp.write(b.length);
            resp.write(b, 0, b.length);
        }
        resp.write(0);
        // TYPE=SRV(33), CLASS=IN(1), TTL=120
        resp.write(new byte[]{0, 33, 0, 1, 0, 0, 0, 120}, 0, 8);
        // RDATA: priority=0, weight=0, port=39421 (0x99FD), target="phone.local" (1+5 + 1+5 + 1 = 13 bytes) -> rdLen = 19
        resp.write(new byte[]{0, 19, 0, 0, 0, 0, (byte) 0x99, (byte) 0xFD}, 0, 8);
        int targetOffset = resp.size(); // Save offset for compression pointer test in Answer 2!
        for (String lbl : new String[]{"phone", "local"}) {
            byte[] b = lbl.getBytes(StandardCharsets.UTF_8);
            resp.write(b.length);
            resp.write(b, 0, b.length);
        }
        resp.write(0);
        // Answer 2 (A): owner = compression pointer to "phone.local" -> 192.168.1.42
        resp.write(0xC0 | ((targetOffset >> 8) & 0x3F));
        resp.write(targetOffset & 0xFF);
        resp.write(new byte[]{0, 1, 0, 1, 0, 0, 0, 120, 0, 4, (byte) 192, (byte) 168, 1, 42}, 0, 14);

        byte[] respBytes = resp.toByteArray();
        java.util.Set<String> localSet = new java.util.HashSet<>(java.util.Arrays.asList("127.0.0.1", "192.168.1.42"));
        java.util.List<WirelessAdbEngine.DiscoveredEndpoint> parsed =
            WirelessAdbEngine.parseMdnsResponsePacket(respBytes, respBytes.length, "192.168.1.42", localSet);
        assertEquals(1, parsed.size());
        assertEquals("192.168.1.42", parsed.get(0).host);
        assertEquals(39421, parsed.get(0).port);
        assertFalse(parsed.get(0).isPairing);
    }

    @Test
    public void serverNativeSecurityMasksPasswordsAndRawKeysImmediatelyAndKeyPathsAfterSave() {
        // Exact asterisk-per-character masking
        assertEquals("", RemoteServerSecurityStore.maskAsterisks(0));
        assertEquals("**********", RemoteServerSecurityStore.maskAsterisks(10));

        // Key path vs raw key classification
        assertTrue(RemoteServerSecurityStore.isKeyPathInput("~/.ssh/id_ed25519"));
        assertTrue(RemoteServerSecurityStore.isKeyPathInput("/data/data/com.termux/files/home/.ssh/id_rsa"));
        assertTrue(RemoteServerSecurityStore.isKeyPathInput("$HOME/.ssh/prod.pem"));
        assertTrue(RemoteServerSecurityStore.isKeyPathInput("./keys/server.key"));
        assertTrue(RemoteServerSecurityStore.isKeyPathInput(""));
        assertFalse(RemoteServerSecurityStore.isKeyPathInput("-----BEGIN OPENSSH PRIVATE KEY-----\nabc123"));
        assertFalse(RemoteServerSecurityStore.isKeyPathInput("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAI..."));
        assertFalse(RemoteServerSecurityStore.isKeyPathInput("superSecretRawKeyToken9876"));

        // AsteriskPasswordTransformationMethod instantaneously hides every char (typed or pasted)
        RemoteServerSecurityStore.AsteriskPasswordTransformationMethod tm =
            RemoteServerSecurityStore.AsteriskPasswordTransformationMethod.getInstance();
        CharSequence masked = tm.getTransformation("PastedSecret!42", null);
        assertEquals(15, masked.length());
        assertEquals("***************", masked.toString());
        for (int i = 0; i < masked.length(); i++) {
            assertEquals('*', masked.charAt(i));
        }
        char[] buf = new char[5];
        ((android.text.GetChars) masked).getChars(2, 7, buf, 0);
        assertArrayEquals(new char[]{'*', '*', '*', '*', '*'}, buf);
    }

    @Test
    public void instantWiredUsbConnectionDetectorHasZeroFalsePositives() {
        // Completely unplugged / idle / suspended UDC -> NOT CONNECTED
        assertFalse(StudioUsbOtgBridge.isWiredConnectionActive(0, 0, false, false, false, "not attached", "none"));
        assertFalse(StudioUsbOtgBridge.isWiredConnectionActive(0, 0, false, false, false, "suspended", null));
        assertFalse(StudioUsbOtgBridge.isWiredConnectionActive(0, 0, false, false, false, null, null));

        // Real wired links -> CONNECTED immediately
        assertTrue(StudioUsbOtgBridge.isWiredConnectionActive(0, 0, true, false, false, null, null));
        assertTrue(StudioUsbOtgBridge.isWiredConnectionActive(0, 0, false, true, false, null, null));
        assertTrue(StudioUsbOtgBridge.isWiredConnectionActive(0, 0, false, false, true, null, null));
        assertTrue(StudioUsbOtgBridge.isWiredConnectionActive(0, 0, false, false, false, "configured", null));
        assertTrue(StudioUsbOtgBridge.isWiredConnectionActive(0, 0, false, false, false, "attached", null));
        assertTrue(StudioUsbOtgBridge.isWiredConnectionActive(1, 0, false, false, false, null, null));
        assertTrue(StudioUsbOtgBridge.isWiredConnectionActive(0, 1, false, false, false, null, null));
        assertTrue(StudioUsbOtgBridge.isWiredConnectionActive(0, 0, false, false, false, null, "host [device]"));
    }

    @Test
    public void nfcDirectRfAndMemoryPageFormattersRenderHexAndAsciiCleanly() {
        byte[] apduResp = new byte[]{'O', 'K', (byte) 0x90, 0x00};
        String formatted = StudioNfcHardwareEngine.formatBytesWithAscii(apduResp);
        assertTrue(formatted.contains("4F:4B:90:00"));
        assertTrue(formatted.contains("ASCII: OK.."));

        byte[] mem = new byte[]{0x04, 0x11, 0x22, 0x33, 'T', 'E', 'S', 'T'};
        String dump = StudioNfcHardwareEngine.formatMemoryPagesDump(mem, 4);
        assertTrue(dump.contains("P000: 04 11 22 33  | ..\"3"));
        assertTrue(dump.contains("P001: 54 45 53 54  | TEST"));
    }

    @Test
    public void universalSshCommandAndCliArgvParserHandlesAllFormatsAndFiltersHelpers() {
        // 1. Full OpenSSH command with port, key, jump host, local forward, and extra flags
        RemoteServerManager.ParsedConnection full = RemoteServerManager.parseCommandOrTarget(
            "ssh -p 22022 -i ~/.ssh/id_ed25519 -J jump@bastion:2222 -L 8080:127.0.0.1:7860 -4 -A -D 1080 user@192.168.0.15");
        assertNotNull(full);
        assertEquals(RemoteServerManager.PROTOCOL_SFTP, full.protocol);
        assertFalse(full.preferSftpFiles);
        assertEquals("192.168.0.15", full.host);
        assertEquals(22022, full.port);
        assertEquals("user", full.user);
        assertEquals("~/.ssh/id_ed25519", full.keyPath);
        assertEquals("jump@bastion:2222", full.jumpHost);
        assertEquals("127.0.0.1:7860", full.uiSpec);
        assertEquals("-4 -A -D 1080", full.extraOptions);

        // 2. sshpass wrapper + attached -p port
        RemoteServerManager.ParsedConnection passCmd = RemoteServerManager.parseCommandOrTarget(
            "sshpass -p MySecret99 ssh -p2222 root@10.0.0.5");
        assertNotNull(passCmd);
        assertEquals("MySecret99", passCmd.password);
        assertEquals("10.0.0.5", passCmd.host);
        assertEquals(2222, passCmd.port);
        assertEquals("root", passCmd.user);

        // 3. autossh + -o Port / ProxyJump
        RemoteServerManager.ParsedConnection autoCmd = RemoteServerManager.parseCommandOrTarget(
            "autossh -M 0 -o Port=22022 -o ProxyJump=hop@gw dev@srv.local");
        assertNotNull(autoCmd);
        assertEquals("srv.local", autoCmd.host);
        assertEquals(22022, autoCmd.port);
        assertEquals("dev", autoCmd.user);
        assertEquals("hop@gw", autoCmd.jumpHost);

        // 4. mosh --ssh="..."
        RemoteServerManager.ParsedConnection moshCmd = RemoteServerManager.parseCommandOrTarget(
            "mosh --ssh=\"ssh -p 2222 -i ~/.ssh/mosh_key\" dev@10.0.0.9");
        assertNotNull(moshCmd);
        assertEquals("10.0.0.9", moshCmd.host);
        assertEquals(2222, moshCmd.port);
        assertEquals("dev", moshCmd.user);
        assertEquals("~/.ssh/mosh_key", moshCmd.keyPath);

        // 5. SFTP with -P port (must NEVER mistake 22022 for host!)
        RemoteServerManager.ParsedConnection sftpCmd = RemoteServerManager.parseCommandOrTarget(
            "sftp -P 22022 -i ~/.ssh/id_rsa jeethnx@192.168.0.15");
        assertNotNull(sftpCmd);
        assertTrue(sftpCmd.preferSftpFiles);
        assertEquals("192.168.0.15", sftpCmd.host);
        assertEquals(22022, sftpCmd.port);
        assertEquals("jeethnx", sftpCmd.user);
        assertEquals("~/.ssh/id_rsa", sftpCmd.keyPath);

        // 6. ~/.ssh/config alias resolution via parseSshArgv
        java.util.List<RemoteServerManager.SshConfigEntry> cfgs = java.util.Collections.singletonList(
            new RemoteServerManager.SshConfigEntry(
                "prod-box", "203.0.113.10", 2200, "ops", "~/.ssh/prod_ed25519", "bastion@198.51.100.1"));
        RemoteServerManager.ParsedConnection aliased = RemoteServerManager.parseSshArgv(
            java.util.Arrays.asList("/data/data/com.termux/files/usr/bin/ssh", "prod-box"), cfgs);
        assertNotNull(aliased);
        assertEquals("prod-box", aliased.aliasName);
        assertEquals("203.0.113.10", aliased.host);
        assertEquals(2200, aliased.port);
        assertEquals("ops", aliased.user);
        assertEquals("~/.ssh/prod_ed25519", aliased.keyPath);
        assertEquals("bastion@198.51.100.1", aliased.jumpHost);

        // 7. Non-session helper queries, ProxyJump -W stdio children, and managed control sockets MUST return null
        assertNull(RemoteServerManager.parseSshArgv(java.util.Arrays.asList("ssh", "-G", "prod-box"), cfgs));
        assertNull(RemoteServerManager.parseSshArgv(java.util.Arrays.asList("ssh", "-V"), cfgs));
        assertNull(RemoteServerManager.parseSshArgv(java.util.Arrays.asList("ssh", "-O", "check", "host"), cfgs));
        assertNull(RemoteServerManager.parseSshArgv(
            java.util.Arrays.asList("ssh", "-l", "hop", "-W", "[192.0.2.1]:22022", "192.0.2.2"), cfgs));
        assertNull(RemoteServerManager.parseSshArgv(
            java.util.Arrays.asList("ssh", "-S", "/data/data/com.termux/files/home/.termux/remote/c_abc1", "u@h"), cfgs));
    }

    @Test
    public void universalSshValidationBlocksShellInjectionAndNormalizesAuthModes() {
        assertEquals(RemoteServerManager.AUTH_AUTO, RemoteServerManager.normalizeAuthMode(null));
        assertEquals(RemoteServerManager.AUTH_AUTO, RemoteServerManager.normalizeAuthMode("unknown"));
        assertEquals(RemoteServerManager.AUTH_KEY, RemoteServerManager.normalizeAuthMode("KEY"));
        assertEquals(RemoteServerManager.AUTH_PASSWORD, RemoteServerManager.normalizeAuthMode("password"));
        assertEquals(RemoteServerManager.AUTH_INTERACTIVE, RemoteServerManager.normalizeAuthMode("interactive"));

        assertTrue(RemoteServerManager.isValidJumpHost(""));
        assertTrue(RemoteServerManager.isValidJumpHost("bastion.example.com"));
        assertTrue(RemoteServerManager.isValidJumpHost("user@bastion:2222,hop2@10.0.0.1"));
        assertFalse(RemoteServerManager.isValidJumpHost("bastion;rm -rf /"));
        assertFalse(RemoteServerManager.isValidJumpHost("-oProxyCommand=bad"));

        assertTrue(RemoteServerManager.isValidExtraOptions(""));
        assertTrue(RemoteServerManager.isValidExtraOptions("-4 -A -C -D 1080"));
        assertTrue(RemoteServerManager.isValidExtraOptions("-o ForwardAgent=yes -o ServerAliveInterval=30"));
        assertFalse(RemoteServerManager.isValidExtraOptions("-4; id"));
        assertFalse(RemoteServerManager.isValidExtraOptions("-o ProxyCommand=$(whoami)"));
        assertFalse(RemoteServerManager.isValidExtraOptions("-4 | cat /etc/passwd"));
    }
}
