package com.termux.app.custom;

import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Seamless Wireless ADB pairing and auto-reconnect engine.
 * <p>
 * Combines four parallel discovery mechanisms so Wireless Debugging beacons are detected reliably
 * across Android 11-17 and OEM Wi-Fi stacks (including Samsung One UI and active VPNs):
 * <ol>
 *   <li>Live {@code adb devices} check + {@code service.adb.tls.port} / cached port loopback probe.</li>
 *   <li>Pure-Java RFC 6762 mDNS multicast socket listener + active PTR query ({@code 224.0.0.251:5353})
 *       with zero dependency on Android NSD or external binaries.</li>
 *   <li>Android {@link NsdManager} bound explicitly to the Wi-Fi {@link Network} (API 33+) with a
 *       held {@link WifiManager.MulticastLock}, normalized service-type matching, all-interface local
 *       IPv4 matching, and tracked API 34+ {@code ServiceInfoCallback} + legacy fallback.</li>
 *   <li>Active {@code adb mdns services} + {@code adb devices} polling ({@code ADB_MDNS_OPENSCREEN=1},
 *       {@code ADB_MDNS_AUTO_CONNECT=adb-tls-connect}) using non-deadlocking bounded process runners.</li>
 * </ol>
 */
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

    public static final String SERVICE_TYPE_PAIRING_BASE = "_adb-tls-pairing._tcp";
    public static final String SERVICE_TYPE_CONNECT_BASE = "_adb-tls-connect._tcp";
    public static final String SERVICE_TYPE_PAIRING = SERVICE_TYPE_PAIRING_BASE + ".";
    public static final String SERVICE_TYPE_CONNECT = SERVICE_TYPE_CONNECT_BASE + ".";

    private static final String MDNS_GROUP_IPV4 = "224.0.0.251";
    private static final int MDNS_PORT = 5353;

    private static final String PREF_IS_PAIRED = "wireless_adb_is_paired";
    private static final String PREF_TOGGLE_ENABLED = "wireless_adb_toggle_enabled";
    private static final String PREF_LAST_CONNECT_HOST = "wireless_adb_last_connect_host";
    private static final String PREF_LAST_CONNECT_PORT = "wireless_adb_last_connect_port";

    private static volatile State sState = State.IDLE;
    private static NsdManager sNsdManager;
    private static NsdManager.DiscoveryListener sPairingDiscoveryListener;
    private static NsdManager.DiscoveryListener sConnectDiscoveryListener;
    private static WifiManager.MulticastLock sMulticastLock;
    private static volatile MulticastSocket sActiveMdnsSocket;

    private static final Object sCallbackLock = new Object();
    private static final List<Object> sActiveServiceCallbacks = new ArrayList<>();
    private static final Set<String> sResolvingServices = Collections.synchronizedSet(new HashSet<>());
    private static final AtomicInteger sDiscoveryGeneration = new AtomicInteger(0);
    private static final AtomicBoolean sConnectInFlight = new AtomicBoolean(false);
    private static final AtomicBoolean sLivenessCheckInFlight = new AtomicBoolean(false);

    private static volatile String sPairingHost;
    private static volatile int sPairingPort = -1;
    private static volatile String sConnectHost;
    private static volatile int sConnectPort = -1;

    private static volatile String sConnectedTarget = null;
    private static volatile String sLastErrorReason = "";
    private static volatile long sLastConnectedToastMs = 0L;
    private static volatile long sLastDiscoveryStartMs = 0L;
    private static volatile boolean sInteractiveSession = false;

    private static volatile Handler sMainHandler;
    private static Runnable sDiscoveryTimeoutRunnable;

    private static final ExecutorService sAdbExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "WirelessAdb-exec");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService sProbeExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "WirelessAdb-probe");
        t.setDaemon(true);
        return t;
    });

    private static Handler mainHandler() {
        Handler h = sMainHandler;
        if (h == null) {
            synchronized (WirelessAdbEngine.class) {
                h = sMainHandler;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    sMainHandler = h;
                }
            }
        }
        return h;
    }

    /** Parsed endpoint from {@code adb mdns services}, direct mDNS UDP packet, or NSD. */
    public static final class DiscoveredEndpoint {
        @NonNull public final String host;
        public final int port;
        public final boolean isPairing;

        public DiscoveredEndpoint(@NonNull String host, int port, boolean isPairing) {
            this.host = host;
            this.port = port;
            this.isPairing = isPairing;
        }
    }

    /** Bounded result from running a subprocess without ever deadlocking on inherited daemon FDs. */
    private static final class ProcessResult {
        final boolean finished;
        final int exitCode;
        @NonNull final String output;

        ProcessResult(boolean finished, int exitCode, @NonNull String output) {
            this.finished = finished;
            this.exitCode = exitCode;
            this.output = output;
        }
    }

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
        boolean paired = isLikelyPaired(context);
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
                return paired ? "Reconnecting (searching for Wireless Debugging)..." : "Searching for Wireless Debugging...";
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

    /** True if {@code ~/.android/adbkey} already exists on disk from a prior pairing/ADB run. */
    public static boolean hasExistingAdbKeys() {
        try {
            File key = new File(TermuxConstants.TERMUX_HOME_DIR_PATH + "/.android/adbkey");
            return key.isFile() && key.length() > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isPaired(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_IS_PAIRED, false);
    }

    /** True if previously paired in prefs OR existing ADB keypair is present on disk. */
    public static boolean isLikelyPaired(@NonNull Context context) {
        return isPaired(context) || hasExistingAdbKeys();
    }

    public static void setPaired(@NonNull Context context, boolean paired) {
        StudioPrefsManager.getSharedPreferences(context).edit().putBoolean(PREF_IS_PAIRED, paired).apply();
    }

    /**
     * True if Wireless ADB auto-connect is enabled.
     * Defaults to {@code true} whenever the device is already paired or has existing ADB keys,
     * and only returns {@code false} when explicitly toggled OFF by the user or never paired yet.
     */
    public static boolean isToggleEnabled(@NonNull Context context) {
        android.content.SharedPreferences prefs = StudioPrefsManager.getSharedPreferences(context);
        if (prefs.contains(PREF_TOGGLE_ENABLED)) {
            return prefs.getBoolean(PREF_TOGGLE_ENABLED, false);
        }
        return isLikelyPaired(context);
    }

    /** True ONLY if the user explicitly switched the Wireless ADB toggle OFF. */
    private static boolean isExplicitlyDisabled(@NonNull Context context) {
        android.content.SharedPreferences prefs = StudioPrefsManager.getSharedPreferences(context);
        return prefs.contains(PREF_TOGGLE_ENABLED) && !prefs.getBoolean(PREF_TOGGLE_ENABLED, true);
    }

    public static void setToggleEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit().putBoolean(PREF_TOGGLE_ENABLED, enabled).apply();
    }

    private static void saveLastConnectTarget(@NonNull Context context, @NonNull String host, int port) {
        try {
            StudioPrefsManager.getSharedPreferences(context).edit()
                .putString(PREF_LAST_CONNECT_HOST, host)
                .putInt(PREF_LAST_CONNECT_PORT, port)
                .apply();
        } catch (Throwable ignored) {}
    }

    private static void cancelDiscoveryTimeout() {
        if (sDiscoveryTimeoutRunnable != null) {
            mainHandler().removeCallbacks(sDiscoveryTimeoutRunnable);
            sDiscoveryTimeoutRunnable = null;
        }
    }

    private static void scheduleDiscoveryTimeout(@NonNull Context context, final boolean showToast) {
        cancelDiscoveryTimeout();
        Context appContext = context.getApplicationContext();
        sDiscoveryTimeoutRunnable = () -> {
            if (!isToggleEnabled(appContext)) return;
            if (sState == State.SCANNING_BEACONS || sState == State.CONNECTING) {
                boolean paired = isLikelyPaired(appContext);
                boolean wirelessOn = SystemTelemetryHelper.isWirelessDebuggingEnabled(appContext);
                if (!SystemTelemetryHelper.isWifiActive(appContext)) {
                    sLastErrorReason = "Wi-Fi is off";
                } else if (!wirelessOn) {
                    sLastErrorReason = "Wireless debugging is off (hold ADB icon to open)";
                } else if (!paired) {
                    sLastErrorReason = "Not paired yet (hold ADB icon to pair)";
                } else {
                    sLastErrorReason = "No Wireless Debugging beacon found — toggle Wireless debugging off/on";
                }
                sState = showToast ? State.ERROR : State.IDLE;
                stopDiscovery();
                notifyStateChanged(appContext);
                if (showToast) {
                    Toast.makeText(appContext, "Wireless ADB: Can't connect — " + sLastErrorReason, Toast.LENGTH_LONG).show();
                }
            }
        };
        mainHandler().postDelayed(sDiscoveryTimeoutRunnable, 25_000L);
    }

    public static void disconnect(@NonNull Context context) {
        cancelDiscoveryTimeout();
        sState = State.IDLE;
        sLastErrorReason = "";
        String prevTarget = sConnectedTarget;
        sConnectedTarget = null;
        sConnectInFlight.set(false);
        stopDiscovery();
        cancelNotification(context);
        writeTargetPort(context, "");
        if (prevTarget != null && !prevTarget.isEmpty()) {
            sAdbExecutor.execute(() -> {
                try {
                    runQuickAdbCommand("disconnect " + prevTarget, 4);
                } catch (Throwable ignored) {}
            });
        }
        notifyStateChanged(context);
    }

    /** Short-press handler for the HUD ADB button: toggles Wireless ADB ON/OFF and reports live status. */
    public static void toggleFromHud(@NonNull Activity activity) {
        if (isToggleEnabled(activity) && sState != State.ERROR && sState != State.IDLE) {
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
            verifyConnectedOrReconnect(appContext, showToast);
            return;
        }

        boolean paired = isLikelyPaired(appContext);
        boolean wirelessOn = SystemTelemetryHelper.isWirelessDebuggingEnabled(appContext);
        sInteractiveSession = showToast;
        sState = paired && wirelessOn ? State.CONNECTING : State.SCANNING_BEACONS;
        sConnectInFlight.set(false);
        sLastDiscoveryStartMs = System.currentTimeMillis();

        ensureNotificationChannel(appContext);
        startAllDiscovery(appContext);
        scheduleDiscoveryTimeout(appContext, showToast);
        notifyStateChanged(appContext);

        if (showToast) {
            String msg;
            if (!wirelessOn) {
                msg = "Wireless ADB: Enable Wireless debugging (hold ADB icon to open)";
            } else if (!paired) {
                msg = "Wireless ADB: Searching beacons (hold ADB icon to pair with code)";
            } else {
                msg = "Wireless ADB: Reconnecting...";
            }
            Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show();
        }
    }

    /** Long-press handler for the HUD ADB button: opens Wireless Debugging settings & listens for both connect and pairing beacons. */
    public static synchronized void openWirelessDebuggingSettings(@NonNull Activity activity) {
        setToggleEnabled(activity, true);
        sInteractiveSession = true;
        sLastErrorReason = "";
        sState = State.SCANNING_BEACONS;
        sConnectInFlight.set(false);
        sLastDiscoveryStartMs = System.currentTimeMillis();
        android.util.Log.d(LOG_TAG, "LAUNCHER_TRIGGERED");
        ensureNotificationChannel(activity);
        cancelDiscoveryTimeout();
        startAllDiscovery(activity);
        notifyStateChanged(activity);

        try {
            Intent direct = new Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS");
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (direct.resolveActivity(activity.getPackageManager()) != null) {
                activity.startActivity(direct);
                Toast.makeText(activity, "Wireless ADB: Enable Wireless debugging or tap Pair with code", Toast.LENGTH_LONG).show();
                return;
            }
        } catch (Throwable ignored) {}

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
                Toast.makeText(activity, "Wireless ADB: Enable Wireless debugging or tap Pair with code", Toast.LENGTH_LONG).show();
                return;
            } catch (Throwable ignored) {}
        }

        try {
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
        // Keep paired state intact so returning with Wireless Debugging ON still auto-reconnects,
        // while also listening for pairing beacons if the user chooses Pair with pairing code.
        openWirelessDebuggingSettings(activity);
    }

    public static synchronized void startPairingFlow(@NonNull Activity activity) {
        openWirelessDebuggingSettings(activity);
    }

    /**
     * Automatically reconnects whenever the device is already paired (or has existing ADB keys),
     * Wi-Fi + Wireless Debugging are ON, and the user has not explicitly switched Wireless ADB OFF.
     * Also verifies existing {@code CONNECTED} sessions so stale rotated ports reconnect immediately.
     */
    public static synchronized void autoConnectIfPossible(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        if (isExplicitlyDisabled(appContext)) return;
        if (!isLikelyPaired(appContext)) return;
        if (!SystemTelemetryHelper.isWifiActive(appContext)) return;

        if (sState == State.CONNECTED) {
            verifyConnectedOrReconnect(appContext, false);
            return;
        }
        if (sState == State.PAIRING || sState == State.PAIRING_CODE_NEEDED) {
            return;
        }
        long ageMs = System.currentTimeMillis() - sLastDiscoveryStartMs;
        if ((sState == State.SCANNING_BEACONS || sState == State.CONNECTING) && ageMs < 6_000L) {
            return;
        }
        enableAndConnect(appContext, false);
    }

    /** Verifies in background that {@link #sConnectedTarget} is still alive; reconnects immediately if port rotated. */
    private static void verifyConnectedOrReconnect(@NonNull Context appContext, final boolean showToast) {
        final String currentTarget = sConnectedTarget;
        if (currentTarget == null || currentTarget.isEmpty()) {
            sState = State.IDLE;
            enableAndConnect(appContext, showToast);
            return;
        }
        if (!sLivenessCheckInFlight.compareAndSet(false, true)) return;
        sProbeExecutor.execute(() -> {
            try {
                boolean alive = isTargetStillAlive(appContext, currentTarget);
                if (alive) {
                    notifyStateChanged(appContext);
                    if (showToast) {
                        notifySuccess(appContext, "Wireless ADB: Connected (" + currentTarget + ")");
                    }
                } else {
                    Logger.logInfo(LOG_TAG, "Previous Wireless ADB target " + currentTarget + " went stale — reconnecting...");
                    sConnectedTarget = null;
                    sState = State.IDLE;
                    sConnectInFlight.set(false);
                    mainHandler().post(() -> enableAndConnect(appContext, showToast));
                }
            } finally {
                sLivenessCheckInFlight.set(false);
            }
        });
    }

    private static boolean isTargetStillAlive(@NonNull Context appContext, @NonNull String target) {
        int colon = target.lastIndexOf(':');
        if (colon > 0 && colon < target.length() - 1) {
            try {
                int port = Integer.parseInt(target.substring(colon + 1));
                String host = target.substring(0, colon);
                if (!isTcpPortOpen("127.0.0.1", port, 300) && !isTcpPortOpen(host, port, 300)) {
                    return false;
                }
            } catch (NumberFormatException ignored) {}
        }
        String devicesOut = runQuickAdbCommand("devices", 3);
        Set<String> localIps = getAllLocalIpv4s(appContext);
        String online = parseAlreadyConnectedTarget(devicesOut, localIps);
        return online != null;
    }

    /**
     * Keeps Wireless ADB state synchronized with live Wi-Fi &amp; system Wireless Debugging toggles
     * so stale CONNECTED/ERROR states clear immediately and auto-reconnect kicks in cleanly.
     */
    public static synchronized void onEnvironmentChanged(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        boolean wifiOn = SystemTelemetryHelper.isWifiActive(appContext);
        if (!wifiOn) {
            if (sState == State.CONNECTED || sState == State.CONNECTING || sState == State.SCANNING_BEACONS) {
                cancelDiscoveryTimeout();
                stopDiscovery();
                sConnectedTarget = null;
                sConnectInFlight.set(false);
                sLastErrorReason = "Wi-Fi is off";
                sState = State.IDLE;
                notifyStateChanged(appContext);
            }
            return;
        }
        boolean wirelessSettingOn = SystemTelemetryHelper.isWirelessDebuggingEnabled(appContext);
        if (!wirelessSettingOn && sState == State.CONNECTED) {
            // Confirm port actually closed before tearing down (some OEMs restrict Settings.Global.adb_wifi_enabled)
            verifyConnectedOrReconnect(appContext, false);
            return;
        }
        if (!isExplicitlyDisabled(appContext) && isLikelyPaired(appContext)) {
            if (sState == State.IDLE || sState == State.ERROR) {
                enableAndConnect(appContext, false);
            } else if (sState == State.CONNECTED) {
                verifyConnectedOrReconnect(appContext, false);
            }
        }
    }

    /* ---------------------------------------------------------------------------------------- */
    /* Pure Helpers (unit-tested)                                                               */
    /* ---------------------------------------------------------------------------------------- */

    /**
     * Normalizes Android NSD serviceType strings across API 29-37 / OEM stacks.
     * Android frequently returns {@code "._adb-tls-connect._tcp"} (leading dot),
     * {@code "_adb-tls-connect._tcp."}, or {@code "_adb-tls-connect._tcp.local."}.
     */
    public static boolean matchesNsdServiceType(@Nullable String reportedType, @NonNull String expectedBase) {
        if (reportedType == null || reportedType.trim().isEmpty()) return false;
        String norm = reportedType.trim().toLowerCase(Locale.ROOT);
        while (norm.startsWith(".")) norm = norm.substring(1);
        while (norm.endsWith(".")) norm = norm.substring(0, norm.length() - 1);
        if (norm.endsWith(".local")) norm = norm.substring(0, norm.length() - ".local".length());
        while (norm.endsWith(".")) norm = norm.substring(0, norm.length() - 1);

        String exp = expectedBase.trim().toLowerCase(Locale.ROOT);
        while (exp.startsWith(".")) exp = exp.substring(1);
        while (exp.endsWith(".")) exp = exp.substring(0, exp.length() - 1);
        return norm.equals(exp) || norm.contains(exp);
    }

    /**
     * Parses {@code adb mdns services} output into discovered pairing/connect endpoints,
     * prioritizing entries whose IPv4 address matches any local IPv4 or loopback.
     */
    @NonNull
    public static List<DiscoveredEndpoint> parseMdnsServicesOutput(@Nullable String output,
                                                                   @Nullable String localWifiIp) {
        Set<String> localSet = new HashSet<>();
        localSet.add("127.0.0.1");
        if (localWifiIp != null && !localWifiIp.isEmpty()) localSet.add(localWifiIp);
        return parseMdnsServicesOutput(output, localSet);
    }

    @NonNull
    public static List<DiscoveredEndpoint> parseMdnsServicesOutput(@Nullable String output,
                                                                   @NonNull Set<String> localIpv4s) {
        if (output == null || output.trim().isEmpty()) return Collections.emptyList();
        List<DiscoveredEndpoint> preferred = new ArrayList<>();
        List<DiscoveredEndpoint> fallback = new ArrayList<>();
        String[] lines = output.split("\\r?\\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.isEmpty() || line.toLowerCase(Locale.ROOT).startsWith("list of discovered")) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 3) continue;
            String type = parts[1];
            String addrToken = parts[parts.length - 1];
            boolean isPairing = matchesNsdServiceType(type, SERVICE_TYPE_PAIRING_BASE);
            boolean isConnect = matchesNsdServiceType(type, SERVICE_TYPE_CONNECT_BASE);
            if (!isPairing && !isConnect) continue;

            // Only accept IPv4 host:port (skip [fe80::...]:port IPv6 link-local addresses)
            if (addrToken.startsWith("[")) continue;
            int colon = addrToken.lastIndexOf(':');
            if (colon <= 0 || colon >= addrToken.length() - 1) continue;
            String host = addrToken.substring(0, colon);
            if (host.contains(":")) continue;
            int port;
            try {
                port = Integer.parseInt(addrToken.substring(colon + 1));
            } catch (NumberFormatException e) {
                continue;
            }
            if (port < 1024 || port > 65535) continue;

            DiscoveredEndpoint ep = new DiscoveredEndpoint(host, port, isPairing);
            if (localIpv4s.contains(host)) {
                preferred.add(ep);
            } else {
                fallback.add(ep);
            }
        }
        List<DiscoveredEndpoint> merged = new ArrayList<>(preferred.size() + fallback.size());
        merged.addAll(preferred);
        merged.addAll(fallback);
        return merged;
    }

    /** Parses {@code adb devices} output and returns an already-online TCP/TLS Wireless ADB target if present. */
    @Nullable
    public static String parseAlreadyConnectedTarget(@Nullable String adbDevicesOutput,
                                                     @Nullable String localWifiIp) {
        Set<String> localSet = new HashSet<>();
        localSet.add("127.0.0.1");
        if (localWifiIp != null && !localWifiIp.isEmpty()) localSet.add(localWifiIp);
        return parseAlreadyConnectedTarget(adbDevicesOutput, localSet);
    }

    @Nullable
    public static String parseAlreadyConnectedTarget(@Nullable String adbDevicesOutput,
                                                     @NonNull Set<String> localIpv4s) {
        if (adbDevicesOutput == null || adbDevicesOutput.trim().isEmpty()) return null;
        String firstOnline = null;
        for (String raw : adbDevicesOutput.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("List of devices") || line.startsWith("*")) continue;
            String[] parts = line.split("\\s+");
            if (parts.length < 2) continue;
            String serial = parts[0];
            String status = parts[1];
            if (!"device".equalsIgnoreCase(status)) continue;
            boolean isMdnsTls = serial.contains("_adb-tls-connect._tcp");
            boolean isTcp = serial.contains(":");
            if (!isTcp && !isMdnsTls) continue;
            if (isMdnsTls) return serial;
            int colon = serial.lastIndexOf(':');
            if (colon > 0) {
                String host = serial.substring(0, colon);
                if (localIpv4s.contains(host)) return serial;
            }
            if (firstOnline == null) firstOnline = serial;
        }
        return firstOnline;
    }

    /**
     * Builds a standard RFC 6762 DNS-SD PTR query packet for one or more service names
     * (e.g. {@code "_adb-tls-connect._tcp.local"}).
     */
    @NonNull
    public static byte[] buildMdnsPtrQuery(boolean unicastResponse, @NonNull String... serviceNames) {
        return buildMdnsQuery(12, unicastResponse, serviceNames);
    }

    /** Builds a generic RFC 6762 DNS query packet (e.g. QTYPE=12 PTR, 33 SRV, 255 ANY). */
    @NonNull
    public static byte[] buildMdnsQuery(int qtype, boolean unicastResponse, @NonNull String... names) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // 12-byte DNS header: ID=0, Flags=0, QDCOUNT=N, AN=0, NS=0, AR=0
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        out.write((names.length >> 8) & 0xFF); out.write(names.length & 0xFF);
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        out.write(0x00); out.write(0x00);
        for (String name : names) {
            for (String label : name.split("\\.")) {
                if (label.isEmpty()) continue;
                byte[] lb = label.getBytes(StandardCharsets.UTF_8);
                if (lb.length > 63) continue;
                out.write(lb.length);
                out.write(lb, 0, lb.length);
            }
            out.write(0x00); // root terminator
            out.write((qtype >> 8) & 0xFF); out.write(qtype & 0xFF);
            out.write(unicastResponse ? 0x80 : 0x00); out.write(0x01); // QCLASS = IN (| QU)
        }
        return out.toByteArray();
    }

    /**
     * Extracts Wireless ADB service instance names from PTR answers so we can immediately send a
     * follow-up SRV/ANY query when a responder omits Additional SRV/A records.
     */
    @NonNull
    public static List<String> parseMdnsPtrTargets(@NonNull byte[] data, int len) {
        if (len < 12 || data.length < len) return Collections.emptyList();
        if ((u16(data, 2) & 0x8000) == 0) return Collections.emptyList();
        int qdCount = u16(data, 4);
        int totalRr = u16(data, 6) + u16(data, 8) + u16(data, 10);
        if (totalRr <= 0 || totalRr > 256) return Collections.emptyList();

        int[] cursor = new int[]{12};
        for (int i = 0; i < qdCount; i++) {
            if (decodeDnsName(data, len, cursor) == null) return Collections.emptyList();
            if (cursor[0] + 4 > len) return Collections.emptyList();
            cursor[0] += 4;
        }

        List<String> targets = new ArrayList<>();
        for (int i = 0; i < totalRr; i++) {
            String owner = decodeDnsName(data, len, cursor);
            if (owner == null || cursor[0] + 10 > len) break;
            int rrType = u16(data, cursor[0]);
            int rdLen = u16(data, cursor[0] + 8);
            int rdStart = cursor[0] + 10;
            int rdEnd = rdStart + rdLen;
            if (rdEnd > len) break;

            if (rrType == 12 && rdLen > 0
                && (matchesNsdServiceType(owner, SERVICE_TYPE_CONNECT_BASE)
                || matchesNsdServiceType(owner, SERVICE_TYPE_PAIRING_BASE))) {
                int[] ptrCur = new int[]{rdStart};
                String instance = decodeDnsName(data, len, ptrCur);
                if (instance != null && !instance.isEmpty()) {
                    targets.add(instance);
                }
            }
            cursor[0] = rdEnd;
        }
        return targets;
    }

    /**
     * Parses a raw RFC 6762 mDNS UDP response packet into Wireless ADB pairing/connect endpoints.
     * Supports RFC 1035 label compression pointers, SRV records, and A records (with sender IPv4 fallback).
     */
    @NonNull
    public static List<DiscoveredEndpoint> parseMdnsResponsePacket(@NonNull byte[] data,
                                                                   int len,
                                                                   @Nullable String senderIpv4,
                                                                   @NonNull Set<String> localIpv4s) {
        if (len < 12 || data.length < len) return Collections.emptyList();
        int flags = u16(data, 2);
        if ((flags & 0x8000) == 0) return Collections.emptyList(); // Not a DNS response

        int qdCount = u16(data, 4);
        int anCount = u16(data, 6);
        int nsCount = u16(data, 8);
        int arCount = u16(data, 10);
        int totalRr = anCount + nsCount + arCount;
        if (totalRr <= 0 || totalRr > 256) return Collections.emptyList();

        int[] cursor = new int[]{12};
        for (int i = 0; i < qdCount; i++) {
            if (decodeDnsName(data, len, cursor) == null) return Collections.emptyList();
            if (cursor[0] + 4 > len) return Collections.emptyList();
            cursor[0] += 4;
        }

        List<String[]> srvRecords = new ArrayList<>(); // [targetLower, portStr, "P"|"C"]
        Map<String, String> aRecords = new HashMap<>(); // hostLower -> ipv4

        for (int i = 0; i < totalRr; i++) {
            String owner = decodeDnsName(data, len, cursor);
            if (owner == null || cursor[0] + 10 > len) break;
            int rrType = u16(data, cursor[0]);
            int rdLen = u16(data, cursor[0] + 8);
            int rdStart = cursor[0] + 10;
            int rdEnd = rdStart + rdLen;
            if (rdEnd > len) break;

            if (rrType == 33 && rdLen >= 7) { // SRV
                int port = u16(data, rdStart + 4);
                int[] targetCur = new int[]{rdStart + 6};
                String targetHost = decodeDnsName(data, len, targetCur);
                if (targetHost != null && port >= 1024 && port <= 65535) {
                    boolean isPairing = matchesNsdServiceType(owner, SERVICE_TYPE_PAIRING_BASE);
                    boolean isConnect = matchesNsdServiceType(owner, SERVICE_TYPE_CONNECT_BASE);
                    if (isPairing || isConnect) {
                        srvRecords.add(new String[]{
                            targetHost.toLowerCase(Locale.ROOT),
                            String.valueOf(port),
                            isPairing ? "P" : "C"
                        });
                    }
                }
            } else if (rrType == 1 && rdLen == 4) { // A (IPv4)
                String ipv4 = (data[rdStart] & 0xFF) + "."
                    + (data[rdStart + 1] & 0xFF) + "."
                    + (data[rdStart + 2] & 0xFF) + "."
                    + (data[rdStart + 3] & 0xFF);
                aRecords.put(owner.toLowerCase(Locale.ROOT), ipv4);
            }
            cursor[0] = rdEnd;
        }

        if (srvRecords.isEmpty()) return Collections.emptyList();
        String normSender = senderIpv4;
        if (normSender != null && normSender.startsWith("::ffff:")) {
            normSender = normSender.substring("::ffff:".length());
        }
        List<DiscoveredEndpoint> preferred = new ArrayList<>();
        List<DiscoveredEndpoint> fallback = new ArrayList<>();
        for (String[] srv : srvRecords) {
            String hostIp = aRecords.get(srv[0]);
            if (hostIp == null && normSender != null && !normSender.isEmpty() && !normSender.contains(":")) {
                hostIp = normSender;
            }
            if (hostIp == null) continue;
            int port = Integer.parseInt(srv[1]);
            boolean isPairing = "P".equals(srv[2]);
            DiscoveredEndpoint ep = new DiscoveredEndpoint(hostIp, port, isPairing);
            if (localIpv4s.contains(hostIp)) {
                preferred.add(ep);
            } else {
                fallback.add(ep);
            }
        }
        List<DiscoveredEndpoint> merged = new ArrayList<>(preferred.size() + fallback.size());
        merged.addAll(preferred);
        merged.addAll(fallback);
        return merged;
    }

    private static int u16(@NonNull byte[] data, int offset) {
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    @Nullable
    private static String decodeDnsName(@NonNull byte[] data, int len, @NonNull int[] cursor) {
        StringBuilder sb = new StringBuilder();
        int pos = cursor[0];
        boolean jumped = false;
        int jumps = 0;
        while (pos < len) {
            int labelLen = data[pos] & 0xFF;
            if (labelLen == 0) {
                if (!jumped) cursor[0] = pos + 1;
                return sb.toString();
            }
            if ((labelLen & 0xC0) == 0xC0) {
                if (pos + 1 >= len || ++jumps > 16) return null;
                int ptr = ((labelLen & 0x3F) << 8) | (data[pos + 1] & 0xFF);
                if (ptr >= len) return null;
                if (!jumped) {
                    cursor[0] = pos + 2;
                    jumped = true;
                }
                pos = ptr;
            } else {
                pos++;
                if (pos + labelLen > len) return null;
                if (sb.length() > 0) sb.append('.');
                sb.append(new String(data, pos, labelLen, StandardCharsets.UTF_8));
                pos += labelLen;
            }
        }
        return null;
    }

    /* ---------------------------------------------------------------------------------------- */
    /* Multi-Strategy Discovery (Direct mDNS + Wi-Fi NSD + adb mdns/devices + Local Port Probe) */
    /* ---------------------------------------------------------------------------------------- */

    private static synchronized void startAllDiscovery(@NonNull Context context) {
        final Context appContext = context.getApplicationContext();
        stopDiscovery();
        final int gen = sDiscoveryGeneration.incrementAndGet();

        acquireMulticastLock(appContext);
        startNsdDiscovery(appContext, gen);
        startDirectMdnsProbe(appContext, gen);
        startActiveBeaconProbes(appContext, gen);
    }

    private static synchronized void stopDiscovery() {
        sDiscoveryGeneration.incrementAndGet();
        stopNsdDiscovery();
        closeDirectMdnsSocket();
        releaseMulticastLock();
        sResolvingServices.clear();
    }

    private static void closeDirectMdnsSocket() {
        MulticastSocket sock = sActiveMdnsSocket;
        sActiveMdnsSocket = null;
        if (sock != null) {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private static synchronized void acquireMulticastLock(@NonNull Context appContext) {
        try {
            if (sMulticastLock == null) {
                WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    sMulticastLock = wm.createMulticastLock("Termux:WirelessAdbMdns");
                    sMulticastLock.setReferenceCounted(false);
                }
            }
            if (sMulticastLock != null && !sMulticastLock.isHeld()) {
                sMulticastLock.acquire();
            }
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "MulticastLock acquire skipped: " + t.getMessage());
        }
    }

    private static synchronized void releaseMulticastLock() {
        try {
            if (sMulticastLock != null && sMulticastLock.isHeld()) {
                sMulticastLock.release();
            }
        } catch (Throwable ignored) {}
    }

    @Nullable
    private static Network findWifiNetwork(@NonNull Context appContext) {
        try {
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return network;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static synchronized void startNsdDiscovery(@NonNull Context appContext, final int gen) {
        if (sNsdManager == null) {
            sNsdManager = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
        }
        if (sNsdManager == null) return;

        sPairingDiscoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Logger.logWarn(LOG_TAG, "Pairing discovery start failed: " + errorCode);
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

            @Override
            public void onDiscoveryStarted(String serviceType) {
                Logger.logInfo(LOG_TAG, "Pairing beacon discovery started (" + serviceType + ")");
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (sDiscoveryGeneration.get() != gen) return;
                String reported = serviceInfo.getServiceType();
                if (reported == null || reported.isEmpty()
                    || matchesNsdServiceType(reported, SERVICE_TYPE_PAIRING_BASE)) {
                    resolveService(appContext, serviceInfo, true, gen);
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
                Logger.logInfo(LOG_TAG, "Connect beacon discovery started (" + serviceType + ")");
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (sDiscoveryGeneration.get() != gen) return;
                String reported = serviceInfo.getServiceType();
                if (reported == null || reported.isEmpty()
                    || matchesNsdServiceType(reported, SERVICE_TYPE_CONNECT_BASE)) {
                    resolveService(appContext, serviceInfo, false, gen);
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };

        // Bind NSD strictly to Wi-Fi only when a VPN is active; otherwise let Android NSD
        // discover across all local interfaces (including local mdnsd loopback) seamlessly.
        Network wifiNetwork = SystemTelemetryHelper.isVpnActive(appContext) ? findWifiNetwork(appContext) : null;
        discoverServiceSafely(SERVICE_TYPE_PAIRING_BASE, wifiNetwork, sPairingDiscoveryListener);
        discoverServiceSafely(SERVICE_TYPE_CONNECT_BASE, wifiNetwork, sConnectDiscoveryListener);
    }

    private static void discoverServiceSafely(@NonNull String serviceType,
                                              @Nullable Network wifiNetwork,
                                              @NonNull NsdManager.DiscoveryListener listener) {
        if (sNsdManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && wifiNetwork != null) {
            try {
                sNsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, wifiNetwork, sProbeExecutor, listener);
                return;
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Wi-Fi Network NSD fallback for " + serviceType + ": " + t.getMessage());
            }
        }
        try {
            sNsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed starting NSD discovery for " + serviceType + ": " + t.getMessage());
        }
    }

    private static synchronized void stopNsdDiscovery() {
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            synchronized (sCallbackLock) {
                for (Object cb : sActiveServiceCallbacks) {
                    try {
                        sNsdManager.unregisterServiceInfoCallback((NsdManager.ServiceInfoCallback) cb);
                    } catch (Throwable ignored) {}
                }
                sActiveServiceCallbacks.clear();
            }
        }
    }

    /**
     * Pure-Java RFC 6762 mDNS listener &amp; active PTR querier on {@code 224.0.0.251:5353}.
     * Catches {@code _adb-tls-connect._tcp.local} and {@code _adb-tls-pairing._tcp.local}
     * directly from the local mDNS responder even when Android NsdManager is throttled or filtered.
     */
    private static void startDirectMdnsProbe(@NonNull Context appContext, final int gen) {
        sProbeExecutor.execute(() -> {
            MulticastSocket socket = null;
            try {
                InetAddress group = InetAddress.getByName(MDNS_GROUP_IPV4);
                try {
                    socket = new MulticastSocket(null);
                    socket.setReuseAddress(true);
                    socket.bind(new InetSocketAddress(MDNS_PORT));
                } catch (Throwable bindErr) {
                    // System mdnsd may exclusively hold UDP 5353 on Android 14-16: fall back to an
                    // ephemeral port so RFC 6762 QU=1 unicast responses still return directly to us!
                    if (socket != null) {
                        try { socket.close(); } catch (Throwable ignored) {}
                    }
                    socket = new MulticastSocket();
                    socket.setReuseAddress(true);
                }
                socket.setSoTimeout(1200);
                socket.setTimeToLive(255);
                try {
                    // false = ENABLE multicast loopback so the device's own mdnsd sees our PTR query
                    socket.setLoopbackMode(false);
                } catch (Throwable ignored) {}
                try {
                    NetworkInterface wifiIf = findWifiNetworkInterface();
                    if (wifiIf != null) {
                        socket.setNetworkInterface(wifiIf);
                        if (socket.getLocalPort() == MDNS_PORT) {
                            socket.joinGroup(new InetSocketAddress(group, MDNS_PORT), wifiIf);
                        }
                    } else if (socket.getLocalPort() == MDNS_PORT) {
                        socket.joinGroup(group);
                    }
                } catch (Throwable ignored) {
                    if (socket.getLocalPort() == MDNS_PORT) {
                        try { socket.joinGroup(group); } catch (Throwable ignored2) {}
                    }
                }
                sActiveMdnsSocket = socket;

                byte[] quQuery = buildMdnsPtrQuery(true,
                    SERVICE_TYPE_CONNECT_BASE + ".local",
                    SERVICE_TYPE_PAIRING_BASE + ".local");
                byte[] qmQuery = buildMdnsPtrQuery(false,
                    SERVICE_TYPE_CONNECT_BASE + ".local",
                    SERVICE_TYPE_PAIRING_BASE + ".local");
                InetAddress loopbackAddr = InetAddress.getByName("127.0.0.1");
                String localWifi = getLocalWifiIpv4(appContext);
                InetAddress wifiAddr = (localWifi != null && !localWifi.isEmpty())
                    ? InetAddress.getByName(localWifi) : null;

                long deadline = System.currentTimeMillis() + 24_000L;
                long lastQuerySent = 0L;
                byte[] buf = new byte[4096];

                while (sDiscoveryGeneration.get() == gen
                    && sState != State.CONNECTED
                    && sState != State.PAIRING
                    && System.currentTimeMillis() < deadline) {

                    long now = System.currentTimeMillis();
                    if (now - lastQuerySent >= 2200L) {
                        lastQuerySent = now;
                        try {
                            socket.send(new DatagramPacket(quQuery, quQuery.length, group, MDNS_PORT));
                            socket.send(new DatagramPacket(qmQuery, qmQuery.length, group, MDNS_PORT));
                            // Also query local mdnsd via unicast (bypasses Wi-Fi multicast filtering / AP isolation)
                            socket.send(new DatagramPacket(quQuery, quQuery.length, loopbackAddr, MDNS_PORT));
                            if (wifiAddr != null) {
                                socket.send(new DatagramPacket(quQuery, quQuery.length, wifiAddr, MDNS_PORT));
                            }
                        } catch (Throwable ignored) {}
                    }

                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    try {
                        socket.receive(packet);
                    } catch (SocketTimeoutException ste) {
                        continue;
                    }
                    if (sDiscoveryGeneration.get() != gen) break;

                    String senderIp = packet.getAddress() != null ? packet.getAddress().getHostAddress() : null;
                    Set<String> localIps = getAllLocalIpv4s(appContext);
                    List<DiscoveredEndpoint> endpoints =
                        parseMdnsResponsePacket(packet.getData(), packet.getLength(), senderIp, localIps);
                    if (endpoints.isEmpty()) {
                        // Some mDNS responders send PTR first without Additional SRV/A records:
                        // immediately ask for SRV/ANY for each discovered instance name!
                        List<String> ptrTargets = parseMdnsPtrTargets(packet.getData(), packet.getLength());
                        for (String instance : ptrTargets) {
                            try {
                                byte[] srvQ = buildMdnsQuery(33, true, instance);
                                socket.send(new DatagramPacket(srvQ, srvQ.length, group, MDNS_PORT));
                            } catch (Throwable ignored) {}
                        }
                    }
                    for (DiscoveredEndpoint ep : endpoints) {
                        if (sDiscoveryGeneration.get() != gen || sState == State.CONNECTED) break;
                        if (ep.isPairing) {
                            if (sState != State.PAIRING_CODE_NEEDED || ep.port != sPairingPort) {
                                handleResolvedEndpoint(appContext, ep.host, ep.port, true);
                            }
                        } else if (!sConnectInFlight.get()) {
                            handleResolvedEndpoint(appContext, ep.host, ep.port, false);
                        }
                    }
                }
            } catch (Throwable t) {
                Logger.logDebug(LOG_TAG, "Direct mDNS socket stopped: " + t.getMessage());
            } finally {
                if (socket != null) {
                    if (sActiveMdnsSocket == socket) sActiveMdnsSocket = null;
                    try { socket.close(); } catch (Throwable ignored) {}
                }
            }
        });
    }

    @Nullable
    private static NetworkInterface findWifiNetworkInterface() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback() || !nif.supportsMulticast()) continue;
                String name = nif.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("swlan")) {
                    return nif;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Runs fast parallel probes alongside NSD and direct mDNS:
     * 1. Checks if {@code adb devices} is already connected.
     * 2. Probes {@code service.adb.tls.port} and last-known connect port on loopback &amp; Wi-Fi IP.
     * 3. Ensures {@code adb} daemon is running with {@code ADB_MDNS_OPENSCREEN=1} and
     *    {@code ADB_MDNS_AUTO_CONNECT=adb-tls-connect}, then polls BOTH {@code adb devices}
     *    and {@code adb mdns services} every 1.5s without ever blocking on daemon FDs.
     */
    private static void startActiveBeaconProbes(@NonNull Context appContext, final int gen) {
        sProbeExecutor.execute(() -> {
            final Set<String> localIps = getAllLocalIpv4s(appContext);
            final String primaryLocalIp = getLocalWifiIpv4(appContext);

            // 1. Instant probe: system property service.adb.tls.port or cached last-known port
            if (sDiscoveryGeneration.get() == gen && sState != State.CONNECTED) {
                boolean triedFastPort = false;
                int sysPort = readSystemTlsPort();
                if (sysPort > 1024 && sysPort <= 65535) {
                    if (isTcpPortOpen("127.0.0.1", sysPort, 300)) {
                        String host = primaryLocalIp != null ? primaryLocalIp : "127.0.0.1";
                        Logger.logInfo(LOG_TAG, "Detected live Wireless ADB via service.adb.tls.port=" + sysPort);
                        handleResolvedEndpoint(appContext, host, sysPort, false);
                        triedFastPort = true;
                    }
                }
                if (!triedFastPort) {
                    String cachedHost = StudioPrefsManager.getSharedPreferences(appContext)
                        .getString(PREF_LAST_CONNECT_HOST, null);
                    int cachedPort = StudioPrefsManager.getSharedPreferences(appContext)
                        .getInt(PREF_LAST_CONNECT_PORT, -1);
                    if (cachedPort > 1024 && cachedPort <= 65535) {
                        String tryHost = (cachedHost != null && !cachedHost.isEmpty() && localIps.contains(cachedHost))
                            ? cachedHost
                            : (primaryLocalIp != null ? primaryLocalIp : "127.0.0.1");
                        if (isTcpPortOpen("127.0.0.1", cachedPort, 300) || isTcpPortOpen(tryHost, cachedPort, 300)) {
                            Logger.logInfo(LOG_TAG, "Detected live Wireless ADB on cached port " + tryHost + ":" + cachedPort);
                            handleResolvedEndpoint(appContext, tryHost, cachedPort, false);
                            triedFastPort = true;
                        }
                    }
                }
                if (triedFastPort) {
                    // Wait briefly for the fast connect to finish; if the cached port was stale,
                    // continue seamlessly into adb devices + adb mdns services polling below!
                    for (int w = 0; w < 6 && sDiscoveryGeneration.get() == gen && sState != State.CONNECTED; w++) {
                        try { Thread.sleep(400L); } catch (InterruptedException e) { return; }
                        if (!sConnectInFlight.get()) break;
                    }
                    if (sState == State.CONNECTED || sDiscoveryGeneration.get() != gen) return;
                }
            }

            // 2. Native adb daemon check + openscreen mDNS polling (non-deadlocking!)
            File adbBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb");
            if (!adbBin.canExecute()) return;

            ensureAdbServerRunning(true);

            for (int attempt = 0; attempt < 15; attempt++) {
                if (sDiscoveryGeneration.get() != gen) return;
                if (sState == State.CONNECTED || sState == State.PAIRING) return;

                // 2a. Check `adb devices` — catches both pre-existing sessions and adb's own ADB_MDNS_AUTO_CONNECT
                String devicesOut = runQuickAdbCommand("devices", 3);
                String already = parseAlreadyConnectedTarget(devicesOut, localIps);
                if (already != null && sDiscoveryGeneration.get() == gen) {
                    Logger.logInfo(LOG_TAG, "Wireless ADB connected via adb devices: " + already);
                    markAlreadyConnected(appContext, already);
                    return;
                }

                // 2b. Check `adb mdns services` — catches both pairing & connect beacons
                String mdnsOut = runQuickAdbCommand("mdns services", 3);
                List<DiscoveredEndpoint> endpoints = parseMdnsServicesOutput(mdnsOut, localIps);
                for (DiscoveredEndpoint ep : endpoints) {
                    if (sDiscoveryGeneration.get() != gen || sState == State.CONNECTED) return;
                    if (ep.isPairing) {
                        if (sState != State.PAIRING_CODE_NEEDED || ep.port != sPairingPort) {
                            handleResolvedEndpoint(appContext, ep.host, ep.port, true);
                        }
                    } else if (!sConnectInFlight.get()) {
                        handleResolvedEndpoint(appContext, ep.host, ep.port, false);
                    }
                }
                try { Thread.sleep(1500L); } catch (InterruptedException e) { return; }
            }
        });
    }

    /**
     * Starts the local {@code adb} daemon cleanly with stdin/stdout/stderr detached ({@code /dev/null})
     * so it can NEVER hold Java pipe FDs open and deadlock subprocess readers.
     * If {@code verifyMdns} is true and no device is connected yet while {@code adb mdns check} shows
     * openscreen is inactive, restarts the daemon once with {@code ADB_MDNS_OPENSCREEN=1}.
     */
    private static void ensureAdbServerRunning(boolean verifyMdns) {
        try {
            File adbBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb");
            if (!adbBin.canExecute()) return;

            String startCmd = "unset LD_PRELOAD; \"" + adbBin.getAbsolutePath()
                + "\" start-server </dev/null >/dev/null 2>&1";
            ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", startCmd);
            configureTermuxProcessEnv(pb);
            runProcessWithTimeout(pb, 5_000L);

            if (verifyMdns) {
                String check = runQuickAdbCommand("mdns check", 2).toLowerCase(Locale.ROOT);
                if (!check.contains("openscreen")) {
                    String devOut = runQuickAdbCommand("devices", 2);
                    if (parseAlreadyConnectedTarget(devOut, Collections.singleton("127.0.0.1")) == null) {
                        String restartCmd = "unset LD_PRELOAD; \"" + adbBin.getAbsolutePath()
                            + "\" kill-server </dev/null >/dev/null 2>&1; \""
                            + adbBin.getAbsolutePath() + "\" start-server </dev/null >/dev/null 2>&1";
                        ProcessBuilder rpb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", restartCmd);
                        configureTermuxProcessEnv(rpb);
                        runProcessWithTimeout(rpb, 6_000L);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void markAlreadyConnected(@NonNull Context appContext, @NonNull String target) {
        cancelDiscoveryTimeout();
        sState = State.CONNECTED;
        sLastErrorReason = "";
        sConnectedTarget = target;
        sConnectInFlight.set(false);
        stopDiscovery();
        cancelNotification(appContext);
        setPaired(appContext, true);
        writeTargetPort(appContext, target);
        int colon = target.lastIndexOf(':');
        if (colon > 0 && colon < target.length() - 1) {
            try {
                saveLastConnectTarget(appContext, target.substring(0, colon), Integer.parseInt(target.substring(colon + 1)));
            } catch (NumberFormatException ignored) {}
        }
        notifyStateChanged(appContext);
    }

    private static int readSystemTlsPort() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            String val = (String) get.invoke(null, "service.adb.tls.port", "");
            if (val != null && !val.trim().isEmpty()) {
                return Integer.parseInt(val.trim());
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static boolean isTcpPortOpen(@NonNull String host, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Returns every local IPv4 address on this device (all Wi-Fi LinkAddresses, interfaces, and 127.0.0.1). */
    @NonNull
    public static Set<String> getAllLocalIpv4s(@NonNull Context context) {
        Set<String> ips = new LinkedHashSet<>();
        ips.add("127.0.0.1");
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                for (Network network : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                    LinkProperties lp = cm.getLinkProperties(network);
                    if (lp == null) continue;
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        InetAddress addr = la.getAddress();
                        if (addr instanceof Inet4Address) {
                            String ip = addr.getHostAddress();
                            if (ip != null && !ip.isEmpty()) ips.add(ip);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address) {
                        String ip = addr.getHostAddress();
                        if (ip != null && !ip.isEmpty()) ips.add(ip);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return ips;
    }

    @Nullable
    public static String getLocalWifiIpv4(@NonNull Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                for (Network network : cm.getAllNetworks()) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                    if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                    LinkProperties lp = cm.getLinkProperties(network);
                    if (lp == null) continue;
                    for (LinkAddress la : lp.getLinkAddresses()) {
                        InetAddress addr = la.getAddress();
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                            String ip = addr.getHostAddress();
                            if (ip != null && !ip.isEmpty()) return ip;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName().toLowerCase(Locale.ROOT);
                if (!name.startsWith("wlan") && !name.startsWith("wifi") && !name.startsWith("swlan") && !name.startsWith("eth")) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip != null && !ip.isEmpty()) return ip;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void handleResolvedEndpoint(@NonNull Context appContext,
                                               @NonNull String host,
                                               int port,
                                               boolean isPairing) {
        if (host.contains(":") || host.startsWith("fe80") || port <= 0) return;

        // Ignore other devices on the same Wi-Fi LAN if we know our local IPv4 set (more than loopback)
        Set<String> localIps = getAllLocalIpv4s(appContext);
        if (localIps.size() > 1 && !localIps.contains(host)) {
            // Double-check loopback before rejecting: if the port is actually listening on 127.0.0.1, it's local!
            if (!isTcpPortOpen("127.0.0.1", port, 200)) {
                Logger.logDebug(LOG_TAG, "Skipping remote LAN Wireless ADB beacon " + host + ":" + port);
                return;
            }
            host = "127.0.0.1";
        }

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
            sConnectHost = host;
            sConnectPort = port;
            connectAdbAsync(appContext, host, port);
        }
    }

    @Nullable
    private static String pickIpv4Address(@NonNull NsdServiceInfo resolvedInfo, @NonNull Set<String> localIps) {
        String firstIpv4 = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                for (InetAddress addr : resolvedInfo.getHostAddresses()) {
                    if (addr instanceof Inet4Address) {
                        String ip = addr.getHostAddress();
                        if (ip != null && !ip.isEmpty()) {
                            if (localIps.contains(ip)) return ip;
                            if (firstIpv4 == null) firstIpv4 = ip;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (firstIpv4 != null) return firstIpv4;
        if (resolvedInfo.getHost() != null) {
            String ip = resolvedInfo.getHost().getHostAddress();
            if (ip != null && !ip.contains(":") && !ip.startsWith("fe80")) return ip;
        }
        return null;
    }

    private static void resolveService(@NonNull Context context,
                                       @NonNull NsdServiceInfo serviceInfo,
                                       boolean isPairing,
                                       final int gen) {
        final Context appContext = context.getApplicationContext();
        if (sState == State.CONNECTED || sDiscoveryGeneration.get() != gen) {
            return;
        }
        if (sNsdManager == null) return;
        final String key = (isPairing ? "P:" : "C:") + serviceInfo.getServiceName();
        if (!sResolvingServices.add(key)) return;

        final Set<String> localIps = getAllLocalIpv4s(appContext);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                final AtomicBoolean resolvedOnce = new AtomicBoolean(false);
                final NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
                    @Override
                    public void onServiceInfoCallbackRegistrationFailed(int errorCode) {
                        removeCallback(this);
                        sResolvingServices.remove(key);
                        Logger.logWarn(LOG_TAG, "ServiceInfoCallback registration failed: " + errorCode);
                        if (sDiscoveryGeneration.get() == gen && resolvedOnce.compareAndSet(false, true)) {
                            resolveServiceLegacy(appContext, serviceInfo, isPairing, gen, key, localIps);
                        }
                    }

                    @Override
                    public void onServiceUpdated(@NonNull NsdServiceInfo updated) {
                        if (sDiscoveryGeneration.get() != gen) {
                            unregisterSingleCallback(this);
                            return;
                        }
                        String ipv4 = pickIpv4Address(updated, localIps);
                        if (ipv4 != null && updated.getPort() > 0 && resolvedOnce.compareAndSet(false, true)) {
                            unregisterSingleCallback(this);
                            sResolvingServices.remove(key);
                            handleResolvedEndpoint(appContext, ipv4, updated.getPort(), isPairing);
                        }
                    }

                    @Override
                    public void onServiceLost() {
                        unregisterSingleCallback(this);
                        sResolvingServices.remove(key);
                    }

                    @Override
                    public void onServiceInfoCallbackUnregistered() {
                        removeCallback(this);
                        sResolvingServices.remove(key);
                    }
                };
                synchronized (sCallbackLock) {
                    sActiveServiceCallbacks.add(cb);
                }
                sNsdManager.registerServiceInfoCallback(serviceInfo, sProbeExecutor, cb);
                return;
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "registerServiceInfoCallback fallback: " + t.getMessage());
            }
        }

        resolveServiceLegacy(appContext, serviceInfo, isPairing, gen, key, localIps);
    }

    @SuppressWarnings("deprecation")
    private static void resolveServiceLegacy(@NonNull Context appContext,
                                             @NonNull NsdServiceInfo serviceInfo,
                                             boolean isPairing,
                                             final int gen,
                                             @NonNull String key,
                                             @NonNull Set<String> localIps) {
        if (sNsdManager == null || sDiscoveryGeneration.get() != gen) {
            sResolvingServices.remove(key);
            return;
        }
        try {
            sNsdManager.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo failedInfo, int errorCode) {
                    sResolvingServices.remove(key);
                    Logger.logWarn(LOG_TAG, "Resolve failed for " + failedInfo.getServiceName() + ": " + errorCode);
                }

                @Override
                public void onServiceResolved(NsdServiceInfo resolvedInfo) {
                    sResolvingServices.remove(key);
                    if (sDiscoveryGeneration.get() != gen) return;
                    String ipv4 = pickIpv4Address(resolvedInfo, localIps);
                    if (ipv4 != null && resolvedInfo.getPort() > 0) {
                        handleResolvedEndpoint(appContext, ipv4, resolvedInfo.getPort(), isPairing);
                    }
                }
            });
        } catch (Throwable t) {
            sResolvingServices.remove(key);
            Logger.logWarn(LOG_TAG, "Error initiating resolveService: " + t.getMessage());
        }
    }

    private static void removeCallback(@NonNull Object cb) {
        synchronized (sCallbackLock) {
            sActiveServiceCallbacks.remove(cb);
        }
    }

    private static void unregisterSingleCallback(@NonNull Object cb) {
        removeCallback(cb);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && sNsdManager != null) {
            try {
                sNsdManager.unregisterServiceInfoCallback((NsdManager.ServiceInfoCallback) cb);
            } catch (Throwable ignored) {}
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
        if (sState == State.CONNECTED) { stopDiscovery(); cancelNotification(context); return; }
        Intent pairIntent = new Intent(context, PairingReceiver.class);
        pairIntent.setAction(ACTION_WIRELESS_ADB_PAIR);
        pairIntent.setPackage(context.getPackageName());

        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE
            : PendingIntent.FLAG_UPDATE_CURRENT;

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

    /**
     * Runs a subprocess with a strict deadline without ever deadlocking if a forked background
     * daemon (like {@code adb server}) inherits the stdout/stderr pipe FDs.
     */
    @NonNull
    private static ProcessResult runProcessWithTimeout(@NonNull ProcessBuilder pb, long timeoutMs) {
        Process proc = null;
        try {
            pb.redirectErrorStream(true);
            proc = pb.start();
            try { proc.getOutputStream().close(); } catch (Throwable ignored) {}

            final InputStream in = proc.getInputStream();
            final ByteArrayOutputStream bos = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                byte[] buf = new byte[2048];
                try {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        bos.write(buf, 0, n);
                    }
                } catch (Throwable ignored) {}
            }, "WirelessAdb-ProcReader");
            reader.setDaemon(true);
            reader.start();

            boolean finished;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            } else {
                long deadline = System.currentTimeMillis() + timeoutMs;
                finished = false;
                while (System.currentTimeMillis() < deadline) {
                    try {
                        proc.exitValue();
                        finished = true;
                        break;
                    } catch (IllegalThreadStateException e) {
                        try { Thread.sleep(100L); } catch (InterruptedException ie) { break; }
                    }
                }
            }

            if (!finished) {
                destroyProcess(proc);
                try { in.close(); } catch (Throwable ignored) {}
                try { reader.join(300L); } catch (InterruptedException ignored) {}
                return new ProcessResult(false, -1, bos.toString(StandardCharsets.UTF_8.name()));
            }

            // Wait briefly for the reader to flush remaining bytes; if a forked adb daemon kept
            // the pipe open, close our end after 400ms so we NEVER deadlock!
            try { reader.join(400L); } catch (InterruptedException ignored) {}
            if (reader.isAlive()) {
                try { in.close(); } catch (Throwable ignored) {}
                try { reader.join(150L); } catch (InterruptedException ignored) {}
            }
            return new ProcessResult(true, proc.exitValue(), bos.toString(StandardCharsets.UTF_8.name()));
        } catch (Throwable t) {
            if (proc != null) {
                destroyProcess(proc);
            }
            return new ProcessResult(false, -1, "");
        }
    }

    private static void destroyProcess(@NonNull Process proc) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc.destroyForcibly();
            } else {
                proc.destroy();
            }
        } catch (Throwable ignored) {}
    }

    /** Runs a quick non-interactive {@code adb <args>} command and returns stdout+stderr safely. */
    @NonNull
    private static String runQuickAdbCommand(@NonNull String adbArgs, long timeoutSec) {
        try {
            File adbBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb");
            if (!adbBin.canExecute()) return "";
            String cmd = "unset LD_PRELOAD; \"" + adbBin.getAbsolutePath() + "\" " + adbArgs;
            ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
            configureTermuxProcessEnv(pb);
            return runProcessWithTimeout(pb, timeoutSec * 1000L).output;
        } catch (Throwable ignored) {
            return "";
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
            runProcessWithTimeout(pb, 90_000L);
            return adbBin.canExecute();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "ensureAdbBinaryInstalled failed: " + t.getMessage());
            return false;
        }
    }

    private static void configureTermuxProcessEnv(@NonNull ProcessBuilder pb) {
        try {
            File tmpDir = new File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            if (!tmpDir.exists()) //noinspection ResultOfMethodCallIgnored
                tmpDir.mkdirs();
            File androidDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".android");
            if (!androidDir.exists()) //noinspection ResultOfMethodCallIgnored
                androidDir.mkdirs();
        } catch (Throwable ignored) {}
        pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
        pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
        pb.environment().put("ANDROID_USER_HOME", TermuxConstants.TERMUX_HOME_DIR_PATH + "/.android");
        pb.environment().put("ADB_MDNS_OPENSCREEN", "1");
        pb.environment().put("ADB_MDNS_AUTO_CONNECT", "adb-tls-connect");
        pb.environment().put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
        pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_LIB_PREFIX_DIR_PATH);
        pb.environment().put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":" + System.getenv("PATH"));
    }

    public static void submitPairingCode(@NonNull Context context, @NonNull String code) {
        sAdbExecutor.execute(() -> submitPairingCodeBlocking(context, code));
    }

    private static void submitPairingCodeBlocking(@NonNull Context context, @NonNull String code) {
        final Context appContext = context.getApplicationContext();
        if (sPairingHost == null || sPairingPort <= 0) {
            sPairingHost = StudioPrefsManager.getSharedPreferences(appContext).getString("wireless_adb_pairing_host", null);
            sPairingPort = StudioPrefsManager.getSharedPreferences(appContext).getInt("wireless_adb_pairing_port", -1);
        }
        if (sPairingHost == null || sPairingPort <= 0) {
            mainHandler().post(() -> Toast.makeText(appContext,
                "Pairing beacon lost. Re-open Wireless Debugging pair screen.", Toast.LENGTH_SHORT).show());
            return;
        }

        sState = State.PAIRING;
        final String host = sPairingHost;
        final int port = sPairingPort;
        cancelNotification(appContext);
        notifyStateChanged(appContext);
        notifySuccess(appContext, "Pairing with " + host + ":" + port + "...");

        try {
            if (!ensureAdbBinaryInstalled()) {
                notifyError(appContext, "Failed installing android-tools (adb)");
                return;
            }
            ensureAdbServerRunning(false);

            // Try primary host, fallback to 127.0.0.1 if VPN/hairpin blocks local LAN IP
            List<String> pairHosts = new ArrayList<>();
            if (SystemTelemetryHelper.isVpnActive(appContext)) {
                pairHosts.add("127.0.0.1");
                if (!"127.0.0.1".equals(host)) pairHosts.add(host);
            } else {
                pairHosts.add(host);
                if (!"127.0.0.1".equals(host)) pairHosts.add("127.0.0.1");
            }

            boolean success = false;
            String lastOut = "";
            for (String tryHost : pairHosts) {
                android.util.Log.d(LOG_TAG, "PAIR_START: " + tryHost + ":" + port);
                String cmd = "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\""
                    + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "\"; \""
                    + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" pair " + tryHost + ":" + port + " " + code.trim();
                ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
                configureTermuxProcessEnv(pb);
                ProcessResult res = runProcessWithTimeout(pb, 15_000L);
                lastOut = res.output;
                success = res.finished && (res.exitCode == 0 || lastOut.contains("Successfully paired"));
                android.util.Log.d(LOG_TAG, "PAIR_RESULT (" + tryHost + "): success=" + success + " detail=" + lastOut.trim());
                if (success) break;
            }

            if (success) {
                setPaired(appContext, true);
                setToggleEnabled(appContext, true);
                sConnectInFlight.set(false);
                notifySuccess(appContext, "Successfully paired with Wireless ADB!");
                if (sConnectHost != null && sConnectPort > 0) {
                    connectAdbAsync(appContext, sConnectHost, sConnectPort);
                } else {
                    sState = State.CONNECTING;
                    notifyStateChanged(appContext);
                    startAllDiscovery(appContext);
                    scheduleDiscoveryTimeout(appContext, true);
                }
            } else {
                notifyError(appContext, lastOut.trim().isEmpty() ? "Pairing failed" : lastOut.trim());
            }
        } catch (Throwable t) {
            android.util.Log.e(LOG_TAG, "Pairing error", t);
            notifyError(appContext, "Pairing error: " + t.getMessage());
        } finally {
            cancelNotification(appContext);
        }
    }

    private static void connectAdbAsync(@NonNull Context context, String host, int port) {
        final Context appContext = context.getApplicationContext();
        final String primaryTarget = host + ":" + port;
        if (sState == State.CONNECTED && primaryTarget.equals(sConnectedTarget)) return;
        if (!sConnectInFlight.compareAndSet(false, true)) return;

        final State prevState = sState;
        sState = State.CONNECTING;
        notifyStateChanged(appContext);
        sAdbExecutor.execute(() -> {
            try {
                if (!ensureAdbBinaryInstalled()) {
                    sLastErrorReason = "android-tools (adb) not installed";
                    sState = State.ERROR;
                    notifyStateChanged(appContext);
                    notifyError(appContext, "Wireless ADB: " + sLastErrorReason);
                    return;
                }
                ensureAdbServerRunning(false);

                // Build candidate targets: prefer 127.0.0.1 first when VPN is active so loopback
                // bypasses VPN routing; always fall back to the alternate address on failure.
                List<String> candidates = new ArrayList<>();
                if (SystemTelemetryHelper.isVpnActive(appContext)) {
                    candidates.add("127.0.0.1:" + port);
                    if (!"127.0.0.1".equals(host)) candidates.add(host + ":" + port);
                } else {
                    candidates.add(host + ":" + port);
                    if (!"127.0.0.1".equals(host)) candidates.add("127.0.0.1:" + port);
                }

                String connectedTarget = null;
                String lastDetail = "";
                boolean timedOutAll = true;
                for (String candidate : candidates) {
                    android.util.Log.d(LOG_TAG, "CONNECT_START: " + candidate);
                    String cmd = "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\""
                        + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "\"; \""
                        + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" connect " + candidate;
                    ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
                    configureTermuxProcessEnv(pb);
                    ProcessResult res = runProcessWithTimeout(pb, 10_000L);
                    if (res.finished) timedOutAll = false;
                    String out = res.output;
                    String lowerOut = out.toLowerCase(Locale.ROOT);
                    boolean ok = res.finished
                        && (lowerOut.contains("connected to ") || lowerOut.contains("already connected to "))
                        && !lowerOut.contains("failed to connect")
                        && !lowerOut.contains("cannot connect")
                        && !lowerOut.contains("refused");
                    android.util.Log.d(LOG_TAG, "CONNECT_RESULT (" + candidate + "): ok=" + ok + " detail=" + out.trim());
                    lastDetail = out.trim();

                    if (ok) {
                        // Allow Wireless ADB's TLS handshake up to ~1.4s to transition offline -> device
                        // before declaring the entry genuinely stale and disconnecting it.
                        Set<String> localIps = getAllLocalIpv4s(appContext);
                        String verified = null;
                        for (int checkTry = 0; checkTry < 4; checkTry++) {
                            String devCheck = runQuickAdbCommand("devices", 3);
                            verified = parseAlreadyConnectedTarget(devCheck, localIps);
                            if (verified != null) break;
                            if (devCheck.toLowerCase(Locale.ROOT).contains("unauthorized")) {
                                lastDetail = "failed to authenticate (unauthorized)";
                                break;
                            }
                            try { Thread.sleep(350L); } catch (InterruptedException ie) { break; }
                        }
                        if (verified != null) {
                            connectedTarget = verified;
                            break;
                        }
                        // Stale offline/unauthorized entry -> disconnect and try next candidate
                        runQuickAdbCommand("disconnect " + candidate, 2);
                    }
                }

                if (connectedTarget != null) {
                    cancelDiscoveryTimeout();
                    sState = State.CONNECTED;
                    sLastErrorReason = "";
                    stopDiscovery();
                    cancelNotification(appContext);
                    setPaired(appContext, true);
                    sConnectedTarget = connectedTarget;
                    int colon = connectedTarget.lastIndexOf(':');
                    if (colon > 0 && colon < connectedTarget.length() - 1) {
                        try {
                            saveLastConnectTarget(appContext, connectedTarget.substring(0, colon),
                                Integer.parseInt(connectedTarget.substring(colon + 1)));
                        } catch (NumberFormatException ignored) {}
                    } else {
                        saveLastConnectTarget(appContext, host, port);
                    }
                    writeTargetPort(appContext, connectedTarget);
                    long now = System.currentTimeMillis();
                    if (prevState != State.CONNECTED && (now - sLastConnectedToastMs) > 10_000L) {
                        sLastConnectedToastMs = now;
                        notifySuccess(appContext, "Wireless ADB: Connected (" + connectedTarget + ")");
                    }
                    notifyStateChanged(appContext);
                    StudioNativeAuthority.selfElevateAllPrivileges(appContext);

                    try {
                        ProcessBuilder grantPb = new ProcessBuilder(
                            TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c",
                            "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\""
                                + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "\"; \""
                                + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" -s " + connectedTarget
                                + " shell pm grant " + appContext.getPackageName()
                                + " android.permission.WRITE_SECURE_SETTINGS");
                        configureTermuxProcessEnv(grantPb);
                        runProcessWithTimeout(grantPb, 8_000L);
                        StudioPrefsManager.notifyConfigChanged();
                    } catch (Throwable ignored) {}
                } else {
                    String lowerDetail = lastDetail.toLowerCase(Locale.ROOT);
                    String detail = lastDetail;
                    if (timedOutAll) detail = "connection timed out";
                    else if (detail.isEmpty() || lowerDetail.contains("refused") || lowerDetail.contains("failed to authenticate") || lowerDetail.contains("unauthorized")) {
                        detail = "pairing required (hold ADB icon to pair)";
                    } else if (detail.length() > 100) {
                        detail = detail.substring(0, 100);
                    }
                    sLastErrorReason = detail;
                    // Keep scanning silently during background auto-reconnect so a newly discovered
                    // rotated port can still connect without spamming error toasts.
                    if (sState != State.PAIRING_CODE_NEEDED && sState != State.PAIRING) {
                        if (sInteractiveSession) {
                            sState = State.ERROR;
                            StudioErrorLogManager.getInstance(appContext).record(
                                StudioErrorLogManager.Severity.MEDIUM, "adb", "Wireless ADB failed: " + detail);
                            notifyStateChanged(appContext);
                            notifyError(appContext, "Wireless ADB: Can't connect — " + detail);
                        } else {
                            sState = State.SCANNING_BEACONS;
                            notifyStateChanged(appContext);
                        }
                    }
                }
            } catch (Throwable t) {
                sLastErrorReason = t.getMessage() != null ? t.getMessage() : "unexpected error";
                sState = State.ERROR;
                notifyStateChanged(appContext);
                notifyError(appContext, "Wireless ADB: Can't connect — " + sLastErrorReason);
            } finally {
                sConnectInFlight.set(false);
                if (sState == State.CONNECTED) {
                    cancelNotification(appContext);
                }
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
        mainHandler().post(() -> Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show());
    }

    private static void notifyError(@NonNull Context context, String msg) {
        sState = State.ERROR;
        Context appContext = context.getApplicationContext();
        mainHandler().post(() -> Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show());
    }

    public static void cancelNotification(@NonNull Context context) {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable ignored) {}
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
                sAdbExecutor.execute(() -> {
                    android.os.PowerManager pm = (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
                    android.os.PowerManager.WakeLock wakeLock = pm != null
                        ? pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Termux:WirelessAdbPair")
                        : null;
                    if (wakeLock != null) wakeLock.acquire(25_000L);
                    try {
                        submitPairingCodeBlocking(context, cleanCode);
                    } finally {
                        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
                        pendingResult.finish();
                    }
                });
            }
        }
    }
}
