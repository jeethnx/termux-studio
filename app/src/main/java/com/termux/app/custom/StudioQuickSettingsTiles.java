package com.termux.app.custom;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

import androidx.annotation.NonNull;

import com.termux.app.TermuxActivity;

/**
 * Native Android Quick Settings {@link TileService} tiles for Termux Studio:
 * <ul>
 *   <li>{@link ProxyShieldTile} — 1-tap toggle for the built-in Protective Proxy.</li>
 *   <li>{@link NativeX11Tile} — 1-tap launch for the Native X11 desktop display.</li>
 *   <li>{@link PrivilegeShellTile} — live Shizuku / Wireless ADB status &amp; 1-tap connect.</li>
 * </ul>
 * Uses {@code startActivityAndCollapse(PendingIntent)} on Android 14+ (API 34+) for full Samsung
 * One UI 6–8 and Google Pixel Android 14–16 compatibility.
 */
public final class StudioQuickSettingsTiles {

    public static final String EXTRA_STUDIO_QUICK_ACTION = "com.termux.studio.QUICK_ACTION";
    public static final String ACTION_LAUNCH_X11 = "launch_x11";
    public static final String ACTION_OPEN_PRIVILEGE = "open_privilege";
    public static final String ACTION_OPEN_DOCTOR = "open_doctor";
    public static final String ACTION_OPEN_TUNNELS = "open_tunnels";
    public static final String ACTION_OPEN_CLIPBOARD = "open_clipboard";
    public static final String ACTION_OPEN_VAULT = "open_vault";

    private StudioQuickSettingsTiles() {}

    @NonNull
    public static Intent buildQuickActionIntent(@NonNull Context context, @NonNull String quickAction) {
        Intent intent = new Intent(context, TermuxActivity.class);
        intent.setAction(Intent.ACTION_VIEW);
        intent.putExtra(EXTRA_STUDIO_QUICK_ACTION, quickAction);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return intent;
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private static void launchActivityFromTile(@NonNull TileService service, @NonNull Intent intent, int requestCode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            PendingIntent pi = PendingIntent.getActivity(
                service,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );
            service.startActivityAndCollapse(pi);
        } else {
            service.startActivityAndCollapse(intent);
        }
    }

    /** Quick Settings tile to toggle Termux Studio's built-in Protective Proxy on/off. */
    public static final class ProxyShieldTile extends TileService {
        @Override
        public void onStartListening() {
            super.onStartListening();
            refreshTile();
        }

        @Override
        public void onClick() {
            super.onClick();
            Context appCtx = getApplicationContext();
            boolean currentlyEnabled = StudioPrefsManager.isProxyTunnelEnabled(appCtx);
            boolean next = !currentlyEnabled;
            StudioPrefsManager.getSharedPreferences(appCtx).edit()
                .putBoolean(StudioPrefsManager.KEY_STUDIO_PROXY_TUNNEL_ENABLED, next)
                .apply();
            StudioPrefsManager.notifyConfigChanged();
            StudioProtectiveProxyServer.ensureRunningIfEnabledAsync(appCtx);
            refreshTile();
        }

        private void refreshTile() {
            Tile tile = getQsTile();
            if (tile == null) return;
            Context appCtx = getApplicationContext();
            boolean enabled = StudioPrefsManager.isProxyTunnelEnabled(appCtx);
            StudioProtectiveProxyServer srv = StudioProtectiveProxyServer.getInstance(appCtx);
            tile.setState(enabled ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            tile.setLabel("Studio Proxy");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.setSubtitle(enabled
                    ? (srv.isRunning() ? (srv.getBlockedCount() + " blocked") : "Starting…")
                    : "Off");
            }
            tile.updateTile();
        }
    }

    /** Quick Settings tile to launch Termux Studio's built-in Native X11 display. */
    public static final class NativeX11Tile extends TileService {
        @Override
        public void onStartListening() {
            super.onStartListening();
            Tile tile = getQsTile();
            if (tile == null) return;
            boolean launching = NativeX11Launcher.isLaunching();
            tile.setState(launching ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            tile.setLabel("Termux X11");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.setSubtitle(launching ? "Launching…" : "Tap to open");
            }
            tile.updateTile();
        }

        @Override
        public void onClick() {
            super.onClick();
            Intent intent = buildQuickActionIntent(this, ACTION_LAUNCH_X11);
            launchActivityFromTile(this, intent, 7101);
        }
    }

    /** Quick Settings tile displaying live Shizuku / Wireless ADB rish status with 1-tap connect. */
    public static final class PrivilegeShellTile extends TileService {
        @Override
        public void onStartListening() {
            super.onStartListening();
            refreshTile();
        }

        @Override
        public void onClick() {
            super.onClick();
            if (StudioPhantomKillerManager.isShizukuReady()) {
                refreshTile();
                launchActivityFromTile(this, buildQuickActionIntent(this, ACTION_OPEN_DOCTOR), 7102);
            } else {
                WirelessAdbEngine.autoConnectIfPossible(getApplicationContext());
                launchActivityFromTile(this, buildQuickActionIntent(this, ACTION_OPEN_PRIVILEGE), 7103);
            }
        }

        private void refreshTile() {
            Tile tile = getQsTile();
            if (tile == null) return;
            boolean shizuku = StudioPhantomKillerManager.isShizukuReady();
            String adbTarget = WirelessAdbEngine.getConnectedTarget();
            boolean adb = adbTarget != null && !adbTarget.isEmpty();
            tile.setState((shizuku || adb) ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            tile.setLabel("Studio rish");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (shizuku) tile.setSubtitle("Shizuku Ready");
                else if (adb) tile.setSubtitle("Wireless ADB");
                else tile.setSubtitle("Tap to connect");
            }
            tile.updateTile();
        }
    }
}
