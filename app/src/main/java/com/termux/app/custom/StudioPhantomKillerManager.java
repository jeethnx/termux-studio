package com.termux.app.custom;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;

/**
 * Manages disabling / restoring the Android 12–17 Phantom Process Killer using every available
 * elevated channel: {@code WRITE_SECURE_SETTINGS}, Shizuku, and local Wireless ADB loopback.
 */
public final class StudioPhantomKillerManager {

    private static final String LOG_TAG = "StudioPhantomKillerManager";
    public static final String KEY_DISABLE_PHANTOM_KILLER = "studio_disable_phantom_killer";
    private static final String FLAG_MONITOR = "settings_enable_monitor_phantom_procs";
    private static final String FLAG_MAX_PROCS = "max_phantom_processes";

    private static final ExecutorService sExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "StudioPhantomKiller");
        t.setDaemon(true);
        return t;
    });

    public interface Callback {
        void onComplete(boolean success, boolean disabledNow, @NonNull String statusSummary);
    }

    private StudioPhantomKillerManager() {}

    /** Returns true if Android's global feature flag currently has phantom process monitoring disabled. */
    public static boolean isPhantomKillerDisabled(@NonNull Context context) {
        try {
            ContentResolver cr = context.getContentResolver();
            String monitor = Settings.Global.getString(cr, FLAG_MONITOR);
            return "false".equalsIgnoreCase(monitor) || "0".equals(monitor);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Returns a human-readable live status string for the Settings summary. */
    @NonNull
    public static String getLiveStatusSummary(@NonNull Context context) {
        try {
            ContentResolver cr = context.getContentResolver();
            String monitor = Settings.Global.getString(cr, FLAG_MONITOR);
            String maxProcs = Settings.Global.getString(cr, FLAG_MAX_PROCS);
            boolean disabled = "false".equalsIgnoreCase(monitor) || "0".equals(monitor);
            if (disabled) {
                String limit = (maxProcs != null && !maxProcs.isEmpty()) ? maxProcs : "2147483647";
                return "Active \u00b7 Phantom killer disabled (monitor=false, limit=" + limit + ")";
            }
            return "Off \u00b7 Android default limit active (32 child processes)";
        } catch (Throwable t) {
            return "Prevent Android 12-17 from killing background proot distros & servers";
        }
    }

    /** Re-applies the phantom process killer disable settings silently on startup if enabled. */
    public static void applyOnStartupAsync(@NonNull Context context) {
        if (!StudioPrefsManager.getSharedPreferences(context).getBoolean(KEY_DISABLE_PHANTOM_KILLER, false)) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        sExecutor.execute(() -> {
            try {
                applyStateSync(appCtx, true);
                Logger.logDebug(LOG_TAG, "Re-applied phantom process killer disable settings on startup.");
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Failed to re-apply phantom killer settings on startup: " + t.getMessage());
            }
        });
    }

    /** Toggles the phantom process killer ON (disabled killer) or OFF (restored defaults) and verifies state. */
    public static void togglePhantomKiller(@NonNull Context context, boolean disableKiller) {
        togglePhantomKiller(context, disableKiller, null);
    }

    public static void togglePhantomKiller(@NonNull Context context, boolean disableKiller, @Nullable Callback callback) {
        Context appCtx = context.getApplicationContext();
        sExecutor.execute(() -> {
            Handler mainHandler = new Handler(Looper.getMainLooper());
            boolean verified = applyStateSync(appCtx, disableKiller);
            boolean disabledNow = isPhantomKillerDisabled(appCtx);
            String summary = getLiveStatusSummary(appCtx);

            mainHandler.post(() -> {
                if (verified) {
                    Toast.makeText(appCtx,
                        disableKiller
                            ? "Phantom Process Killer Disabled (monitor=false, limit=unlimited)"
                            : "Phantom Process Killer Restored (Android default: 32 processes)",
                        Toast.LENGTH_LONG).show();
                } else {
                    boolean needsShizukuPerm = false;
                    try {
                        needsShizukuPerm = Shizuku.pingBinder()
                            && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED;
                    } catch (Throwable ignored) {}
                    if (needsShizukuPerm) {
                        try { Shizuku.requestPermission(ShizukuShellServer.PERMISSION_REQUEST_CODE); } catch (Throwable ignored) {}
                        Toast.makeText(appCtx, "Shizuku permission requested — approve and toggle again.", Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(appCtx,
                            "Could not change Phantom Killer. Connect Shizuku or Wireless ADB, or grant WRITE_SECURE_SETTINGS in Native Authority.",
                            Toast.LENGTH_LONG).show();
                    }
                }
                if (callback != null) {
                    callback.onComplete(verified, disabledNow, summary);
                }
            });
        });
    }

    /**
     * Applies all phantom killer flags across WRITE_SECURE_SETTINGS, Shizuku, and Wireless ADB loopback,
     * then verifies the real system setting matches the requested state.
     */
    public static boolean applyStateSync(@NonNull Context context, boolean disableKiller) {
        String monitorVal = disableKiller ? "false" : "true";
        String maxVal = disableKiller ? "2147483647" : "32";
        String syncMode = disableKiller ? "persistent" : "none";

        // 1. Direct ContentResolver write via WRITE_SECURE_SETTINGS (instant, no Shizuku needed)
        try {
            StudioSystemBridge.putSetting(context, "global", FLAG_MONITOR, monitorVal);
            StudioSystemBridge.putSetting(context, "global", FLAG_MAX_PROCS, maxVal);
        } catch (Throwable ignored) {}

        // 2. Shell commands via BOTH Shizuku and local Wireless ADB loopback (also sets device_config!)
        String[] cmds = new String[] {
            "settings put global " + FLAG_MONITOR + " " + monitorVal,
            "settings put global " + FLAG_MAX_PROCS + " " + maxVal,
            "device_config set_sync_disabled_for_tests " + syncMode,
            "device_config put activity_manager max_phantom_processes " + maxVal
        };
        StudioNativeAuthority.executeElevationCommandsSync(context, cmds);

        // Give SettingsProvider a moment to flush before verifying
        try { Thread.sleep(120L); } catch (Throwable ignored) {}

        boolean nowDisabled = isPhantomKillerDisabled(context);
        return nowDisabled == disableKiller;
    }

    public static boolean isShizukuReady() {
        try {
            return Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    @Nullable
    public static String runShizukuCommand(@NonNull String shellCommand) {
        if (!isShizukuReady()) return null;
        Process process = null;
        try {
            Method method = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            method.setAccessible(true);
            String[] cmd = new String[]{"/system/bin/sh", "-c", shellCommand};
            process = (Process) method.invoke(null, new Object[]{cmd, null, "/data/local/tmp"});
            if (process == null) return null;
            try (InputStream in = process.getInputStream();
                 ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) != -1) baos.write(buf, 0, n);
                process.waitFor();
                return baos.toString("UTF-8").trim();
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "runShizukuCommand failed: " + t);
            return null;
        } finally {
            if (process != null) {
                try { process.destroy(); } catch (Throwable ignored) {}
            }
        }
    }
}
