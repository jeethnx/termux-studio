package com.termux.app.custom;

import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import androidx.core.app.RemoteInput;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

public final class WirelessAdbEngine {

    private static final String LOG_TAG = "WirelessAdbEngine";

    public enum State {
        IDLE,
        SCANNING_BEACONS,
        PAIRING_CODE_NEEDED,
        PAIRING,
        CONNECTING,
        CONNECTED,
        ERROR
    }

    public static final String ACTION_WIRELESS_ADB_PAIR = "com.termux.action.WIRELESS_ADB_PAIR";
    public static final String ACTION_WIRELESS_ADB_STATE_CHANGED = "com.termux.action.WIRELESS_ADB_STATE_CHANGED";
    public static final String KEY_PAIRING_CODE = "key_pairing_code";
    public static final String CHANNEL_ID = "wireless_adb_channel";
    public static final int NOTIF_ID = 20260212;

    public static final String SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp.";
    public static final String SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp.";

    private static volatile State sState = State.IDLE;
    private static NsdManager sNsdManager;
    private static NsdManager.DiscoveryListener sPairingDiscoveryListener;
    private static NsdManager.DiscoveryListener sConnectDiscoveryListener;

    private static volatile String sPairingHost;
    private static volatile int sPairingPort = -1;
    private static volatile String sConnectHost;
    private static volatile int sConnectPort = -1;

    private static volatile String sConnectedTarget = null;
    private static volatile String sLastErrorReason = "";
    private static volatile long sLastConnectedToastMs = 0L;

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static Runnable sDiscoveryTimeoutRunnable;

    private static final java.util.concurrent.ExecutorService sExecutor = Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.atomic.AtomicBoolean sIsResolvingPairing = new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final java.util.concurrent.atomic.AtomicBoolean sIsResolvingConnect = new java.util.concurrent.atomic.AtomicBoolean(false);

    private WirelessAdbEngine() {}

    public static State getState() {
        return sState;
    }

    @NonNull
    public static String getLastErrorReason() {
        return sLastErrorReason == null ? "" : sLastErrorReason;
    }

    @NonNull
    public static String getHumanStatus(@NonNull Context context) {
        boolean enabled = isToggleEnabled(context);
        boolean paired = isPaired(context);
        if (!enabled) return "Off";
        switch (sState) {
            case CONNECTED:
                return sConnectedTarget != null ? ("\u25cf Connected (" + sConnectedTarget + ")") : "\u25cf Connected";
            case CONNECTING:
                return "Connecting...";
            case PAIRING:
                return "Pairing...";
            case PAIRING_CODE_NEEDED:
                return "Waiting to pair (enter code in notification)";
            case SCANNING_BEACONS:
                return paired ? "Connecting (searching for Wireless Debugging)..." : "Waiting to pair...";
            case ERROR:
                return sLastErrorReason.isEmpty() ? "Can't connect" : ("Can't connect: " + sLastErrorReason);
            case IDLE:
            default:
                return paired ? "Ready" : "Waiting to pair";
        }
    }

    public static boolean isConnected(@NonNull Context context) {
        return sState == State.CONNECTED;
    }

    @Nullable
    public static String getConnectedTarget() {
        return sState == State.CONNECTED ? sConnectedTarget : null;
    }

    public static void notifyStateChanged(@NonNull Context context) {
        try {
            Context appContext = context.getApplicationContext();
            Intent intent = new Intent(ACTION_WIRELESS_ADB_STATE_CHANGED);
            intent.setPackage(appContext.getPackageName());
            appContext.sendBroadcast(intent);
            StudioPrefsManager.notifyConfigChanged();
        } catch (Throwable ignored) {}
    }

    public static boolean isPaired(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean("wireless_adb_is_paired", false);
    }

    public static void setPaired(@NonNull Context context, boolean paired) {
        StudioPrefsManager.getSharedPreferences(context).edit().putBoolean("wireless_adb_is_paired", paired).apply();
    }

