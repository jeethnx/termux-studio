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

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Seamless Wireless ADB pairing and auto-connect engine.
 * <p>
 * Combines three parallel discovery mechanisms so Wireless Debugging beacons are found reliably
 * across Android 11-17 and OEM Wi-Fi stacks (including Samsung One UI):
 * <ol>
 *   <li>Existing {@code adb devices} session check + {@code service.adb.tls.port} / last-port TCP probe.</li>
 *   <li>Android {@link NsdManager} with a held {@link WifiManager.MulticastLock}, normalized
 *       service-type matching, local Wi-Fi IPv4 prioritization, and tracked API 34+
 *       {@code ServiceInfoCallback} with automatic legacy {@code resolveService} fallback.</li>
 *   <li>Active {@code adb mdns services} polling ({@code ADB_MDNS_OPENSCREEN=1}) as a native
 *       mDNS listener when Android NSD is throttled or filtered.</li>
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

    private static final String PREF_LAST_CONNECT_HOST = "wireless_adb_last_connect_host";
    private static final String PREF_LAST_CONNECT_PORT = "wireless_adb_last_connect_port";

    private static volatile State sState = State.IDLE;
    private static NsdManager sNsdManager;
    private static NsdManager.DiscoveryListener sPairingDiscoveryListener;
    private static NsdManager.DiscoveryListener sConnectDiscoveryListener;
    private static WifiManager.MulticastLock sMulticastLock;

    private static final Object sCallbackLock = new Object();
    private static final List<Object> sActiveServiceCallbacks = new ArrayList<>();
    private static final Set<String> sResolvingServices = Collections.synchronizedSet(new HashSet<>());
    private static final AtomicInteger sDiscoveryGeneration = new AtomicInteger(0);
    private static final AtomicBoolean sConnectInFlight = new AtomicBoolean(false);

    private static volatile String sPairingHost;
    private static volatile int sPairingPort = -1;
    private static volatile String sConnectHost;
    private static volatile int sConnectPort = -1;

    private static volatile String sConnectedTarget = null;
    private static volatile String sLastErrorReason = "";
    private static volatile long sLastConnectedToastMs = 0L;

    private static volatile Handler sMainHandler;
    private static Runnable sDiscoveryTimeoutRunnable;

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

    private static final ExecutorService sAdbExecutor = Executors.newSingleThreadExecutor();
    private static final ExecutorService sProbeExecutor = Executors.newCachedThreadPool();

    /** Parsed endpoint from {@code adb mdns services} or NSD. */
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
                return paired ? "Connecting (searching for Wireless Debugging)..." : "Searching for Wireless Debugging...";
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
                    sLastErrorReason = "No Wireless Debugging beacon found — toggle Wireless debugging off/on or hold ADB icon";
                }
                sState = State.ERROR;
                stopDiscovery();
                notifyStateChanged(appContext);
                Toast.makeText(appContext, "Wireless ADB: Can't connect — " + sLastErrorReason, Toast.LENGTH_LONG).show();
            }
        };
        mainHandler().postDelayed(sDiscoveryTimeoutRunnable, 20_000L);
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
                    String cmd = "unset LD_PRELOAD; \"" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" disconnect " + prevTarget;
                    ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
                    configureTermuxProcessEnv(pb);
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
        sConnectInFlight.set(false);

        ensureNotificationChannel(appContext);
        startAllDiscovery(appContext);
        scheduleDiscoveryTimeout(appContext);
        notifyStateChanged(appContext);

        if (showToast) {
            String msg;
            if (!wirelessOn) {
                msg = "Wireless ADB: Enable Wireless debugging (hold ADB icon to open)";
            } else if (!paired) {
                msg = "Wireless ADB: Searching beacons (hold ADB icon to pair with code)";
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
        sConnectInFlight.set(false);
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
                Toast.makeText(activity, "Wireless ADB: Waiting to pair — enable Wireless debugging or tap Pair with code", Toast.LENGTH_LONG).show();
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
                Toast.makeText(activity, "Wireless ADB: Waiting to pair — tap Pair device with pairing code", Toast.LENGTH_LONG).show();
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
                stopDiscovery();
                sConnectedTarget = null;
                sConnectInFlight.set(false);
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
     * prioritizing entries whose IPv4 address matches {@code localWifiIp} or loopback.
     */
    @NonNull
    public static List<DiscoveredEndpoint> parseMdnsServicesOutput(@Nullable String output,
                                                                   @Nullable String localWifiIp) {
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
            boolean isLocal = (localWifiIp != null && localWifiIp.equals(host))
                || "127.0.0.1".equals(host);
            if (isLocal) {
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

    /** Parses {@code adb devices} output and returns an already-online TCP Wireless ADB target if present. */
    @Nullable
    public static String parseAlreadyConnectedTarget(@Nullable String adbDevicesOutput,
                                                     @Nullable String localWifiIp) {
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
            boolean isTcp = serial.contains(":") || serial.contains("_adb-tls-connect._tcp");
            if (!isTcp) continue;
            if (localWifiIp != null && serial.startsWith(localWifiIp + ":")) return serial;
            if (serial.startsWith("127.0.0.1:")) return serial;
            if (firstOnline == null) firstOnline = serial;
        }
        return firstOnline;
    }

    /* ---------------------------------------------------------------------------------------- */
    /* Multi-Strategy Discovery (NSD + MulticastLock + adb mdns services + Local Port Probe)    */
    /* ---------------------------------------------------------------------------------------- */

    private static synchronized void startAllDiscovery(@NonNull Context context) {
        final Context appContext = context.getApplicationContext();
        stopDiscovery();
        final int gen = sDiscoveryGeneration.incrementAndGet();

        acquireMulticastLock(appContext);
        startNsdDiscovery(appContext, gen);
        startActiveBeaconProbes(appContext, gen);
    }

    private static synchronized void stopDiscovery() {
        sDiscoveryGeneration.incrementAndGet();
        stopNsdDiscovery();
        releaseMulticastLock();
        sResolvingServices.clear();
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

        try {
            sNsdManager.discoverServices(SERVICE_TYPE_PAIRING_BASE, NsdManager.PROTOCOL_DNS_SD, sPairingDiscoveryListener);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed starting NSD pairing discovery: " + t.getMessage());
        }
        try {
            sNsdManager.discoverServices(SERVICE_TYPE_CONNECT_BASE, NsdManager.PROTOCOL_DNS_SD, sConnectDiscoveryListener);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed starting NSD connect discovery: " + t.getMessage());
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
     * Runs fast parallel probes alongside NSD:
     * 1. Checks if {@code adb devices} is already connected.
     * 2. Probes {@code service.adb.tls.port} and last-known connect port on localhost / local Wi-Fi IP.
     * 3. Polls {@code adb mdns services} (openscreen native mDNS) every 1.5s while scanning.
     */
    private static void startActiveBeaconProbes(@NonNull Context appContext, final int gen) {
        sProbeExecutor.execute(() -> {
            final String localIp = getLocalWifiIpv4(appContext);

            // 1. Fast check: is adb already connected to this device?
            File adbBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb");
            if (adbBin.canExecute() && sDiscoveryGeneration.get() == gen && sState != State.CONNECTED) {
                String devicesOut = runQuickAdbCommand("devices", 5);
                String already = parseAlreadyConnectedTarget(devicesOut, localIp);
                if (already != null && sDiscoveryGeneration.get() == gen) {
                    Logger.logInfo(LOG_TAG, "Wireless ADB already connected: " + already);
                    markAlreadyConnected(appContext, already);
                    return;
                }
            }

            // 2. Fast probe: system property service.adb.tls.port or cached last-known port
            if (sDiscoveryGeneration.get() == gen && sState != State.CONNECTED) {
                int sysPort = readSystemTlsPort();
                if (sysPort > 1024 && sysPort <= 65535) {
                    String probeHost = localIp != null ? localIp : "127.0.0.1";
                    if (isTcpPortOpen("127.0.0.1", sysPort, 350)) {
                        Logger.logInfo(LOG_TAG, "Detected live Wireless ADB via service.adb.tls.port=" + sysPort);
                        handleResolvedEndpoint(appContext, probeHost, sysPort, false);
                        return;
                    }
                }
                String cachedHost = StudioPrefsManager.getSharedPreferences(appContext)
                    .getString(PREF_LAST_CONNECT_HOST, null);
                int cachedPort = StudioPrefsManager.getSharedPreferences(appContext)
                    .getInt(PREF_LAST_CONNECT_PORT, -1);
                if (cachedPort > 1024 && cachedPort <= 65535 && cachedHost != null && !cachedHost.isEmpty()
                    && (localIp == null || localIp.equals(cachedHost) || "127.0.0.1".equals(cachedHost))) {
                    if (isTcpPortOpen(cachedHost, cachedPort, 350)) {
                        Logger.logInfo(LOG_TAG, "Detected live Wireless ADB on cached port " + cachedHost + ":" + cachedPort);
                        handleResolvedEndpoint(appContext, cachedHost, cachedPort, false);
                        return;
                    }
                }
            }

            // 3. Poll native `adb mdns services` (catches both pairing & connect beacons if NSD misses)
            if (!adbBin.canExecute()) return;
            runQuickAdbCommand("start-server", 6);
            for (int attempt = 0; attempt < 12; attempt++) {
                if (sDiscoveryGeneration.get() != gen) return;
                if (sState == State.CONNECTED || sState == State.PAIRING) return;
                String mdnsOut = runQuickAdbCommand("mdns services", 4);
                List<DiscoveredEndpoint> endpoints = parseMdnsServicesOutput(mdnsOut, localIp);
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
                if (!name.startsWith("wlan") && !name.startsWith("wifi") && !name.startsWith("eth")) continue;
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

        // If multiple Android devices advertise Wireless ADB on the same Wi-Fi network,
        // ignore other devices when we know this device's own local Wi-Fi IPv4.
        String localIp = getLocalWifiIpv4(appContext);
        if (localIp != null && !localIp.equals(host) && !"127.0.0.1".equals(host)) {
            Logger.logDebug(LOG_TAG, "Skipping remote LAN Wireless ADB beacon " + host + ":" + port
                + " (local Wi-Fi IP is " + localIp + ")");
            return;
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
    private static String pickIpv4Address(@NonNull NsdServiceInfo resolvedInfo, @Nullable String preferredLocalIp) {
        String firstIpv4 = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                for (InetAddress addr : resolvedInfo.getHostAddresses()) {
                    if (addr instanceof Inet4Address) {
                        String ip = addr.getHostAddress();
                        if (ip != null && !ip.isEmpty()) {
                            if (preferredLocalIp != null && preferredLocalIp.equals(ip)) return ip;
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

        final String localIp = getLocalWifiIpv4(appContext);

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
                            resolveServiceLegacy(appContext, serviceInfo, isPairing, gen, key, localIp);
                        }
                    }

                    @Override
                    public void onServiceUpdated(@NonNull NsdServiceInfo updated) {
                        if (sDiscoveryGeneration.get() != gen) {
                            unregisterSingleCallback(this);
                            return;
                        }
                        String ipv4 = pickIpv4Address(updated, localIp);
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

        resolveServiceLegacy(appContext, serviceInfo, isPairing, gen, key, localIp);
    }

    @SuppressWarnings("deprecation")
    private static void resolveServiceLegacy(@NonNull Context appContext,
                                             @NonNull NsdServiceInfo serviceInfo,
                                             boolean isPairing,
                                             final int gen,
                                             @NonNull String key,
                                             @Nullable String localIp) {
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
                    String ipv4 = pickIpv4Address(resolvedInfo, localIp);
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

    /** Runs a quick non-interactive {@code adb <args>} command and returns stdout+stderr. */
    @NonNull
    private static String runQuickAdbCommand(@NonNull String adbArgs, long timeoutSec) {
        try {
            File adbBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb");
            if (!adbBin.canExecute()) return "";
            String cmd = "unset LD_PRELOAD; \"" + adbBin.getAbsolutePath() + "\" " + adbArgs;
            ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
            configureTermuxProcessEnv(pb);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try { p.getOutputStream().close(); } catch (Throwable ignored) {}
            String out = readStream(p.getInputStream());
            waitForTimeout(p, timeoutSec);
            return out;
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
        pb.environment().put("ANDROID_USER_HOME", TermuxConstants.TERMUX_HOME_DIR_PATH + "/.android");
        pb.environment().put("ADB_MDNS_OPENSCREEN", "1");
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
                sConnectInFlight.set(false);
                notifySuccess(appContext, "Successfully paired with Wireless ADB!");
                if (sConnectHost != null && sConnectPort > 0) {
                    connectAdbAsync(appContext, sConnectHost, sConnectPort);
                } else {
                    sState = State.CONNECTING;
                    notifyStateChanged(appContext);
                    startAllDiscovery(appContext);
                    scheduleDiscoveryTimeout(appContext);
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
    }

    private static void connectAdbAsync(@NonNull Context context, String host, int port) {
        final Context appContext = context.getApplicationContext();
        final String target = host + ":" + port;
        if (sState == State.CONNECTED && target.equals(sConnectedTarget)) return;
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
                String lowerOut = out.toLowerCase(Locale.ROOT);
                boolean success = done
                    && (lowerOut.contains("connected to ") || lowerOut.contains("already connected to "))
                    && !lowerOut.contains("failed to connect")
                    && !lowerOut.contains("cannot connect")
                    && !lowerOut.contains("refused");
                android.util.Log.d(LOG_TAG, "CONNECT_RESULT: success=" + success + " detail=" + out.trim());

                if (success) {
                    cancelDiscoveryTimeout();
                    sState = State.CONNECTED;
                    sLastErrorReason = "";
                    stopDiscovery();
                    cancelNotification(appContext);
                    setPaired(appContext, true);
                    sConnectedTarget = target;
                    saveLastConnectTarget(appContext, host, port);
                    writeTargetPort(appContext, target);
                    long now = System.currentTimeMillis();
                    if (prevState != State.CONNECTED && (now - sLastConnectedToastMs) > 10_000L) {
                        sLastConnectedToastMs = now;
                        notifySuccess(appContext, "Wireless ADB: Connected (" + target + ")");
                    }
                    notifyStateChanged(appContext);
                    StudioNativeAuthority.selfElevateAllPrivileges(appContext);

                    try {
                        ProcessBuilder grantPb = new ProcessBuilder(
                            TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c",
                            "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\""
                                + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "\"; \""
                                + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" -s " + target
                                + " shell pm grant " + appContext.getPackageName()
                                + " android.permission.WRITE_SECURE_SETTINGS");
                        configureTermuxProcessEnv(grantPb);
                        Process grantProc = grantPb.start();
                        try { grantProc.getOutputStream().close(); } catch (Throwable ignored) {}
                        waitForTimeout(grantProc, 10);
                        StudioPrefsManager.notifyConfigChanged();
                    } catch (Throwable ignored) {}
                } else {
                    String detail = out.trim();
                    if (!done) detail = "connection timed out";
                    else if (detail.isEmpty() || lowerOut.contains("refused") || lowerOut.contains("failed to authenticate")) {
                        detail = "pairing required (hold ADB icon to pair)";
                    } else if (detail.length() > 100) {
                        detail = detail.substring(0, 100);
                    }
                    sLastErrorReason = detail;
                    // If we are still actively scanning for a pairing beacon (user hasn't paired yet),
                    // don't kill pairing discovery — keep listening for _adb-tls-pairing._tcp!
                    if (sState != State.PAIRING_CODE_NEEDED && sState != State.PAIRING) {
                        sState = State.ERROR;
                        StudioErrorLogManager.getInstance(appContext).record(
                            StudioErrorLogManager.Severity.MEDIUM, "adb", "Wireless ADB failed: " + detail);
                        notifyStateChanged(appContext);
                        notifyError(appContext, "Wireless ADB: Can't connect — " + detail);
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

    private static boolean waitForTimeout(Process proc, long timeoutSec) {
        long start = System.currentTimeMillis();
        long limit = timeoutSec * 1000L;
        while (System.currentTimeMillis() - start < limit) {
            try {
                proc.exitValue();
                return true;
            } catch (IllegalThreadStateException e) {
                try { Thread.sleep(150); } catch (InterruptedException ignored) {}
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
