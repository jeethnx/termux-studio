package com.termux.app.custom;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Starts and maintains all built-in native upgrade bridges owned by {@code TermuxService}:
 * <ul>
 *   <li>{@link ShizukuShellServer} + native {@code $PREFIX/bin/rish} and {@code $PREFIX/bin/adb-su}</li>
 *   <li>{@link StudioTermuxApiServer} + native {@code $PREFIX/libexec/termux-api} (built-in Termux:API)</li>
 *   <li>{@link SafBridgeServer} + {@code $PREFIX/bin/saf-bridge} and {@code ~/saf-mounts/}</li>
 *   <li>{@link StudioProtectiveProxyServer} (default-on anonymising malware-blocking proxy)</li>
 *   <li>{@code ~/.termux/boot/} directory ready for built-in Termux:Boot scripts</li>
 * </ul>
 * {@code $PREFIX/bin} and {@code $PREFIX/tmp} are deliberately NEVER created here: a non-empty
 * {@code $PREFIX} makes {@code TermuxInstaller} skip the bootstrap.
 */
public final class StudioNativeServices {

    private static final String LOG_TAG = "StudioNativeServices";

    /** Readable inside PRoot --shared-tmp by non-root Linux users while protected by 0700 $PREFIX/tmp. */
    private static final int MODE_BRIDGE_SHARED_TMP = 0644;
    private static final int MODE_PRIVATE_EXEC = 0755;

    private static ExecutorService sExecutor;
    private static ShizukuShellServer sShizukuServer;
    private static SafBridgeServer sSafServer;
    private static StudioTermuxApiServer sTermuxApiServer;
    private static StudioVaultBridgeServer sVaultBridgeServer;

    private StudioNativeServices() {}

