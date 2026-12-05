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

    private static void ensureStartedBlocking(@NonNull Context context) {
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
            // Clean up previously provisioned NFC bridge scripts if present on upgrade
            //noinspection ResultOfMethodCallIgnored
            new File(bin, "nfc-bridge").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(bin, "studio-nfc").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(bin, "hw-bridge").delete();

            // Install Vault -v flag profile.d shell hook
            File profileD = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/profile.d");
            if (!profileD.isDirectory()) //noinspection ResultOfMethodCallIgnored
                profileD.mkdirs();
            if (profileD.isDirectory()) {
                installWrapper(context, R.raw.studio_vault_flag, new File(profileD, "studio_vault_flag.sh"));
            }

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
            {"termux-notification", "Notification"},
            {"termux-notification-list", "NotificationList"},
            {"termux-notification-remove", "NotificationRemove"},
            {"termux-location", "Location"},
            {"termux-sensor", "Sensor"},
            {"termux-camera-info", "CameraInfo"},
            {"termux-tts-engines", "TextToSpeech --es engine LIST_AVAILABLE"},
            {"termux-tts-speak", "TextToSpeech"},
            {"termux-telephony-deviceinfo", "TelephonyDeviceInfo"},
            {"termux-contact-list", "ContactList"},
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
