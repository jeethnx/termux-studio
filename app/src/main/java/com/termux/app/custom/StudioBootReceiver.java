package com.termux.app.custom;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.UserManager;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand.Runner;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Built-in native Termux:Boot receiver.
 * <p>
 * Automatically executes all non-hidden executable scripts in {@code ~/.termux/boot/} once per
 * device boot (after credential-encrypted storage is unlocked), while also bringing up Termux
 * Studio's native bridges ({@code termux-api}, {@code rish}, {@code saf-bridge}, Protective Proxy,
 * and Wireless ADB auto-connect) so boot scripts work identically to the standalone Termux:Boot APK.
 */
public final class StudioBootReceiver extends BroadcastReceiver {

    private static final String LOG_TAG = "StudioBootReceiver";
    public static final String ACTION_RUN_BOOT_SCRIPTS = "com.termux.action.RUN_BOOT_SCRIPTS";
    private static final String PREF_LAST_BOOT_COUNT = "studio_last_boot_count_ran";

    private static final ExecutorService sBootExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "StudioBootReceiver");
        t.setDaemon(true);
        return t;
    });

    /** Internal non-exported receiver for explicit manual boot-script execution. */
    public static final class ManualTriggerReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (context == null || intent == null) return;
            if (!ACTION_RUN_BOOT_SCRIPTS.equals(intent.getAction())) return;
            triggerAsync(context.getApplicationContext(), ACTION_RUN_BOOT_SCRIPTS, true, goAsync());
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (action == null) return;

        // Exported receiver ONLY handles genuine system boot actions — never external RUN_BOOT_SCRIPTS.
        boolean isBootAction = Intent.ACTION_BOOT_COMPLETED.equals(action)
            || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
            || Intent.ACTION_USER_UNLOCKED.equals(action)
            || "android.intent.action.QUICKBOOT_POWERON".equals(action)
            || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action);

        if (!isBootAction) return;

        final Context appContext = context.getApplicationContext();

        // Credential-encrypted storage (/data/data/com.termux/files/home) is unavailable before unlock.
        if (!isUserUnlocked(appContext)) {
            Logger.logDebug(LOG_TAG, "Skipping " + action + " until user storage is unlocked");
            return;
        }

        // Deduplicate per device boot so QUICKBOOT_POWERON + BOOT_COMPLETED + USER_UNLOCKED never run scripts twice.
        if (alreadyRanThisBoot(appContext)) {
            Logger.logDebug(LOG_TAG, "Boot scripts already ran for current boot count; skipping duplicate " + action);
            return;
        }

        triggerAsync(appContext, action, false, goAsync());
    }

    /** Programmatic entry point for in-app manual execution of ~/.termux/boot scripts. */
    public static void triggerManually(@NonNull Context context) {
        triggerAsync(context.getApplicationContext(), ACTION_RUN_BOOT_SCRIPTS, true, null);
    }

    private static void triggerAsync(@NonNull Context appContext,
                                     @NonNull String action,
                                     boolean manualTrigger,
                                     @Nullable PendingResult pendingResult) {
        sBootExecutor.execute(() -> {
            PowerManager.WakeLock wl = acquireBriefWakeLock(appContext);
            try {
                runBootSequence(appContext, action, manualTrigger);
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Boot sequence failed: " + t.getMessage());
            } finally {
                if (wl != null && wl.isHeld()) {
                    try { wl.release(); } catch (Throwable ignored) {}
                }
                if (pendingResult != null) {
                    try { pendingResult.finish(); } catch (Throwable ignored) {}
                }
            }
        });
    }

    private static void runBootSequence(@NonNull Context context, @NonNull String action, boolean manualTrigger) {
        Logger.logInfo(LOG_TAG, "Running native Termux:Boot sequence (action=" + action + ")");

        // 1. Bring up native bridges synchronously on this background thread so port/token files exist
        //    BEFORE any ~/.termux/boot script invokes termux-*, rish, saf-bridge, or curl.
        StudioNativeServices.ensureStartedBlocking(context);
        StudioProtectiveProxyServer.getInstance(context).ensureRunningIfEnabled();
        WirelessAdbEngine.autoConnectIfPossible(context);

        // Re-schedule periodic mass sync & AI Health Monitor alarms after reboot.
        try {
            if (StudioPrefsManager.getSharedPreferences(context).getBoolean("studio_auto_mass_sync_enabled", true)) {
                StudioMassSyncEngine.scheduleIntervalPolling(context);
            }
            StudioAiHealthMonitor.schedulePeriodicAudit(context);
        } catch (Throwable ignored) {}

        // 2. Ensure ~/.termux/boot exists and scan scripts
        File bootDir = getBootDirectory();
        if (!bootDir.isDirectory()) {
            Logger.logDebug(LOG_TAG, "No ~/.termux/boot directory found");
            if (!manualTrigger) markRanThisBoot(context);
            return;
        }

        File[] bootFiles = bootDir.listFiles();
        if (bootFiles == null || bootFiles.length == 0) {
            if (!manualTrigger) markRanThisBoot(context);
            return;
        }

        Arrays.sort(bootFiles, Comparator.comparing(File::getName));
        if (!manualTrigger) markRanThisBoot(context);

        int dispatched = 0;
        for (File file : bootFiles) {
            if (!file.isFile()) continue;
            String name = file.getName();
            if (name.startsWith(".") || name.endsWith("~")) continue;

            if (!file.canExecute()) {
                //noinspection ResultOfMethodCallIgnored
                file.setExecutable(true, false);
            }

            Logger.logInfo(LOG_TAG, "Executing boot script: " + file.getAbsolutePath());
            dispatchBootScript(context, file);
            dispatched++;
        }
        Logger.logInfo(LOG_TAG, "Dispatched " + dispatched + " Termux:Boot script(s)");
    }

    private static void dispatchBootScript(@NonNull Context context, @NonNull File script) {
        Intent executeIntent = new Intent(context, TermuxService.class);
        executeIntent.setAction(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_SERVICE_EXECUTE);
        executeIntent.setData(Uri.fromFile(script));
        executeIntent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_RUNNER, Runner.APP_SHELL.getName());
        executeIntent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_WORKDIR, TermuxConstants.TERMUX_HOME_DIR_PATH);
        executeIntent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_COMMAND_LABEL, "Termux:Boot · " + script.getName());

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(executeIntent);
            } else {
                context.startService(executeIntent);
            }
        } catch (Throwable fgsError) {
            // Android 12+ may restrict startForegroundService if battery optimization wasn't exempted yet:
            // fall back to running the script directly in background with full Termux environment.
            Logger.logWarn(LOG_TAG, "startForegroundService restricted for boot script " + script.getName()
                + ", running direct fallback: " + fgsError.getMessage());
            runDirectFallback(context, script);
        }
    }

    private static void runDirectFallback(@NonNull Context context, @NonNull File script) {
        try {
            File bash = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/bash");
            ProcessBuilder pb = bash.isFile()
                ? new ProcessBuilder(bash.getAbsolutePath(), "-lc", "\"" + script.getAbsolutePath().replace("\"", "\\\"") + "\"")
                : new ProcessBuilder(script.getAbsolutePath());
            pb.directory(new File(TermuxConstants.TERMUX_HOME_DIR_PATH));
            pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            pb.environment().put("TMPDIR", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/tmp");
            pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
            pb.environment().remove("LD_PRELOAD");
            pb.redirectErrorStream(true);
            final Process proc = pb.start();
            // Drain merged stdout/stderr so boot scripts producing >64KB output never deadlock on a full pipe.
            Thread drainer = new Thread(() -> {
                try (java.io.InputStream is = proc.getInputStream()) {
                    byte[] buf = new byte[4096];
                    while (is.read(buf) != -1) {
                        // discard
                    }
                } catch (Throwable ignored) {}
            }, "StudioBootFallback-drain");
            drainer.setDaemon(true);
            drainer.start();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Direct fallback failed for boot script " + script.getName() + ": " + t.getMessage());
            StudioErrorLogManager.getInstance(context).record(
                StudioErrorLogManager.Severity.MAJOR, "Termux:Boot",
                "Failed to execute " + script.getName() + ": " + t.getMessage());
        }
    }

    @NonNull
    public static File getBootDirectory() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".termux/boot");
    }

    private static boolean isUserUnlocked(@NonNull Context context) {
        UserManager um = (UserManager) context.getSystemService(Context.USER_SERVICE);
        return um == null || um.isUserUnlocked();
    }

    private static int getCurrentBootCount(@NonNull Context context) {
        try {
            return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean alreadyRanThisBoot(@NonNull Context context) {
        int current = getCurrentBootCount(context);
        if (current < 0) return false;
        int last = StudioPrefsManager.getSharedPreferences(context).getInt(PREF_LAST_BOOT_COUNT, -2);
        return last == current;
    }

    private static void markRanThisBoot(@NonNull Context context) {
        int current = getCurrentBootCount(context);
        if (current >= 0) {
            StudioPrefsManager.getSharedPreferences(context).edit()
                .putInt(PREF_LAST_BOOT_COUNT, current).apply();
        }
    }

    @SuppressLint("WakelockTimeout")
    private static PowerManager.WakeLock acquireBriefWakeLock(@NonNull Context context) {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return null;
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "termux:studio-boot");
            wl.acquire(30_000L);
            return wl;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
