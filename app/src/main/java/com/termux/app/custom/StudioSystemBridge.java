package com.termux.app.custom;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

public final class StudioSystemBridge {

    private static final String LOG_TAG = "StudioSystemBridge";

    private StudioSystemBridge() {}

    public static boolean hasSecureSettingsPrivilege(@NonNull Context context) {
        return context.checkCallingOrSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
            == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasSystemSettingsPrivilege(@NonNull Context context) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            return Settings.System.canWrite(context);
        }
        return context.checkCallingOrSelfPermission(Manifest.permission.WRITE_SETTINGS)
            == PackageManager.PERMISSION_GRANTED;
    }

    @Nullable
    public static String getSetting(@NonNull Context context, @NonNull String table, @NonNull String key) {
        try {
            table = table.trim().toLowerCase(java.util.Locale.ROOT);
            switch (table) {
                case "global":
                    return Settings.Global.getString(context.getContentResolver(), key);
                case "secure":
                    return Settings.Secure.getString(context.getContentResolver(), key);
                case "system":
                    return Settings.System.getString(context.getContentResolver(), key);
                default:
                    Logger.logWarn(LOG_TAG, "Unknown settings table: " + table);
                    return null;
            }
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to read setting " + table + "/" + key, t);
            return null;
        }
    }

    public static boolean putSetting(@NonNull Context context, @NonNull String table, @NonNull String key, @Nullable String value) {
        try {
            table = table.trim().toLowerCase(java.util.Locale.ROOT);
            if (("global".equals(table) || "secure".equals(table)) && !hasSecureSettingsPrivilege(context)) {
                Logger.logDebug(LOG_TAG, "Skipping " + table + "/" + key + " write (WRITE_SECURE_SETTINGS not granted)");
                return false;
            }
            if ("system".equals(table) && !hasSystemSettingsPrivilege(context)) {
                Logger.logDebug(LOG_TAG, "Skipping system/" + key + " write (WRITE_SETTINGS not granted)");
                return false;
            }
            switch (table) {
                case "global":
                    return Settings.Global.putString(context.getContentResolver(), key, value);
                case "secure":
                    return Settings.Secure.putString(context.getContentResolver(), key, value);
                case "system":
                    return Settings.System.putString(context.getContentResolver(), key, value);
                default:
                    Logger.logWarn(LOG_TAG, "Unknown settings table: " + table);
                    return false;
            }
        } catch (SecurityException se) {
            Logger.logDebug(LOG_TAG, "Permission denied writing " + table + "/" + key + ": " + se.getMessage());
            return false;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to write setting " + table + "/" + key + "=" + value + ": " + t.getMessage());
            return false;
        }
    }

    public static boolean putSettingSelfHealing(@NonNull Context context, @NonNull String table, @NonNull String key, @Nullable String value) {
        if (putSetting(context, table, key, value)) return true;
        StudioNativeAuthority.selfElevateAllPrivileges(context);
        grantAllPrivilegesViaShizuku(context);
        try { Thread.sleep(250); } catch (Throwable ignored) {}
        return putSetting(context, table, key, value);
    }

    public static boolean isShizukuAvailable() {
        try {
            Class<?> shizukuClass = Class.forName("rikka.shizuku.Shizuku");
            Method pingBinderMethod = shizukuClass.getMethod("pingBinder");
            if (!Boolean.TRUE.equals(pingBinderMethod.invoke(null))) return false;
            Method isPreV11Method = shizukuClass.getMethod("isPreV11");
            if (Boolean.TRUE.equals(isPreV11Method.invoke(null))) return false;
            Method checkPermMethod = shizukuClass.getMethod("checkSelfPermission");
            Object perm = checkPermMethod.invoke(null);
            return perm instanceof Integer && ((Integer) perm) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean runShellCommandsViaShizuku(@NonNull String[] cmds) {
        if (!isShizukuAvailable() || cmds.length == 0) {
            return false;
        }
        Process process = null;
        try {
            Class<?> shizukuClass = Class.forName("rikka.shizuku.Shizuku");
            Method newProcessMethod = shizukuClass.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            newProcessMethod.setAccessible(true);
            process = (Process) newProcessMethod.invoke(null, new String[]{"sh"}, null, null);
            if (process != null) {
                final Process p = process;
                Thread drainOut = new Thread(() -> drainQuietly(p.getInputStream()), "ShizukuCmd-out");
                Thread drainErr = new Thread(() -> drainQuietly(p.getErrorStream()), "ShizukuCmd-err");
                drainOut.setDaemon(true);
                drainErr.setDaemon(true);
                drainOut.start();
                drainErr.start();
                try (OutputStream os = process.getOutputStream()) {
                    for (String cmd : cmds) {
                        if (cmd != null && !cmd.trim().isEmpty()) {
                            os.write((cmd + " >/dev/null 2>&1 || true\n").getBytes(StandardCharsets.UTF_8));
                        }
                    }
                    os.write("exit 0\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                // Note: ShizukuRemoteProcess.exitValue() throws IllegalArgumentException over Binder
                // while running, which breaks Process.waitFor(timeout, unit). Use blocking waitFor()
                // paired with a 20s watchdog thread instead.
                final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
                Thread watchdog = new Thread(() -> {
                    try {
                        Thread.sleep(20_000L);
                        if (!done.get()) {
                            try { p.destroy(); } catch (Throwable ignored) {}
                        }
                    } catch (InterruptedException ignored) {}
                }, "ShizukuCmd-watchdog");
                watchdog.setDaemon(true);
                watchdog.start();
                int exitCode;
                try {
                    exitCode = p.waitFor();
                } finally {
                    done.set(true);
                    watchdog.interrupt();
                }
                return exitCode == 0;
            }
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed executing shell commands via Shizuku", t);
        } finally {
            if (process != null) {
                try { process.destroy(); } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private static void drainQuietly(@Nullable java.io.InputStream is) {
        if (is == null) return;
        byte[] buf = new byte[2048];
        try {
            while (is.read(buf) != -1) {
                // discard output to prevent pipe buffer stalls
            }
        } catch (Throwable ignored) {}
    }

    public static boolean grantAllPrivilegesViaShizuku(@NonNull Context context) {
        if (!isShizukuAvailable()) {
            Logger.logDebug(LOG_TAG, "Shizuku binder unavailable");
            return false;
        }
        String pkg = context.getPackageName();
        String[] cmds = StudioNativeAuthority.buildElevationCommands(pkg, false);
        boolean ok = runShellCommandsViaShizuku(cmds);
        Logger.logInfo(LOG_TAG, "Shizuku full privilege grant completed (ok=" + ok + ")");
        return ok;
    }
}
