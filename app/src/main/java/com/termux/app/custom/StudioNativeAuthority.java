package com.termux.app.custom;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.AppOpsManager;
import android.app.KeyguardManager;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class StudioNativeAuthority {

    private static final String LOG_TAG = "StudioNativeAuthority";

    private static final java.util.concurrent.ExecutorService sExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor();
    private static WifiManager.WifiLock sLowLatencyLock;
    @Nullable private static WeakReference<Runnable> sActiveDashboardRefresh;

    private StudioNativeAuthority() {}

    public interface PrivilegeChecker {
        boolean isGranted();
    }

    private static final class PrivilegeItem {
        final String label;
        final String description;
        final PrivilegeChecker checker;
        final String[] elevationCmds;
        final boolean isDeviceAdmin;

        PrivilegeItem(String label, String description, PrivilegeChecker checker,
                      String[] elevationCmds, boolean isDeviceAdmin) {
            this.label = label;
            this.description = description;
            this.checker = checker;
            this.elevationCmds = elevationCmds;
            this.isDeviceAdmin = isDeviceAdmin;
        }
    }

    private static final class DashboardRow {
        final PrivilegeItem item;
        final TextView markerView;
        final TextView titleView;
        final TextView descView;
        boolean checkedOff;

        DashboardRow(PrivilegeItem item, TextView markerView, TextView titleView, TextView descView) {
            this.item = item;
            this.markerView = markerView;
            this.titleView = titleView;
            this.descView = descView;
            this.checkedOff = false;
        }
    }

    public static boolean enforceCallerAndUnlocked(@NonNull Context context) {
        if (Binder.getCallingUid() != Process.myUid()) {
            Logger.logWarn(LOG_TAG, "Blocked caller UID mismatch: " + Binder.getCallingUid());
            return false;
        }

        KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null && km.isDeviceLocked()) {
            Logger.logWarn(LOG_TAG, "Blocked mutating system settings while device screen is locked.");
            return false;
        }
        return true;
    }

    public static void maximizeProcessAuthority(@NonNull Context context) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed setting thread priority: " + t.getMessage());
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null && sLowLatencyLock == null) {
                    sLowLatencyLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Termux:StudioLowLatency");
                    sLowLatencyLock.acquire();
                    Logger.logInfo(LOG_TAG, "Acquired WIFI_MODE_FULL_LOW_LATENCY lock.");
                }
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed acquiring Wi-Fi low latency lock: " + t.getMessage());
        }
    }

    /**
     * Builds the full list of ADB/Shizuku shell commands to grant maximum privileged permissions,
     * AppOps, unrestricted battery, phantom process unlock, and (optionally) Device Admin.
     */
    @NonNull
    public static String[] buildElevationCommands(@NonNull String pkg, boolean includeDeviceAdmin) {
        List<String> cmds = new ArrayList<>(Arrays.asList(
            // Unlock restricted settings first on Android 13-17 so special access & Device Admin succeed
            "cmd appops set " + pkg + " ACCESS_RESTRICTED_SETTINGS allow",
            // Privileged & diagnostic permissions
            "pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS",
            "pm grant " + pkg + " android.permission.DUMP",
            "pm grant " + pkg + " android.permission.READ_LOGS",
            "pm grant " + pkg + " android.permission.CHANGE_CONFIGURATION",
            "pm grant " + pkg + " android.permission.PACKAGE_USAGE_STATS",
            "pm grant " + pkg + " android.permission.GET_APP_OPS_STATS",
            "pm grant " + pkg + " android.permission.BATTERY_STATS",
            "pm grant " + pkg + " android.permission.SET_DEBUG_APP",
            "pm grant " + pkg + " android.permission.SET_PROCESS_LIMIT",
            "pm grant " + pkg + " android.permission.SET_ALWAYS_FINISH",
            "pm grant " + pkg + " android.permission.SIGNAL_PERSISTENT_PROCESSES",
            // Runtime permissions (auto-granted silently when ADB/Shizuku is available)
            "pm grant " + pkg + " android.permission.POST_NOTIFICATIONS",
            "pm grant " + pkg + " android.permission.NEARBY_WIFI_DEVICES",
            "pm grant " + pkg + " android.permission.BLUETOOTH_CONNECT",
            "pm grant " + pkg + " android.permission.BLUETOOTH_SCAN",
            "pm grant " + pkg + " android.permission.BLUETOOTH_ADVERTISE",
            "pm grant " + pkg + " android.permission.CAMERA",
            "pm grant " + pkg + " android.permission.RECORD_AUDIO",
            "pm grant " + pkg + " android.permission.ACCESS_FINE_LOCATION",
            "pm grant " + pkg + " android.permission.ACCESS_COARSE_LOCATION",
            "pm grant " + pkg + " android.permission.READ_PHONE_STATE",
            "pm grant " + pkg + " android.permission.ACTIVITY_RECOGNITION",
            "pm grant " + pkg + " android.permission.READ_EXTERNAL_STORAGE",
            "pm grant " + pkg + " android.permission.WRITE_EXTERNAL_STORAGE",
            "pm grant " + pkg + " android.permission.READ_MEDIA_IMAGES",
            "pm grant " + pkg + " android.permission.READ_MEDIA_VIDEO",
            "pm grant " + pkg + " android.permission.READ_MEDIA_AUDIO",
            // Special AppOps gates
            "cmd appops set " + pkg + " MANAGE_EXTERNAL_STORAGE allow",
            "cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow",
            "cmd appops set " + pkg + " RUN_IN_BACKGROUND allow",
            "cmd appops set " + pkg + " SYSTEM_ALERT_WINDOW allow",
            "cmd appops set " + pkg + " WRITE_SETTINGS allow",
            "cmd appops set " + pkg + " GET_USAGE_STATS allow",
            "cmd appops set " + pkg + " PACKAGE_USAGE_STATS allow",
            "cmd appops set " + pkg + " REQUEST_INSTALL_PACKAGES allow",
            "cmd appops set " + pkg + " LEGACY_STORAGE allow",
            "cmd appops set " + pkg + " SCHEDULE_EXACT_ALARM allow",
            "cmd appops set " + pkg + " USE_EXACT_ALARM allow",
            "cmd appops set " + pkg + " POST_NOTIFICATION allow",
            "cmd appops set " + pkg + " START_FOREGROUND allow",
            "cmd appops set " + pkg + " WAKE_LOCK allow",
            "cmd appops set " + pkg + " PROJECT_MEDIA allow",
            "cmd appops set " + pkg + " PICTURE_IN_PICTURE allow",
            // Power, standby, phantom process killer & hidden API policy
            "dumpsys deviceidle whitelist +" + pkg,
            "am set-standby-bucket " + pkg + " active",
            "settings put global settings_enable_monitor_phantom_procs false",
            "settings put global max_phantom_processes 2147483647",
            "settings put global hidden_api_policy 1"
        ));
        if (includeDeviceAdmin) {
            cmds.add("dpm set-active-admin " + pkg + "/com.termux.app.custom.StudioDeviceAdminReceiver");
        }
        return cmds.toArray(new String[0]);
    }

    /** Executes one or more shell commands synchronously via Shizuku and/or local ADB loopback. */
    public static void executeElevationCommandsSync(@NonNull Context context, @NonNull String[] cmds) {
        if (cmds.length == 0) return;
        Context appContext = context.getApplicationContext();

        if (StudioSystemBridge.isShizukuAvailable()) {
            StudioSystemBridge.runShellCommandsViaShizuku(cmds);
        }

        try {
            File adbBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/adb");
            if (adbBin.exists()) {
                StringBuilder joined = new StringBuilder();
                for (String c : cmds) {
                    if (c == null || c.trim().isEmpty()) continue;
                    joined.append(c).append(" >/dev/null 2>&1 || true; ");
                }
                String cmd = "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "\"; "
                    + "\"" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" shell \"" + joined.toString().replace("\"", "\\\"") + "\"";
                ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
                pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
                pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
                pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
                pb.redirectErrorStream(true);
                java.lang.Process proc = pb.start();
                proc.waitFor();
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "ADB elevation command error: " + t.getMessage());
        }
    }

    /** Silent background elevation (never pops up Device Admin UI). */
    public static void selfElevateAllPrivileges(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        if (!enforceCallerAndUnlocked(appContext)) return;

        sExecutor.execute(() -> {
            try {
                String pkg = appContext.getPackageName();
                executeElevationCommandsSync(appContext, buildElevationCommands(pkg, false));
                StudioPrefsManager.notifyConfigChanged();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Self elevation failed: " + t.getMessage());
            }
        });
    }

    public static boolean toggleZeroAnimationScale(@NonNull Context context, boolean enable) {
        if (!enforceCallerAndUnlocked(context)) return false;
        String val = enable ? "0.0" : "1.0";
        boolean b1 = StudioSystemBridge.putSetting(context, "global", "window_animation_scale", val);
        boolean b2 = StudioSystemBridge.putSetting(context, "global", "transition_animation_scale", val);
        boolean b3 = StudioSystemBridge.putSetting(context, "global", "animator_duration_scale", val);
        return b1 && b2 && b3;
    }

    public static void setPrivateDns(@NonNull Context context, @NonNull String mode) {
        if (!enforceCallerAndUnlocked(context)) return;
        if ("off".equalsIgnoreCase(mode)) {
            StudioSystemBridge.putSetting(context, "global", "private_dns_mode", "off");
            StudioSystemBridge.putSetting(context, "global", "private_dns_specifier", "");
            Toast.makeText(context, "Private DNS Disabled", Toast.LENGTH_SHORT).show();
            return;
        }
        if ("custom".equalsIgnoreCase(mode)) {
            if (context instanceof Activity) promptCustomDns((Activity) context);
            return;
        }
        boolean b1 = StudioSystemBridge.putSetting(context, "global", "private_dns_mode", "hostname");
        boolean b2 = StudioSystemBridge.putSetting(context, "global", "private_dns_specifier", mode);
        Toast.makeText(context, (b1 && b2) ? "Private DNS locked to " + mode : "WRITE_SECURE_SETTINGS required for Private DNS", Toast.LENGTH_SHORT).show();
    }

    private static void promptCustomDns(@NonNull Activity activity) {
        EditText input = new EditText(activity);
        input.setHint("e.g. dns.nextdns.io");
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setTitle("Set Custom Encrypted DNS Hostname").setView(input)
            .setPositiveButton("Apply", (dialog, which) -> {
                String specifier = input.getText().toString().trim();
                if (!specifier.isEmpty()) setPrivateDns(activity, specifier);
            }).setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(builder);
    }

    /** Only invoked when self-elevating inside the Native Authority & Privilege Dashboard. */
    public static void requestOrToggleDeviceAdmin(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) activity.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName component = new ComponentName(activity, StudioDeviceAdminReceiver.class);
            if (dpm != null && !dpm.isAdminActive(component)) {
                Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component);
                intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Grants Termux Studio hardware & lock screen authority.");
                activity.startActivity(intent);
            } else if (dpm != null && dpm.isAdminActive(component)) {
                Toast.makeText(activity, "Termux Device Admin is ACTIVE!", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            promptRestrictedSettingsHelp(activity);
        }
    }

    private static void promptRestrictedSettingsHelp(@NonNull Activity activity) {
        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setTitle("Android Restricted Settings Guide")
            .setMessage("On Android 13-17, sideloaded apps require one-time approval to activate Device Admin:\n\n1. Open Settings -> Apps -> Termux\n2. Tap the top-right 3-dots menu (\u22ee)\n3. Tap 'Allow restricted settings'\n4. Return here and tap Self-Elevate All again.")
            .setPositiveButton("Open App Info", (d, w) -> {
                try {
                    Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    intent.setData(Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(intent);
                } catch (Throwable ignored) {}
            }).setNegativeButton("OK", null);
        StudioDialogHelper.showThemedDialog(builder);
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void toggleNativeSuBinary(boolean enable) {
        try {
            java.io.File binDir = new java.io.File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin");
            if (!binDir.exists()) binDir.mkdirs();
            java.io.File suFile = new java.io.File(binDir, "su");

            if (!enable) {
                if (suFile.exists()) suFile.delete();
                return;
            }

            String content = "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n"
                + "export PREFIX=\"${PREFIX:-" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "}\"\n"
                + "export HOME=\"${HOME:-" + TermuxConstants.TERMUX_HOME_DIR_PATH + "}\"\n"
                + """
                export PATH="$PREFIX/bin:/sbin:/system/sbin:/system/bin:/system/xbin:$PATH"
                unset LD_PRELOAD
                
                ADB_MODE=0
                case "$1" in
                  --adb|--shell)
                    ADB_MODE=1
                    shift
                    ;;
                esac
                
                if [ "$ADB_MODE" -eq 1 ]; then
                  if command -v adb-su >/dev/null 2>&1; then exec adb-su "$@";
                  elif command -v rish >/dev/null 2>&1; then exec rish "$@";
                  else echo "su: --adb requested but adb-su/rish bridge is unavailable." >&2; exit 1; fi
                fi
                
                # Check for genuine native root (KernelSU, Magisk, APatch, standard su)
                for cand in /system/bin/su /system/xbin/su /sbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su; do
                  if [ -x "$cand" ]; then
                    if [ "$1" = "-c" ]; then
                      shift
                      exec "$cand" -c "$*"
                    elif [ $# -gt 0 ]; then
                      exec "$cand" -c "$*"
                    else
                      exec "$cand"
                    fi
                  fi
                done
                
                # Fallback to proot/fakeroot simulated root environment if the device is UNROOTED
                IS_INSIDE_PROOT=0
                if [ -n "$PROOT_TMP_DIR" ] || { [ -f /proc/self/status ] && grep -q 'TracerPid:[[:space:]]*[1-9]' /proc/self/status 2>/dev/null; }; then
                  IS_INSIDE_PROOT=1
                fi
                
                export USER=root
                export LOGNAME=root
                export PS1='\\[\\e[1;31m\\]#\\[\\e[0m\\] '
                
                if [ "$1" = "-c" ]; then
                  shift
                  if [ "$IS_INSIDE_PROOT" -eq 1 ]; then
                    command -v fakeroot >/dev/null 2>&1 && exec fakeroot -- "$PREFIX/bin/bash" -c "$*" || exec "$PREFIX/bin/bash" -c "$*"
                  else
                    command -v proot >/dev/null 2>&1 && exec proot -0 "$PREFIX/bin/bash" -c "$*" || exec fakeroot -- "$PREFIX/bin/bash" -c "$*"
                  fi
                elif [ $# -gt 0 ]; then
                  if [ "$IS_INSIDE_PROOT" -eq 1 ]; then
                    command -v fakeroot >/dev/null 2>&1 && exec fakeroot -- "$@" || exec "$@"
                  else
                    command -v proot >/dev/null 2>&1 && exec proot -0 "$@" || exec fakeroot -- "$@"
                  fi
                else
                  if [ "$IS_INSIDE_PROOT" -eq 1 ]; then
                    command -v fakeroot >/dev/null 2>&1 && exec fakeroot -- "$PREFIX/bin/bash" -l || exec "$PREFIX/bin/bash" -l
                  else
                    command -v proot >/dev/null 2>&1 && exec proot -0 -w "$PWD" "$PREFIX/bin/bash" -l || exec fakeroot -- "$PREFIX/bin/bash" -l
                  fi
                fi
                """;

            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(suFile, false)) {
                fos.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            suFile.setExecutable(true, false);
            suFile.setReadable(true, false);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed toggling native SU binary: " + t.getMessage());
        }
    }

    /** Called from Activity.onResume() so returning from Device Admin / Settings checks off newly granted items live. */
    public static void refreshActiveDashboardIfOpen(@NonNull Activity activity) {
        WeakReference<Runnable> ref = sActiveDashboardRefresh;
        Runnable r = ref != null ? ref.get() : null;
        if (r != null) {
            activity.runOnUiThread(r);
        }
    }

    @NonNull
    private static List<PrivilegeItem> buildPrivilegeChecklist(@NonNull Activity activity) {
        String pkg = activity.getPackageName();
        List<PrivilegeItem> items = new ArrayList<>();

        items.add(new PrivilegeItem(
            "WRITE_SECURE_SETTINGS",
            "Modify secure & global system settings",
            () -> checkPerm(activity, Manifest.permission.WRITE_SECURE_SETTINGS),
            new String[]{"pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS"},
            false
        ));
        items.add(new PrivilegeItem(
            "DUMP",
            "System service diagnostics & dumps",
            () -> checkPerm(activity, Manifest.permission.DUMP),
            new String[]{"pm grant " + pkg + " android.permission.DUMP"},
            false
        ));
        items.add(new PrivilegeItem(
            "READ_LOGS",
            "System logcat stream access",
            () -> checkPerm(activity, Manifest.permission.READ_LOGS),
            new String[]{"pm grant " + pkg + " android.permission.READ_LOGS"},
            false
        ));
        items.add(new PrivilegeItem(
            "CHANGE_CONFIGURATION",
            "Locale & UI scale configuration",
            () -> checkPerm(activity, Manifest.permission.CHANGE_CONFIGURATION),
            new String[]{"pm grant " + pkg + " android.permission.CHANGE_CONFIGURATION"},
            false
        ));
        items.add(new PrivilegeItem(
            "PACKAGE_USAGE_STATS",
            "App usage telemetry & activity stats",
            () -> hasUsageStatsAccess(activity),
            new String[]{
                "pm grant " + pkg + " android.permission.PACKAGE_USAGE_STATS",
                "cmd appops set " + pkg + " GET_USAGE_STATS allow",
                "cmd appops set " + pkg + " PACKAGE_USAGE_STATS allow"
            },
            false
        ));
        items.add(new PrivilegeItem(
            "GET_APP_OPS_STATS",
            "Inspect AppOps permission states",
            () -> checkPerm(activity, "android.permission.GET_APP_OPS_STATS"),
            new String[]{"pm grant " + pkg + " android.permission.GET_APP_OPS_STATS"},
            false
        ));
        items.add(new PrivilegeItem(
            "BATTERY_STATS",
            "Hardware battery & power telemetry",
            () -> checkPerm(activity, "android.permission.BATTERY_STATS"),
            new String[]{"pm grant " + pkg + " android.permission.BATTERY_STATS"},
            false
        ));
        items.add(new PrivilegeItem(
            "SET_DEBUG_APP",
            "Debug & process control privileges",
            () -> checkPerm(activity, "android.permission.SET_DEBUG_APP"),
            new String[]{
                "pm grant " + pkg + " android.permission.SET_DEBUG_APP",
                "pm grant " + pkg + " android.permission.SET_PROCESS_LIMIT",
                "pm grant " + pkg + " android.permission.SET_ALWAYS_FINISH",
                "pm grant " + pkg + " android.permission.SIGNAL_PERSISTENT_PROCESSES"
            },
            false
        ));
        items.add(new PrivilegeItem(
            "MANAGE_EXTERNAL_STORAGE",
            "All files storage access without scoped limits",
            () -> isStorageManager(activity),
            new String[]{
                "cmd appops set " + pkg + " MANAGE_EXTERNAL_STORAGE allow",
                "cmd appops set " + pkg + " LEGACY_STORAGE allow"
            },
            false
        ));
        items.add(new PrivilegeItem(
            "SYSTEM_ALERT_WINDOW",
            "Display floating windows & X11 overlays",
            () -> Settings.canDrawOverlays(activity),
            new String[]{"cmd appops set " + pkg + " SYSTEM_ALERT_WINDOW allow"},
            false
        ));
        items.add(new PrivilegeItem(
            "WRITE_SETTINGS",
            "Modify system display & sound settings",
            () -> Settings.System.canWrite(activity),
            new String[]{"cmd appops set " + pkg + " WRITE_SETTINGS allow"},
            false
        ));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            items.add(new PrivilegeItem(
                "REQUEST_INSTALL_PACKAGES",
                "Install APK packages directly",
                () -> activity.getPackageManager().canRequestPackageInstalls(),
                new String[]{"cmd appops set " + pkg + " REQUEST_INSTALL_PACKAGES allow"},
                false
            ));
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            items.add(new PrivilegeItem(
                "SCHEDULE_EXACT_ALARM",
                "Exact background sync & timers",
                () -> canScheduleExactAlarms(activity),
                new String[]{
                    "cmd appops set " + pkg + " SCHEDULE_EXACT_ALARM allow",
                    "cmd appops set " + pkg + " USE_EXACT_ALARM allow"
                },
                false
            ));
        }
        items.add(new PrivilegeItem(
            "BATTERY_UNRESTRICTED",
            "Exempt from background Doze / battery kills",
            () -> isIgnoringBatteryOpt(activity),
            new String[]{
                "dumpsys deviceidle whitelist +" + pkg,
                "am set-standby-bucket " + pkg + " active",
                "cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow",
                "cmd appops set " + pkg + " RUN_IN_BACKGROUND allow"
            },
            false
        ));
        items.add(new PrivilegeItem(
            "PHANTOM_KILLER_DISABLED",
            "Disable Android 12-17 phantom process killer",
            () -> {
                ContentResolver cr = activity.getContentResolver();
                String val = Settings.Global.getString(cr, "settings_enable_monitor_phantom_procs");
                return "false".equalsIgnoreCase(val) || "0".equals(val);
            },
            new String[]{
                "settings put global settings_enable_monitor_phantom_procs false",
                "settings put global max_phantom_processes 2147483647",
                "settings put global hidden_api_policy 1"
            },
            false
        ));
        if (Build.VERSION.SDK_INT >= 33) {
            items.add(new PrivilegeItem(
                "POST_NOTIFICATIONS",
                "Session, sync & X11 notifications",
                () -> checkPerm(activity, "android.permission.POST_NOTIFICATIONS"),
                new String[]{
                    "pm grant " + pkg + " android.permission.POST_NOTIFICATIONS",
                    "cmd appops set " + pkg + " POST_NOTIFICATION allow"
                },
                false
            ));
            items.add(new PrivilegeItem(
                "NEARBY_WIFI_DEVICES",
                "Local Wireless ADB & mDNS discovery",
                () -> checkPerm(activity, Manifest.permission.NEARBY_WIFI_DEVICES),
                new String[]{"pm grant " + pkg + " android.permission.NEARBY_WIFI_DEVICES"},
                false
            ));
        }
        items.add(new PrivilegeItem(
            "DEVICE_ADMIN_AUTHORITY",
            "Hardware & lock screen Device Admin authority",
            () -> isDeviceAdminActive(activity),
            new String[]{
                "cmd appops set " + pkg + " ACCESS_RESTRICTED_SETTINGS allow",
                "dpm set-active-admin " + pkg + "/com.termux.app.custom.StudioDeviceAdminReceiver"
            },
            true
        ));

        return items;
    }

    /**
     * Scans for missing privileges, bullet-point lists ONLY the ones not yet granted, and checks
     * them off live with a checkmark (\u2713) as they are granted during Self-Elevation.
     * Device Admin prompt ONLY triggers from Self-Elevate here.
     */
    public static void showAuthorityDashboardDialog(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        activity.runOnUiThread(() -> {
            float density = activity.getResources().getDisplayMetrics().density;
            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);

            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding((int) (22 * density), (int) (20 * density), (int) (22 * density), (int) (18 * density));

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF1B1E23);
            bg.setCornerRadius(28f * density);
            bg.setStroke((int) (1.2f * density), 0xFF2C323B);
            root.setBackground(bg);

            TextView title = new TextView(activity);
            title.setText("Native Authority & Privilege Dashboard");
            title.setTextSize(17f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextColor(palette.primary);
            root.addView(title);

            TextView summaryLine = new TextView(activity);
            summaryLine.setTextSize(12f);
            summaryLine.setTextColor(0xFF9AA4B2);
            summaryLine.setPadding(0, (int) (4 * density), 0, (int) (12 * density));
            root.addView(summaryLine);

            LinearLayout listContainer = new LinearLayout(activity);
            listContainer.setOrientation(LinearLayout.VERTICAL);

            final int maxScrollHeight = (int) (360 * density);
            ScrollView scroll = new ScrollView(activity) {
                @Override
                protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                    int boundedSpec = View.MeasureSpec.makeMeasureSpec(maxScrollHeight, View.MeasureSpec.AT_MOST);
                    super.onMeasure(widthMeasureSpec, boundedSpec);
                }
            };
            scroll.addView(listContainer);
            scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ));
            root.addView(scroll);

            List<PrivilegeItem> allItems = buildPrivilegeChecklist(activity);
            List<DashboardRow> missingRows = new ArrayList<>();

            int initialGranted = 0;
            for (PrivilegeItem item : allItems) {
                if (item.checker.isGranted()) {
                    initialGranted++;
                } else {
                    DashboardRow row = createBulletRow(activity, item, density);
                    missingRows.add(row);
                    listContainer.addView(row.markerView.getParent() instanceof View
                        ? (View) row.markerView.getParent() : row.markerView);
                }
            }

            if (missingRows.isEmpty()) {
                TextView allGood = new TextView(activity);
                allGood.setText("\u2713  All " + allItems.size() + " native privileges are granted.");
                allGood.setTextColor(palette.primary);
                allGood.setTextSize(14f);
                allGood.setTypeface(Typeface.DEFAULT_BOLD);
                allGood.setPadding(0, (int) (10 * density), 0, (int) (10 * density));
                listContainer.addView(allGood);
            }

            // Dedicated Device Admin elevation button (disappears once Device Admin is active)
            final Button adminBtn = createStyledButton(activity, "Self-Elevate to Admin", palette.primary, 0xFF121417, density);
            LinearLayout.LayoutParams adminBtnLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (40 * density)
            );
            adminBtnLp.setMargins(0, (int) (12 * density), 0, 0);
            root.addView(adminBtn, adminBtnLp);

            LinearLayout btnRow = new LinearLayout(activity);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(Gravity.END);
            btnRow.setPadding(0, (int) (10 * density), 0, 0);

            Button sysBtn = createStyledButton(activity, "App Info", 0xFF252A30, 0xFFECEFF1, density);
            Button elevateBtn = createStyledButton(activity, "Self-Elevate All", palette.primary, 0xFF121417, density);
            Button closeBtn = createStyledButton(activity, "Close", 0xFF252A30, 0xFFECEFF1, density);

            LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) (38 * density)
            );
            lpBtn.setMargins((int) (6 * density), 0, 0, 0);

            btnRow.addView(sysBtn, lpBtn);
            btnRow.addView(elevateBtn, lpBtn);
            btnRow.addView(closeBtn, lpBtn);
            root.addView(btnRow);

            Runnable refreshUi = () -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                int grantedCount = 0;
                for (PrivilegeItem item : allItems) {
                    if (item.checker.isGranted()) grantedCount++;
                }
                for (DashboardRow row : missingRows) {
                    boolean nowGranted = row.item.checker.isGranted();
                    if (nowGranted && !row.checkedOff) {
                        markRowCheckedOff(row, palette.primary);
                    }
                }
                boolean adminActive = isDeviceAdminActive(activity);
                adminBtn.setVisibility(adminActive ? View.GONE : View.VISIBLE);

                int remaining = allItems.size() - grantedCount;
                String bridge = StudioSystemBridge.isShizukuAvailable() ? "Shizuku Active" : "ADB / Local Mode";
                if (remaining == 0) {
                    summaryLine.setText("All " + allItems.size() + " privileges granted \u2713  \u00b7  " + bridge);
                } else {
                    summaryLine.setText(grantedCount + " / " + allItems.size() + " granted  \u00b7  "
                        + remaining + " missing  \u00b7  " + bridge);
                }
                root.requestLayout();
            };
            refreshUi.run();

            StudioFontHelper.applyGlobalFont(activity, root);

            MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
            builder.setView(root);
            AlertDialog dialog = builder.create();
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
            }
            sActiveDashboardRefresh = new WeakReference<>(refreshUi);
            dialog.setOnDismissListener(d -> {
                if (sActiveDashboardRefresh != null && sActiveDashboardRefresh.get() == refreshUi) {
                    sActiveDashboardRefresh = null;
                }
            });
            dialog.show();

            adminBtn.setOnClickListener(v -> requestOrToggleDeviceAdmin(activity));

            sysBtn.setOnClickListener(v -> {
                try {
                    Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    intent.setData(Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(intent);
                } catch (Throwable ignored) {}
            });

            elevateBtn.setOnClickListener(v -> {
                elevateBtn.setEnabled(false);
                elevateBtn.setAlpha(0.6f);
                summaryLine.setText("Elevating missing privileges via Shizuku & ADB\u2026");

                sExecutor.execute(() -> {
                    String pkg = activity.getPackageName();
                    // Unlock restricted settings first so sideloaded Device Admin / AppOps succeed
                    executeElevationCommandsSync(activity, new String[]{
                        "cmd appops set " + pkg + " ACCESS_RESTRICTED_SETTINGS allow"
                    });

                    boolean deviceAdminStillMissing = false;

                    // Elevate each missing privilege one-by-one and check it off live as it gets granted!
                    for (DashboardRow row : missingRows) {
                        if (row.item.checker.isGranted()) {
                            activity.runOnUiThread(refreshUi);
                            continue;
                        }
                        executeElevationCommandsSync(activity, row.item.elevationCmds);
                        try { Thread.sleep(120L); } catch (Throwable ignored) {}

                        if (row.item.isDeviceAdmin && !row.item.checker.isGranted()) {
                            deviceAdminStillMissing = true;
                        }
                        activity.runOnUiThread(refreshUi);
                    }

                    // Also ensure any remaining extra runtime/AppOps commands run
                    executeElevationCommandsSync(activity, buildElevationCommands(pkg, true));
                    StudioPrefsManager.notifyConfigChanged();

                    final boolean needDeviceAdminPrompt = deviceAdminStillMissing && !isDeviceAdminActive(activity);

                    activity.runOnUiThread(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        elevateBtn.setEnabled(true);
                        elevateBtn.setAlpha(1.0f);
                        refreshUi.run();

                        if (needDeviceAdminPrompt) {
                            // Device Admin activation popup triggers ONLY from Self-Elevate inside Native Authority Dashboard
                            requestOrToggleDeviceAdmin(activity);
                        } else {
                            Toast.makeText(activity, "Privilege elevation scan finished", Toast.LENGTH_SHORT).show();
                        }
                    });
                });
            });

            closeBtn.setOnClickListener(v -> dialog.dismiss());
        });
    }

    @NonNull
    private static DashboardRow createBulletRow(@NonNull Context context, @NonNull PrivilegeItem item, float density) {
        LinearLayout rowLayout = new LinearLayout(context);
        rowLayout.setOrientation(LinearLayout.HORIZONTAL);
        rowLayout.setGravity(Gravity.TOP);
        rowLayout.setPadding((int) (2 * density), (int) (7 * density), (int) (2 * density), (int) (7 * density));

        TextView marker = new TextView(context);
        marker.setText("\u2022");
        marker.setTextSize(16f);
        marker.setTypeface(Typeface.DEFAULT_BOLD);
        marker.setTextColor(0xFF9AA4B2);
        LinearLayout.LayoutParams markerLp = new LinearLayout.LayoutParams((int) (22 * density), ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLayout.addView(marker, markerLp);

        LinearLayout textCol = new LinearLayout(context);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        TextView name = new TextView(context);
        name.setText(item.label);
        name.setTextSize(12.5f);
        name.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        name.setTextColor(0xFFECEFF1);
        textCol.addView(name);

        TextView desc = new TextView(context);
        desc.setText(item.description);
        desc.setTextSize(11f);
        desc.setTextColor(0xFF9AA4B2);
        textCol.addView(desc);

        rowLayout.addView(textCol, colLp);
        return new DashboardRow(item, marker, name, desc);
    }

    private static void markRowCheckedOff(@NonNull DashboardRow row, int accentColor) {
        row.checkedOff = true;
        row.markerView.setText("\u2713");
        row.markerView.setTextColor(accentColor);
        row.titleView.setTextColor(accentColor);
        row.titleView.setPaintFlags(row.titleView.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        row.descView.setAlpha(0.6f);
    }

    private static Button createStyledButton(Context context, String label, int fillColor, int textColor, float density) {
        Button btn = new Button(context);
        btn.setText(label);
        btn.setTextColor(textColor);
        btn.setTextSize(12f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setAllCaps(false);
        btn.setPadding((int) (14 * density), 0, (int) (14 * density), 0);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fillColor);
        bg.setCornerRadius(20f * density);
        btn.setBackground(bg);
        return btn;
    }

    private static boolean checkPerm(@NonNull Context context, String perm) {
        return ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean hasUsageStatsAccess(@NonNull Context context) {
        if (checkPerm(context, Manifest.permission.PACKAGE_USAGE_STATS)) return true;
        try {
            AppOpsManager appOps = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
            if (appOps != null) {
                int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.getPackageName())
                    : appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.getPackageName());
                return mode == AppOpsManager.MODE_ALLOWED;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean canScheduleExactAlarms(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
            return am == null || am.canScheduleExactAlarms();
        }
        return true;
    }

    private static boolean isStorageManager(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return true;
    }

    private static boolean isIgnoringBatteryOpt(@NonNull Context context) {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return pm.isIgnoringBatteryOptimizations(context.getPackageName());
        }
        return true;
    }

    private static boolean isDeviceAdminActive(@NonNull Context context) {
        DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
        ComponentName comp = StudioDeviceAdminReceiver.getComponentName(context);
        return dpm != null && dpm.isAdminActive(comp);
    }
}