    public static boolean isToggleEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context)
            .getBoolean("wireless_adb_toggle_enabled", isPaired(context));
    }

    public static void setToggleEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit().putBoolean("wireless_adb_toggle_enabled", enabled).apply();
    }

    private static void cancelDiscoveryTimeout() {
        if (sDiscoveryTimeoutRunnable != null) {
            sMainHandler.removeCallbacks(sDiscoveryTimeoutRunnable);
            sDiscoveryTimeoutRunnable = null;
        }
    }

    private static void scheduleDiscoveryTimeout(@NonNull Context context) {
        cancelDiscoveryTimeout();
        Context appContext = context.getApplicationContext();
        sDiscoveryTimeoutRunnable = () -> {
            if (!isToggleEnabled(appContext)) return;
            if (sState == State.SCANNING_BEACONS || sState == State.CONNECTING) {
                boolean paired = isPaired(appContext);
                boolean wirelessOn = SystemTelemetryHelper.isWirelessDebuggingEnabled(appContext);
                if (!SystemTelemetryHelper.isWifiActive(appContext)) {
                    sLastErrorReason = "Wi-Fi is off";
                } else if (!wirelessOn) {
                    sLastErrorReason = "Wireless debugging is off (hold ADB icon to open)";
                } else if (!paired) {
                    sLastErrorReason = "Not paired yet (hold ADB icon to pair)";
                } else {
                    sLastErrorReason = "No Wireless Debugging beacon found";
                }
                sState = State.ERROR;
                notifyStateChanged(appContext);
                Toast.makeText(appContext, "Wireless ADB: Can't connect — " + sLastErrorReason, Toast.LENGTH_LONG).show();
            }
        };
        sMainHandler.postDelayed(sDiscoveryTimeoutRunnable, 14_000L);
    }

    public static void disconnect(@NonNull Context context) {
        cancelDiscoveryTimeout();
        sState = State.IDLE;
        sLastErrorReason = "";
        String prevTarget = sConnectedTarget;
        sConnectedTarget = null;
        stopNsdDiscovery();
        cancelNotification(context);
        writeTargetPort(context, "");
        if (prevTarget != null && !prevTarget.isEmpty()) {
            sExecutor.execute(() -> {
                try {
                    String cmd = "unset LD_PRELOAD; \"" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" disconnect " + prevTarget;
                    ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
                    pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
                    pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                    pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
                    pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
                    Process p = pb.start();
                    waitForTimeout(p, 5);
                } catch (Throwable ignored) {}
            });
        }
        notifyStateChanged(context);
    }

    /** Short-press handler for the HUD ADB button: toggles Wireless ADB ON/OFF and reports live status. */
    public static void toggleFromHud(@NonNull Activity activity) {
        if (isToggleEnabled(activity)) {
            setToggleEnabled(activity, false);
            disconnect(activity);
            Toast.makeText(activity, "Wireless ADB: Off", Toast.LENGTH_SHORT).show();
            return;
        }
        enableAndConnect(activity, true);
    }

    /** Enables Wireless ADB auto-connect and reports exact current state via Toast. */
    public static void enableAndConnect(@NonNull Context context, boolean showToast) {
        Context appContext = context.getApplicationContext();
        setToggleEnabled(appContext, true);
        sLastErrorReason = "";

        if (!SystemTelemetryHelper.isWifiActive(appContext)) {
            sState = State.ERROR;
            sLastErrorReason = "Wi-Fi is off";
            notifyStateChanged(appContext);
            if (showToast) {
                Toast.makeText(appContext, "Wireless ADB: Can't connect — Wi-Fi is off", Toast.LENGTH_LONG).show();
            }
            return;
        }

        // Zero-tap auto-enable Wireless Debugging if WRITE_SECURE_SETTINGS is granted
        try {
            if (StudioSystemBridge.hasSecureSettingsPrivilege(appContext)) {
                int enabled = Settings.Global.getInt(appContext.getContentResolver(), "adb_wifi_enabled", 0);
                if (enabled == 0) {
                    Settings.Global.putInt(appContext.getContentResolver(), "adb_wifi_enabled", 1);
                    Logger.logInfo(LOG_TAG, "Zero-tap enabled Wireless Debugging (adb_wifi_enabled = 1)");
                }
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to toggle adb_wifi_enabled: " + t.getMessage());
        }

        if (sState == State.CONNECTED) {
            notifyStateChanged(appContext);
            if (showToast) {
                Toast.makeText(appContext, "Wireless ADB: Connected"
                    + (sConnectedTarget != null ? " (" + sConnectedTarget + ")" : ""), Toast.LENGTH_SHORT).show();
            }
            return;
        }

        boolean paired = isPaired(appContext);
        boolean wirelessOn = SystemTelemetryHelper.isWirelessDebuggingEnabled(appContext);
        sState = paired && wirelessOn ? State.CONNECTING : State.SCANNING_BEACONS;

        ensureNotificationChannel(appContext);
        startNsdDiscovery(appContext);
        scheduleDiscoveryTimeout(appContext);
        notifyStateChanged(appContext);

        if (showToast) {
            String msg;
            if (!paired) {
                msg = "Wireless ADB: Waiting to pair (hold ADB icon for Wireless Debugging)";
            } else if (!wirelessOn) {
                msg = "Wireless ADB: Waiting for Wireless Debugging (hold ADB icon to open)";
            } else {
                msg = "Wireless ADB: Connecting...";
            }
            Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show();
        }
    }

    /** Long-press handler for the HUD ADB button: opens Wireless Debugging settings & listens for pairing/connect beacons. */
    public static synchronized void openWirelessDebuggingSettings(@NonNull Activity activity) {
        setToggleEnabled(activity, true);
        sLastErrorReason = "";
        sState = State.SCANNING_BEACONS;
        android.util.Log.d(LOG_TAG, "LAUNCHER_TRIGGERED");
        ensureNotificationChannel(activity);
        startNsdDiscovery(activity);
        notifyStateChanged(activity);

        try {
            // 1. Try OEM direct Wireless Debugging action if exported.
            Intent direct = new Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS");
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (direct.resolveActivity(activity.getPackageManager()) != null) {
                activity.startActivity(direct);
                Toast.makeText(activity, "Wireless ADB: Waiting to pair — enable Wireless debugging or tap Pair with code", Toast.LENGTH_LONG).show();
                return;
            }
        } catch (Throwable ignored) {}

        // 2. Try Android's Wireless Debugging Quick Settings tile preference gateway (opens the exact
        //    Wireless debugging sub-page directly on Samsung One UI / Android 14-17 & AOSP).
        String[] tileClasses = new String[]{
            "com.android.settings.development.qstile.AdbWirelessDebuggingDevelopmentTile",
            "com.android.settings.development.qstile.DevelopmentTiles$WirelessDebugging"
        };
        for (String tileClass : tileClasses) {
            try {
                android.content.ComponentName cn = new android.content.ComponentName("com.android.settings", tileClass);
                try {
                    activity.getPackageManager().getServiceInfo(cn, 0);
                } catch (Throwable notFound) {
                    continue;
                }
                Intent tileIntent = new Intent(android.service.quicksettings.TileService.ACTION_QS_TILE_PREFERENCES);
                tileIntent.setPackage("com.android.settings");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    tileIntent.putExtra(Intent.EXTRA_COMPONENT_NAME, cn);
                }
                tileIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                activity.startActivity(tileIntent);
                Toast.makeText(activity, "Wireless ADB: Waiting to pair — tap Pair device with pairing code", Toast.LENGTH_LONG).show();
                return;
            } catch (Throwable ignored) {}
        }

        try {
            // 3. Open Developer Options scrolled directly to & highlighting Wireless debugging.
            //    Note: Do NOT gate on Settings.Global.DEVELOPMENT_SETTINGS_ENABLED because Android 17
            //    returns 0 to unprivileged callers even when Developer Options is enabled.
            Intent devIntent = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
            devIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            devIntent.putExtra(":settings:fragment_args_key", "toggle_adb_wireless");
            Bundle showArgs = new Bundle();
            showArgs.putString(":settings:fragment_args_key", "toggle_adb_wireless");
            devIntent.putExtra(":settings:show_fragment_args", showArgs);
            activity.startActivity(devIntent);
            Toast.makeText(activity, "Wireless ADB: Tap Wireless debugging to pair or connect", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            try {
                Intent fallback = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(fallback);
            } catch (Throwable t2) {
                Logger.logWarn(LOG_TAG, "Failed to launch Developer Settings: " + t2.getMessage());
                Toast.makeText(activity, "Could not open Wireless Debugging settings", Toast.LENGTH_SHORT).show();
            }
        }
    }

    public static void onButtonClicked(@NonNull Activity activity) {
        toggleFromHud(activity);
    }

    public static void onButtonLongClicked(@NonNull Activity activity) {
        setPaired(activity, false);
        openWirelessDebuggingSettings(activity);
    }

    public static synchronized void startPairingFlow(@NonNull Activity activity) {
        openWirelessDebuggingSettings(activity);
    }

    public static synchronized void autoConnectIfPossible(@NonNull Context context) {
        if (!isToggleEnabled(context)) return;
        if (sState == State.CONNECTED) {
            Logger.logInfo(LOG_TAG, "Wireless ADB is already connected. Skipping autoConnect.");
            return;
        }
        enableAndConnect(context, false);
    }

    /**
     * Keeps Wireless ADB state synchronized with live Wi-Fi &amp; system Wireless Debugging toggles
     * so stale CONNECTED/ERROR states clear immediately and auto-reconnect kicks in cleanly.
     */
    public static synchronized void onEnvironmentChanged(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        boolean wifiOn = SystemTelemetryHelper.isWifiActive(appContext);
        boolean wirelessSettingOn = SystemTelemetryHelper.isWirelessDebuggingEnabled(appContext);
        if (!wifiOn || !wirelessSettingOn) {
            if (sState == State.CONNECTED || sState == State.CONNECTING || sState == State.SCANNING_BEACONS) {
                cancelDiscoveryTimeout();
                stopNsdDiscovery();
                sConnectedTarget = null;
                sLastErrorReason = !wifiOn ? "Wi-Fi is off" : "Wireless debugging is off";
                sState = State.IDLE;
                notifyStateChanged(appContext);
            }
            return;
        }
        if (isToggleEnabled(appContext) && (sState == State.IDLE || sState == State.ERROR)) {
            enableAndConnect(appContext, false);
        }
    }

    private static synchronized void startNsdDiscovery(@NonNull Context context) {
        final Context appContext = context.getApplicationContext();
        if (sNsdManager == null) {
            sNsdManager = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
        }
        if (sNsdManager == null) return;

        stopNsdDiscovery();

        sPairingDiscoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Logger.logWarn(LOG_TAG, "Pairing discovery start failed: " + errorCode);
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

            @Override
            public void onDiscoveryStarted(String serviceType) {
                Logger.logInfo(LOG_TAG, "Pairing beacon discovery started");
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (SERVICE_TYPE_PAIRING.contains(serviceInfo.getServiceType())) {
                    resolveService(appContext, serviceInfo, true);
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };

        sConnectDiscoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Logger.logWarn(LOG_TAG, "Connect discovery start failed: " + errorCode);
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

            @Override
            public void onDiscoveryStarted(String serviceType) {
                Logger.logInfo(LOG_TAG, "Connect beacon discovery started");
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (SERVICE_TYPE_CONNECT.contains(serviceInfo.getServiceType())) {
                    resolveService(appContext, serviceInfo, false);
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };

        try {
            sNsdManager.discoverServices(SERVICE_TYPE_PAIRING, NsdManager.PROTOCOL_DNS_SD, sPairingDiscoveryListener);
            sNsdManager.discoverServices(SERVICE_TYPE_CONNECT, NsdManager.PROTOCOL_DNS_SD, sConnectDiscoveryListener);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed starting NSD service discovery: " + t.getMessage());
        }
    }

    private static void stopNsdDiscovery() {
        if (sNsdManager == null) return;
        try {
            if (sPairingDiscoveryListener != null) {
                sNsdManager.stopServiceDiscovery(sPairingDiscoveryListener);
                sPairingDiscoveryListener = null;
            }
        } catch (Throwable ignored) {}
        try {
            if (sConnectDiscoveryListener != null) {
                sNsdManager.stopServiceDiscovery(sConnectDiscoveryListener);
                sConnectDiscoveryListener = null;
            }
        } catch (Throwable ignored) {}
    }

    private static void handleResolvedEndpoint(@NonNull Context appContext,
                                               @NonNull String host,
                                               int port,
                                               boolean isPairing) {
        if (host.contains(":") || host.startsWith("fe80") || port <= 0) return;
        Logger.logInfo(LOG_TAG, "Resolved " + (isPairing ? "Pairing" : "Connect") + " service: " + host + ":" + port);

        if (isPairing) {
            cancelDiscoveryTimeout();
            sPairingHost = host;
            sPairingPort = port;
            savePairingInfo(appContext, host, port);
            sState = State.PAIRING_CODE_NEEDED;
            android.util.Log.d(LOG_TAG, "NSD_PAIRING_FOUND: " + host + ":" + port);
            notifyStateChanged(appContext);
            postPairingNotification(appContext, host, port);
        } else {
            String target = host + ":" + port;
            if (sState == State.CONNECTED && target.equals(sConnectedTarget)) return;
            cancelDiscoveryTimeout();
            sConnectHost = host;
            sConnectPort = port;
            connectAdbAsync(appContext, host, port);
        }
    }

    @Nullable
    private static String pickIpv4Address(@NonNull NsdServiceInfo resolvedInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                for (java.net.InetAddress addr : resolvedInfo.getHostAddresses()) {
                    if (addr instanceof java.net.Inet4Address) {
                        String ip = addr.getHostAddress();
                        if (ip != null && !ip.isEmpty()) return ip;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (resolvedInfo.getHost() != null) {
            String ip = resolvedInfo.getHost().getHostAddress();
            if (ip != null && !ip.contains(":") && !ip.startsWith("fe80")) return ip;
        }
        return null;
    }

    private static void resolveService(@NonNull Context context, @NonNull NsdServiceInfo serviceInfo, boolean isPairing) {
        final Context appContext = context.getApplicationContext();
        if (sState == State.CONNECTED) { stopNsdDiscovery(); cancelNotification(appContext); return; }
        if (sNsdManager == null) return;
        final java.util.concurrent.atomic.AtomicBoolean flag = isPairing ? sIsResolvingPairing : sIsResolvingConnect;
        if (!flag.compareAndSet(false, true)) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                final NsdManager.ServiceInfoCallback[] holder = new NsdManager.ServiceInfoCallback[1];
                holder[0] = new NsdManager.ServiceInfoCallback() {
                    @Override
                    public void onServiceInfoCallbackRegistrationFailed(int errorCode) {
                        flag.set(false);
                        Logger.logWarn(LOG_TAG, "ServiceInfoCallback registration failed: " + errorCode);
                    }

                    @Override
                    public void onServiceUpdated(@NonNull NsdServiceInfo updated) {
                        String ipv4 = pickIpv4Address(updated);
                        if (ipv4 != null && updated.getPort() > 0) {
                            try { sNsdManager.unregisterServiceInfoCallback(this); } catch (Throwable ignored) {}
                            flag.set(false);
                            handleResolvedEndpoint(appContext, ipv4, updated.getPort(), isPairing);
                        }
                    }

                    @Override
                    public void onServiceLost() {
                        try { sNsdManager.unregisterServiceInfoCallback(this); } catch (Throwable ignored) {}
                        flag.set(false);
                    }

                    @Override
                    public void onServiceInfoCallbackUnregistered() {
                        flag.set(false);
                    }
                };
                sNsdManager.registerServiceInfoCallback(serviceInfo, sExecutor, holder[0]);
                return;
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "registerServiceInfoCallback fallback: " + t.getMessage());
                // Fall through to legacy resolveService below
            }
        }

        try {
            sNsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    flag.set(false);
                    Logger.logWarn(LOG_TAG, "Resolve failed for " + serviceInfo.getServiceName() + ": " + errorCode);
                }

                @Override
                public void onServiceResolved(NsdServiceInfo resolvedInfo) {
                    flag.set(false);
                    String ipv4 = pickIpv4Address(resolvedInfo);
                    if (ipv4 != null && resolvedInfo.getPort() > 0) {
                        handleResolvedEndpoint(appContext, ipv4, resolvedInfo.getPort(), isPairing);
                    }
                }
            });
        } catch (Throwable t) {
            flag.set(false);
            Logger.logWarn(LOG_TAG, "Error initiating resolveService: " + t.getMessage());
        }
    }

    private static void savePairingInfo(@NonNull Context context, String host, int port) {
        try {
            StudioPrefsManager.getSharedPreferences(context).edit()
                .putString("wireless_adb_pairing_host", host)
                .putInt("wireless_adb_pairing_port", port)
                .apply();
        } catch (Throwable ignored) {}
    }

    private static void postPairingNotification(@NonNull Context context, String host, int port) {
        if (sState == State.CONNECTED) { stopNsdDiscovery(); cancelNotification(context); return; }
        Intent pairIntent = new Intent(context, PairingReceiver.class);
        pairIntent.setAction(ACTION_WIRELESS_ADB_PAIR);
        pairIntent.setPackage(context.getPackageName());

        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE : PendingIntent.FLAG_UPDATE_CURRENT;

        PendingIntent pairPendingIntent = PendingIntent.getBroadcast(context, 0, pairIntent, flags);

        RemoteInput remoteInput = new RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel("Enter 6-digit code")
            .build();

        NotificationCompat.Action action = new NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Enter Pairing Code",
            pairPendingIntent)
            .addRemoteInput(remoteInput)
            .build();

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_status_server)
            .setContentTitle("Wireless ADB Pairing Beacon Found!")
            .setContentText("Tap reply or type 6-digit code to pair with " + host + ":" + port)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setOnlyAlertOnce(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .addAction(action);

        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, builder.build());
            android.util.Log.d(LOG_TAG, "NOTIFICATION_POSTED for " + host + ":" + port);
        }
    }

    /** Ensures {@code $PREFIX/bin/adb} exists (with a generous 90s install window if first-run). */
    private static boolean ensureAdbBinaryInstalled() {
        File adbBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb");
        if (adbBin.canExecute()) return true;
        try {
            String installCmd = "DEBIAN_FRONTEND=noninteractive \"" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH
                + "/apt-get\" update -y && DEBIAN_FRONTEND=noninteractive \"" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH
                + "/apt-get\" install -y android-tools";
            ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", installCmd);
            configureTermuxProcessEnv(pb);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try { p.getOutputStream().close(); } catch (Throwable ignored) {}
            readStream(p.getInputStream());
            waitForTimeout(p, 90);
            return adbBin.canExecute();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "ensureAdbBinaryInstalled failed: " + t.getMessage());
            return false;
        }
    }

    private static void configureTermuxProcessEnv(@NonNull ProcessBuilder pb) {
        pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
        pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
        pb.environment().put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
        pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_LIB_PREFIX_DIR_PATH);
        pb.environment().put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":" + System.getenv("PATH"));
    }

    public static void submitPairingCode(@NonNull Context context, @NonNull String code) {
        final Context appContext = context.getApplicationContext();
        if (sPairingHost == null || sPairingPort <= 0) {
            sPairingHost = StudioPrefsManager.getSharedPreferences(appContext).getString("wireless_adb_pairing_host", null);
            sPairingPort = StudioPrefsManager.getSharedPreferences(appContext).getInt("wireless_adb_pairing_port", -1);
        }
        if (sPairingHost == null || sPairingPort <= 0) {
            sMainHandler.post(() -> Toast.makeText(appContext,
                "Pairing beacon lost. Re-open Wireless Debugging pair screen.", Toast.LENGTH_SHORT).show());
            return;
        }

        sState = State.PAIRING;
        final String host = sPairingHost;
        final int port = sPairingPort;
        cancelNotification(appContext);
        notifyStateChanged(appContext);
        notifySuccess(appContext, "Pairing with " + host + ":" + port + "...");

        sExecutor.execute(() -> {
            try {
                if (!ensureAdbBinaryInstalled()) {
                    notifyError(appContext, "Failed installing android-tools (adb)");
                    return;
                }
                android.util.Log.d(LOG_TAG, "PAIR_START: " + host + ":" + port);
                String cmd = "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\""
                    + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "\"; \""
                    + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" pair " + host + ":" + port + " " + code.trim();
                ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
                configureTermuxProcessEnv(pb);
                pb.redirectErrorStream(true);
                Process proc = pb.start();
                try { proc.getOutputStream().close(); } catch (Throwable ignored) {}
                String out = readStream(proc.getInputStream());
                boolean done = waitForTimeout(proc, 18);
                int exitCode = done ? proc.exitValue() : -1;
                boolean success = done && (exitCode == 0 || out.contains("Successfully paired"));
                android.util.Log.d(LOG_TAG, "PAIR_RESULT: success=" + success + " detail=" + out.trim());

                if (success) {
                    setPaired(appContext, true);
                    setToggleEnabled(appContext, true);
                    notifySuccess(appContext, "Successfully paired with Wireless ADB!");
                    if (sConnectHost != null && sConnectPort > 0) {
                        connectAdbAsync(appContext, sConnectHost, sConnectPort);
                    } else {
                        startNsdDiscovery(appContext);
                    }
                } else {
                    notifyError(appContext, out.trim().isEmpty() ? "Pairing failed" : out.trim());
                }
            } catch (Throwable t) {
                android.util.Log.e(LOG_TAG, "Pairing error", t);
                notifyError(appContext, "Pairing error: " + t.getMessage());
            } finally {
                cancelNotification(appContext);
            }
        });
    }

    private static void connectAdbAsync(@NonNull Context context, String host, int port) {
        final Context appContext = context.getApplicationContext();
        final String target = host + ":" + port;
        if (sState == State.CONNECTED && target.equals(sConnectedTarget)) return;
        final State prevState = sState;
        sState = State.CONNECTING;
        notifyStateChanged(appContext);
        sExecutor.execute(() -> {
            try {
                if (!ensureAdbBinaryInstalled()) {
                    sLastErrorReason = "android-tools (adb) not installed";
                    sState = State.ERROR;
                    notifyStateChanged(appContext);
                    notifyError(appContext, "Wireless ADB: " + sLastErrorReason);
                    return;
                }
                android.util.Log.d(LOG_TAG, "CONNECT_START: " + host + ":" + port);
                String cmd = "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\""
                    + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "\"; \""
                    + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" connect " + host + ":" + port;
                ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
                configureTermuxProcessEnv(pb);
                pb.redirectErrorStream(true);
                Process proc = pb.start();
                try { proc.getOutputStream().close(); } catch (Throwable ignored) {}
                String out = readStream(proc.getInputStream());
                boolean done = waitForTimeout(proc, 18);
                String lowerOut = out.toLowerCase(java.util.Locale.ROOT);
                boolean success = done && (lowerOut.contains("connected to ") || lowerOut.contains("already connected to ")) && !lowerOut.contains("failed to connect") && !lowerOut.contains("cannot connect") && !lowerOut.contains("refused");
                android.util.Log.d(LOG_TAG, "CONNECT_RESULT: success=" + success + " detail=" + out.trim());

                if (success) {
                    cancelDiscoveryTimeout();
                    sState = State.CONNECTED;
                    sLastErrorReason = "";
                    stopNsdDiscovery();
                    cancelNotification(appContext);
                    setPaired(appContext, true);
                    sConnectedTarget = target;
                    writeTargetPort(appContext, target);
                    long now = System.currentTimeMillis();
                    if (prevState != State.CONNECTED && (now - sLastConnectedToastMs) > 10_000L) {
                        sLastConnectedToastMs = now;
                        notifySuccess(appContext, "Wireless ADB: Connected (" + target + ")");
                    }
                    notifyStateChanged(appContext);
                    com.termux.app.custom.StudioNativeAuthority.selfElevateAllPrivileges(appContext);

                    // Auto-grant WRITE_SECURE_SETTINGS on connect
                    try {
                        ProcessBuilder grantPb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "\"; \"" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" -s " + target + " shell pm grant " + appContext.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS");
                        configureTermuxProcessEnv(grantPb);
                        Process grantProc = grantPb.start();
                        try { grantProc.getOutputStream().close(); } catch (Throwable ignored) {}
                        waitForTimeout(grantProc, 10);
                        StudioPrefsManager.notifyConfigChanged();
                    } catch (Throwable ignored) {}
                } else {
                    String detail = out.trim();
                    if (!done) detail = "connection timed out";
                    else if (detail.isEmpty()) detail = "connection refused (re-pair if needed)";
                    else if (detail.length() > 100) detail = detail.substring(0, 100);
                    sLastErrorReason = detail;
                    sState = State.ERROR;
                    StudioErrorLogManager.getInstance(appContext).record(
                        StudioErrorLogManager.Severity.MEDIUM, "adb", "Wireless ADB failed: " + detail);
                    notifyStateChanged(appContext);
                    notifyError(appContext, "Wireless ADB: Can't connect — " + detail);
                }
            } catch (Throwable t) {
                sLastErrorReason = t.getMessage() != null ? t.getMessage() : "unexpected error";
                sState = State.ERROR;
                notifyStateChanged(appContext);
                notifyError(appContext, "Wireless ADB: Can't connect — " + sLastErrorReason);
            } finally {
                cancelNotification(appContext);
            }
        });
    }

    private static void writeTargetPort(@NonNull Context context, String target) {
        try {
            File portFile = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/tmp/.wireless_adb_target");
            File parent = portFile.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(portFile)) {
                fos.write((target + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    private static void ensureNotificationChannel(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Wireless ADB Auto-Pair",
                NotificationManager.IMPORTANCE_HIGH
            );
            channel.setDescription("Notifications for Wireless ADB Pairing and Auto-Connect");
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private static void notifySuccess(@NonNull Context context, String msg) {
        Context appContext = context.getApplicationContext();
        sMainHandler.post(() -> Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show());
    }

    private static void notifyError(@NonNull Context context, String msg) {
        sState = State.ERROR;
        Context appContext = context.getApplicationContext();
        sMainHandler.post(() -> Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show());
    }

    public static void cancelNotification(@NonNull Context context) {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable ignored) {}
    }

    private static boolean waitForTimeout(Process proc, long timeoutSec) {
        long start = System.currentTimeMillis();
        long limit = timeoutSec * 1000L;
        while (System.currentTimeMillis() - start < limit) {
            try {
                proc.exitValue();
                return true;
            } catch (IllegalThreadStateException e) {
                try { Thread.sleep(200); } catch (InterruptedException ignored) {}
            }
        }
        try { proc.destroy(); } catch (Throwable ignored) {}
        return false;
    }

    private static String readStream(InputStream in) {
        try (java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) != -1) { out.write(buf, 0, n); }
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (Throwable t) {
            return "";
        }
    }

    public static class PairingReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_WIRELESS_ADB_PAIR.equals(intent.getAction())) return;
            CharSequence code = null;
            Bundle results = RemoteInput.getResultsFromIntent(intent);
            if (results != null) code = results.getCharSequence(KEY_PAIRING_CODE);
            if (code == null || code.length() == 0) code = intent.getStringExtra(KEY_PAIRING_CODE);
            if (code != null && code.length() > 0) {
                String cleanCode = code.toString().replaceAll("[^0-9]", "");
                if (cleanCode.isEmpty()) {
                    Toast.makeText(context, "No 6-digit PIN received from notification", Toast.LENGTH_SHORT).show();
                    return;
                }
                android.util.Log.d(LOG_TAG, "PIN_RECEIVED: " + cleanCode);
                cancelNotification(context);
                final PendingResult pendingResult = goAsync();
                sExecutor.execute(() -> {
                    android.os.PowerManager pm = (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
                    android.os.PowerManager.WakeLock wakeLock = pm != null ? pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Termux:WirelessAdbPair") : null;
                    if (wakeLock != null) wakeLock.acquire(15000);
                    try {
                        submitPairingCode(context, cleanCode);
                    } finally {
                        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
                        pendingResult.finish();
                    }
                });
            }
        }
    }
}