    /** Idempotent. Safe to call from any thread; the work runs on a private background thread. */
    public static synchronized void ensureStarted(@NonNull Context context) {
        final Context appContext = context.getApplicationContext();
        if (sExecutor == null || sExecutor.isShutdown()) {
            sExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "StudioNativeServices");
                t.setDaemon(true);
                return t;
            });
        }
        try {
            sExecutor.execute(() -> ensureStartedBlocking(appContext));
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to schedule bridge startup: " + t.getMessage());
        }
    }

    public static synchronized void shutdown() {
        if (sShizukuServer != null) sShizukuServer.stop();
        if (sSafServer != null) sSafServer.stop();
        if (sTermuxApiServer != null) sTermuxApiServer.stop();
        if (sVaultBridgeServer != null) sVaultBridgeServer.stop();
        sShizukuServer = null;
        sSafServer = null;
        sTermuxApiServer = null;
        sVaultBridgeServer = null;
        if (sExecutor != null) sExecutor.shutdownNow();
        sExecutor = null;
    }

    /** Immutable snapshot of a single Termux Studio loopback bridge / service. */
    public static final class BridgeStatus {
        public final String name;
        public final boolean running;
        public final int port;
        public final String detail;

        public BridgeStatus(@NonNull String name, boolean running, int port, @NonNull String detail) {
            this.name = name;
            this.running = running;
            this.port = port;
            this.detail = detail;
        }
    }

    /** Returns the set of TCP ports currently bound by internal Termux Studio bridges. */
    @NonNull
    public static Set<Integer> getInternalBridgePorts(@NonNull Context context) {
        Set<Integer> ports = new HashSet<>();
        synchronized (StudioNativeServices.class) {
            if (sShizukuServer != null && sShizukuServer.getPort() > 0) ports.add(sShizukuServer.getPort());
            if (sSafServer != null && sSafServer.getPort() > 0) ports.add(sSafServer.getPort());
            if (sTermuxApiServer != null && sTermuxApiServer.getPort() > 0) ports.add(sTermuxApiServer.getPort());
            if (sVaultBridgeServer != null && sVaultBridgeServer.getPort() > 0) ports.add(sVaultBridgeServer.getPort());
        }
        try {
            StudioProtectiveProxyServer proxy = StudioProtectiveProxyServer.getInstance(context);
            if (proxy.isRunning() && proxy.getBoundPort() > 0) ports.add(proxy.getBoundPort());
        } catch (Throwable ignored) {}
        return ports;
    }

    /** Returns a live health snapshot of all built-in bridges for {@link StudioAiHealthMonitor}. */
    @NonNull
    public static List<BridgeStatus> getBridgeHealthSnapshot(@NonNull Context context) {
        List<BridgeStatus> out = new ArrayList<>();
        boolean shizukuRunning;
        int shizukuPort;
        boolean apiRunning;
        int apiPort;
        boolean safRunning;
        int safPort;
        boolean vaultRunning;
        int vaultPort;
        synchronized (StudioNativeServices.class) {
            shizukuRunning = sShizukuServer != null && sShizukuServer.isRunning();
            shizukuPort = sShizukuServer != null ? sShizukuServer.getPort() : -1;
            apiRunning = sTermuxApiServer != null && sTermuxApiServer.isRunning();
            apiPort = sTermuxApiServer != null ? sTermuxApiServer.getPort() : -1;
            safRunning = sSafServer != null && sSafServer.isRunning();
            safPort = sSafServer != null ? sSafServer.getPort() : -1;
            vaultRunning = sVaultBridgeServer != null && sVaultBridgeServer.isRunning();
            vaultPort = sVaultBridgeServer != null ? sVaultBridgeServer.getPort() : -1;
        }

        boolean nativeRishPresent = hasNativeRishBinary(context);
        boolean shizukuBackend = StudioPhantomKillerManager.isShizukuReady();
        String adbTarget = WirelessAdbEngine.getConnectedTarget();
        String rishDetail = (nativeRishPresent ? "librish.so ELF" : "shell fallback")
            + " • " + (shizukuBackend ? "Shizuku ready"
                : (adbTarget != null && !adbTarget.isEmpty() ? "ADB " + adbTarget : "no elevated backend"));
        out.add(new BridgeStatus("Shizuku / rish Bridge", shizukuRunning, shizukuPort, rishDetail));
        out.add(new BridgeStatus("Termux:API Bridge", apiRunning, apiPort,
            apiRunning ? "43 built-in commands" : "stopped"));
        out.add(new BridgeStatus("SAF Storage Bridge", safRunning, safPort,
            safRunning ? "streaming virtual/USB/SD mounts" : "stopped"));
        out.add(new BridgeStatus("Vault & Studio IPC", vaultRunning, vaultPort,
            vaultRunning ? "vault, renew, doctor, tunnel, clip" : "stopped"));

        try {
            StudioProtectiveProxyServer proxy = StudioProtectiveProxyServer.getInstance(context);
            boolean enabled = StudioPrefsManager.isProxyTunnelEnabled(context);
            boolean running = proxy.isRunning();
            String detail = enabled
                ? (running ? (proxy.getBlockedCount() + " threats blocked") : "enabled (starting)")
                : "disabled by user";
            out.add(new BridgeStatus("Protective Proxy", running, proxy.getBoundPort(), detail));
        } catch (Throwable ignored) {}

        int activeTunnels = StudioTunnelManager.getInstance().getActiveCount();
        out.add(new BridgeStatus("Local Port Tunnels", true, -1,
            activeTunnels == 0 ? "idle (0 active)" : activeTunnels + " active forward(s)"));
        return out;
    }

    public static boolean hasNativeRishBinary(@NonNull Context context) {
        try {
            String libDir = context.getApplicationInfo() != null ? context.getApplicationInfo().nativeLibraryDir : null;
            if (libDir == null || libDir.isEmpty()) return false;
            File rish = new File(libDir, "librish.so");
            return rish.isFile() && rish.canExecute();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Watchdog recovery: cleanly restarts all loopback bridges, rewrites port/token files,
     * and re-provisions PRoot bridge binaries.
     */
    @NonNull
    public static String restartAllBridgesBlocking(@NonNull Context context) {
        Context app = context.getApplicationContext();
        synchronized (StudioNativeServices.class) {
            if (sShizukuServer != null) sShizukuServer.stop();
            if (sSafServer != null) sSafServer.stop();
            if (sTermuxApiServer != null) sTermuxApiServer.stop();
            if (sVaultBridgeServer != null) sVaultBridgeServer.stop();
            sShizukuServer = null;
            sSafServer = null;
            sTermuxApiServer = null;
            sVaultBridgeServer = null;
        }
        ensureStartedBlocking(app);
        try {
            StudioEnvironmentBridge.provisionPortableBridgeBinaries(app);
        } catch (Throwable ignored) {}
        int healthy = 0;
        List<BridgeStatus> statuses = getBridgeHealthSnapshot(app);
        for (BridgeStatus bs : statuses) {
            if (bs.running) healthy++;
        }
        return "Restarted Termux Studio bridges (" + healthy + "/" + statuses.size() + " active).";
    }

    static void ensureStartedBlocking(@NonNull Context context) {
        int shizukuPort = -1;
        int safPort = -1;
        int apiPort = -1;
        int vaultPort = -1;

        synchronized (StudioNativeServices.class) {
            try {
                if (sShizukuServer == null) sShizukuServer = new ShizukuShellServer();
                shizukuPort = sShizukuServer.start();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Shizuku shell server failed to start: " + t.getMessage());
            }
            try {
                if (sSafServer == null) sSafServer = new SafBridgeServer(context);
                safPort = sSafServer.start();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "SAF bridge server failed to start: " + t.getMessage());
            }
            try {
                if (sTermuxApiServer == null) sTermuxApiServer = new StudioTermuxApiServer(context);
                apiPort = sTermuxApiServer.start();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Built-in Termux:API server failed to start: " + t.getMessage());
            }
            try {
                if (sVaultBridgeServer == null) sVaultBridgeServer = new StudioVaultBridgeServer(context);
                vaultPort = sVaultBridgeServer.start();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Secret Vault / Renew bridge server failed to start: " + t.getMessage());
            }
            try {
                StudioProtectiveProxyServer.getInstance(context).ensureRunningIfEnabled();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Protective proxy failed to start: " + t.getMessage());
            }
        }

        // ~/saf-mounts and ~/.termux/boot live under HOME, which is not part of the bootstrap emptiness check.
        try {
            File home = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
            if (home.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                new File(home, "saf-mounts").mkdirs();
                //noinspection ResultOfMethodCallIgnored
                new File(home, ".termux/boot").mkdirs();
            }
        } catch (Throwable ignored) {}

        File tmp = StudioBridgeSupport.tmpDir();
        File bin = StudioBridgeSupport.binDir();

        if (tmp.isDirectory()) {
            StudioBridgeSupport.writeFile(new File(tmp, StudioBridgeSupport.TOKEN_FILE_NAME),
                StudioBridgeSupport.getToken().getBytes(StandardCharsets.UTF_8), MODE_BRIDGE_SHARED_TMP);
            String nativeLibDir = context.getApplicationInfo() != null ? context.getApplicationInfo().nativeLibraryDir : null;
            if (nativeLibDir != null && !nativeLibDir.isEmpty()) {
                StudioBridgeSupport.writeFile(new File(tmp, ".studio_native_lib_dir"),
                    nativeLibDir.getBytes(StandardCharsets.UTF_8), MODE_BRIDGE_SHARED_TMP);
            }
            if (shizukuPort > 0)
                StudioBridgeSupport.writeFile(new File(tmp, ShizukuShellServer.PORT_FILE_NAME),
                    String.valueOf(shizukuPort).getBytes(StandardCharsets.UTF_8), MODE_BRIDGE_SHARED_TMP);
            if (safPort > 0)
                StudioBridgeSupport.writeFile(new File(tmp, SafBridgeServer.PORT_FILE_NAME),
                    String.valueOf(safPort).getBytes(StandardCharsets.UTF_8), MODE_BRIDGE_SHARED_TMP);
            if (apiPort > 0)
                StudioBridgeSupport.writeFile(new File(tmp, StudioTermuxApiServer.PORT_FILE_NAME),
                    String.valueOf(apiPort).getBytes(StandardCharsets.UTF_8), MODE_BRIDGE_SHARED_TMP);
            if (vaultPort > 0)
                StudioBridgeSupport.writeFile(new File(tmp, StudioVaultBridgeServer.PORT_FILE_NAME),
                    String.valueOf(vaultPort).getBytes(StandardCharsets.UTF_8), MODE_BRIDGE_SHARED_TMP);
            NativeSecretSafeStore.syncVaultCliStateToPrefix(context);
        }

        if (bin.isDirectory()) {
            installWrapper(context, R.raw.rish, new File(bin, "rish"));
            installWrapper(context, R.raw.adb_su, new File(bin, "adb-su"));
            installWrapper(context, R.raw.saf_bridge, new File(bin, "saf-bridge"));
            installWrapper(context, R.raw.hint, new File(bin, "hint"));
            installWrapper(context, R.raw.studio_vault_cli, new File(bin, "studio-vault-cli"));
            installWrapper(context, R.raw.studio_renew, new File(bin, "renew"));
            installWrapper(context, R.raw.bytemixer, new File(bin, "bytemixer"));
            installWrapper(context, R.raw.bytemixer, new File(bin, "byte-mixer"));
            installWrapper(context, R.raw.usb_bridge, new File(bin, "usb-bridge"));
            installWrapper(context, R.raw.adb_bridge, new File(bin, "adb-bridge"));
            // Clean up removed studio-doctor script if present on upgrade
            //noinspection ResultOfMethodCallIgnored
            new File(bin, "studio-doctor").delete();
            installWrapper(context, R.raw.studio_tunnel, new File(bin, "studio-tunnel"));
            installWrapper(context, R.raw.studio_clip, new File(bin, "studio-clip"));
            // Clean up previously provisioned NFC bridge scripts if present on upgrade
            //noinspection ResultOfMethodCallIgnored
            new File(bin, "nfc-bridge").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(bin, "studio-nfc").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(bin, "hw-bridge").delete();

            // Install Vault -v flag hook under $PREFIX/etc/termux-studio/ (sourced only by interactive bash,
            // never from profile.d where POSIX sh/dash would reject bash array syntax).
            File studioEtc = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/termux-studio");
            if (!studioEtc.isDirectory()) //noinspection ResultOfMethodCallIgnored
                studioEtc.mkdirs();
            if (studioEtc.isDirectory()) {
                installWrapper(context, R.raw.studio_vault_flag, new File(studioEtc, "studio_vault_flag.sh"));
            }
            // Remove legacy profile.d copy so POSIX sh/dash/zsh login shells never fail to parse it.
            //noinspection ResultOfMethodCallIgnored
            new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/profile.d/studio_vault_flag.sh").delete();

            // Install built-in Termux:API bridge at $PREFIX/libexec/termux-api (replacing any broken
            // symlink pointing to termux-api-broadcast without touching termux-api-broadcast itself).
            File libexec = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "libexec");
            if (!libexec.isDirectory()) //noinspection ResultOfMethodCallIgnored
                libexec.mkdirs();
            if (libexec.isDirectory()) {
                installReplacingSymlink(context, R.raw.termux_api, new File(libexec, "termux-api"));
            }

            // Ensure core termux-* CLI entrypoints exist even if the `termux-api` APT package is not yet installed.
            installFallbackApiShimsIfMissing(bin);
        }
    }

    /** Replaces a symlink (like libexec/termux-api -> termux-api-broadcast) cleanly without overwriting the symlink target. */
    private static void installReplacingSymlink(@NonNull Context context, int rawResId, @NonNull File target) {
        try {
            byte[] desired = readRawNormalized(context, rawResId);
            boolean isSymlink = false;
            try {
                isSymlink = !target.getAbsolutePath().equals(target.getCanonicalPath());
            } catch (Throwable ignored) {}

            if (isSymlink) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            } else if (target.isFile() && sameContent(target, desired)) {
                chmodExecutable(target);
                return;
            }
            StudioBridgeSupport.writeFile(target, desired, MODE_PRIVATE_EXEC);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to install " + target.getAbsolutePath() + ": " + t.getMessage());
        }
    }

    /** Copy a raw script to {@code $PREFIX/bin} (chmod 755) unless an identical copy is already there. */
    private static void installWrapper(@NonNull Context context, int rawResId, @NonNull File target) {
        try {
            byte[] desired = readRawNormalized(context, rawResId);
            if (target.isFile() && sameContent(target, desired)) {
                chmodExecutable(target);
                return;
            }
            StudioBridgeSupport.writeFile(target, desired, MODE_PRIVATE_EXEC);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to install " + target.getName() + ": " + t.getMessage());
        }
    }

    /**
     * Installs minimal fallback wrappers ONLY for commands that are missing (never overwrites
     * official APT {@code termux-api} scripts). This guarantees core {@code termux-*} commands
     * work immediately out of the box on a fresh bootstrap before {@code pkg install termux-api}.
     */
    private static void installFallbackApiShimsIfMissing(@NonNull File binDir) {
        String[][] shims = {
            {"termux-battery-status", "BatteryStatus"},
            {"termux-clipboard-get", "Clipboard"},
            {"termux-clipboard-set", "Clipboard --ez set true"},
            {"termux-toast", "Toast"},
            {"termux-vibrate", "Vibrate"},
            {"termux-torch", "Torch"},
            {"termux-volume", "Volume"},
            {"termux-brightness", "Brightness"},
            {"termux-audio-info", "AudioInfo"},
            {"termux-wifi-connectioninfo", "WifiConnectionInfo"},
            {"termux-wifi-scaninfo", "WifiScanInfo"},
            {"termux-wifi-enable", "WifiEnable"},
            {"termux-notification", "Notification"},
            {"termux-notification-list", "NotificationList"},
            {"termux-notification-remove", "NotificationRemove"},
            {"termux-notification-channel", "NotificationChannel"},
            {"termux-location", "Location"},
            {"termux-sensor", "Sensor"},
            {"termux-camera-info", "CameraInfo"},
            {"termux-camera-photo", "CameraPhoto"},
            {"termux-tts-engines", "TextToSpeech --es engine LIST_AVAILABLE"},
            {"termux-tts-speak", "TextToSpeech"},
            {"termux-telephony-deviceinfo", "TelephonyDeviceInfo"},
            {"termux-telephony-cellinfo", "TelephonyCellInfo"},
            {"termux-telephony-call", "TelephonyCall"},
            {"termux-contact-list", "ContactList"},
            {"termux-sms-list", "SmsList"},
            {"termux-call-log", "CallLog"},
            {"termux-media-player", "MediaPlayer"},
            {"termux-media-scan", "MediaScanner"},
            {"termux-microphone-record", "MicRecorder"},
            {"termux-download", "Download"},
            {"termux-wallpaper", "Wallpaper"},
            {"termux-share", "Share"},
            {"termux-infrared-frequencies", "InfraredFrequencies"},
            {"termux-infrared-transmit", "InfraredTransmit"},
            {"termux-fingerprint", "Fingerprint"},
            {"termux-dialog", "Dialog"},
            {"termux-speech-to-text", "SpeechToText"},
            {"termux-storage-get", "StorageGet"},
            {"termux-keystore", "Keystore"},
            {"termux-job-scheduler", "JobScheduler"},
            {"termux-usb", "Usb"}
        };
        for (String[] entry : shims) {
            File target = new File(binDir, entry[0]);
            if (target.exists()) continue;
            String script = "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n"
                + "exec \"$PREFIX/libexec/termux-api\" " + entry[1] + " \"$@\"\n";
            StudioBridgeSupport.writeFile(target, script.getBytes(StandardCharsets.UTF_8), MODE_PRIVATE_EXEC);
        }
    }

    private static void chmodExecutable(@NonNull File file) {
        try {
            android.system.Os.chmod(file.getAbsolutePath(), MODE_PRIVATE_EXEC);
        } catch (Throwable ignored) {}
    }

    @NonNull
    private static byte[] readRawNormalized(@NonNull Context context, int rawResId) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (InputStream in = context.getResources().openRawResource(rawResId)) {
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) != -1) buffer.write(chunk, 0, n);
        }
        String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8).replace("\r\n", "\n").replace("\r", "\n");
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean sameContent(@NonNull File file, @Nullable byte[] expected) {
        if (expected == null || file.length() != expected.length) return false;
        try (InputStream in = new FileInputStream(file)) {
            byte[] actual = new byte[expected.length];
            int offset = 0;
            while (offset < actual.length) {
                int n = in.read(actual, offset, actual.length - offset);
                if (n == -1) return false;
                offset += n;
            }
            return java.util.Arrays.equals(actual, expected);
        } catch (Throwable t) {
            return false;
        }
    }
}
