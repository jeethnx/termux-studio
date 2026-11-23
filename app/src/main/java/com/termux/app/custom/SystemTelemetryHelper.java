package com.termux.app.custom;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Build;
import android.provider.Settings;

import androidx.annotation.NonNull;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;

import rikka.shizuku.Shizuku;

/**
 * Live system telemetry used by the Welcome HUD status icons (Wi-Fi, ADB, Shizuku, VPN) and
 * native environment helpers for Termux Charcoal &amp; Teal.
 */
public final class SystemTelemetryHelper {

    private static final String LOG_TAG = "SystemTelemetryHelper";

    public static final String TERMUX_HOME_PATH = TermuxConstants.TERMUX_HOME_DIR_PATH;
    public static final String PROOT_DISTRO_BIN = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/proot-distro";
    public static final String PROOT_ROOTFS_DIR = TermuxConstants.TERMUX_VAR_PREFIX_DIR_PATH + "/lib/proot-distro/installed-rootfs";

    /** Hidden {@link Settings.Global} key for Android 11+ wireless debugging. */
    public static final String SETTINGS_GLOBAL_ADB_WIFI_ENABLED = "adb_wifi_enabled";

    public enum ShizukuState {
        ACTIVE,
        PERMISSION_NEEDED,
        INACTIVE
    }

    private SystemTelemetryHelper() {}

    /**
     * Touch {@code ~/.hushlogin} to silence the default plain-text MOTD in login shells without
     * deleting {@code $PREFIX/etc/motd}, preserving clean package upgrades.
     */
    public static void silenceLegacyMotd() {
        try {
            File homeDir = new File(TERMUX_HOME_PATH);
            if (!homeDir.exists() && !homeDir.mkdirs()) {
                Logger.logWarn(LOG_TAG, "Failed to create home directory for .hushlogin");
            } else {
                File hushlogin = new File(homeDir, ".hushlogin");
                if (!hushlogin.exists()) {
                    boolean created = hushlogin.createNewFile();
                    Logger.logDebug(LOG_TAG, "Created .hushlogin: " + created);
                }
            }

            // Also truncate /etc/motd and /etc/motd-playstore so nothing is ever dumped on boot
            File etcDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc");
            if (etcDir.exists()) {
                File motd = new File(etcDir, "motd");
                if (motd.exists() && motd.length() > 0) {
                    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(motd)) {
                        // truncated to 0 bytes
                    }
                }
                File motdPlaystore = new File(etcDir, "motd-playstore");
                if (motdPlaystore.exists() && motdPlaystore.length() > 0) {
                    try (java.io.FileOutputStream fos = new java.io.FileOutputStream(motdPlaystore)) {
                        // truncated to 0 bytes
                    }
                }
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to silence legacy MOTD: " + t.getMessage());
        }
    }



    /**
     * Wi-Fi icon: active when any connected network has {@link NetworkCapabilities#TRANSPORT_WIFI}.
     * All networks are scanned so that Wi-Fi is still reported while a VPN is the default network.
     */
    @SuppressWarnings("deprecation")
    public static boolean isWifiActive(@NonNull Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (hasTransport(cm, cm.getActiveNetwork(), NetworkCapabilities.TRANSPORT_WIFI))
                    return true;
                for (Network network : cm.getAllNetworks()) {
                    if (hasTransport(cm, network, NetworkCapabilities.TRANSPORT_WIFI))
                        return true;
                }
            } else {
                NetworkInfo info = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
                return info != null && info.isConnected();
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Error checking Wi-Fi state: " + t.getMessage());
        }
        return false;
    }

    /** VPN icon: active when a network with {@link NetworkCapabilities#TRANSPORT_VPN} is active. */
    @SuppressWarnings("deprecation")
    public static boolean isVpnActive(@NonNull Context context) {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (hasTransport(cm, cm.getActiveNetwork(), NetworkCapabilities.TRANSPORT_VPN))
                    return true;
                for (Network network : cm.getAllNetworks()) {
                    if (hasTransport(cm, network, NetworkCapabilities.TRANSPORT_VPN))
                        return true;
                }
            } else {
                NetworkInfo activeInfo = cm.getActiveNetworkInfo();
                return activeInfo != null && activeInfo.isConnected() && activeInfo.getType() == ConnectivityManager.TYPE_VPN;
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Error checking VPN state: " + t.getMessage());
        }
        return false;
    }

    private static boolean hasTransport(@NonNull ConnectivityManager cm, Network network, int transport) {
        if (network == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        return caps != null && caps.hasTransport(transport);
    }



    /** USB debugging ({@link Settings.Global#ADB_ENABLED}). */
    public static boolean isUsbDebuggingEnabled(@NonNull Context context) {
        return getGlobalInt(context.getContentResolver(), Settings.Global.ADB_ENABLED) == 1;
    }

    /** Wireless debugging ({@code adb_wifi_enabled}, Android 11+). */
    public static boolean isWirelessDebuggingEnabled(@NonNull Context context) {
        return getGlobalInt(context.getContentResolver(), SETTINGS_GLOBAL_ADB_WIFI_ENABLED) == 1;
    }

    /** ADB icon: active when USB debugging OR wireless debugging is enabled. */
    public static boolean isAdbEnabled(@NonNull Context context) {
        return isUsbDebuggingEnabled(context) || isWirelessDebuggingEnabled(context);
    }

    private static int getGlobalInt(@NonNull ContentResolver cr, @NonNull String name) {
        try {
            return Settings.Global.getInt(cr, name, 0);
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "Failed reading Settings.Global." + name + ": " + t.getMessage());
            return 0;
        }
    }



    /** Query Shizuku binder and permission state safely with graceful fallback. */
    @NonNull
    public static ShizukuState getShizukuState() {
        try {
            if (!Shizuku.pingBinder()) {
                return ShizukuState.INACTIVE;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                return ShizukuState.ACTIVE;
            } else {
                return ShizukuState.PERMISSION_NEEDED;
            }
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "Shizuku not available: " + t.getMessage());
            return ShizukuState.INACTIVE;
        }
    }

    /** Shizuku icon: active when the binder is alive AND permission is granted. */
    public static boolean isShizukuActive() {
        return getShizukuState() == ShizukuState.ACTIVE;
    }

    /** Get Shizuku UID safely (typically 2000 for ADB shell, 0 for root). */
    public static int getShizukuUid() {
        try {
            if (Shizuku.pingBinder()) {
                return Shizuku.getUid();
            }
        } catch (Throwable ignored) {}
        return -1;
    }



    public static boolean isProotDistroInstalled() {
        try {
            return new File(PROOT_DISTRO_BIN).exists();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Verify whether the proot-distro binary exists and the given distro rootfs is installed. */
    public static boolean isDistroInstalled(String distro) {
        if (distro == null || CharcoalPreferences.DISTRO_NATIVE.equalsIgnoreCase(distro)) return true;
        try {
            File rootfs = new File(PROOT_ROOTFS_DIR, distro.toLowerCase());
            return isProotDistroInstalled() && rootfs.isDirectory();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Error checking distro installation: " + t.getMessage());
            return false;
        }
    }
}
