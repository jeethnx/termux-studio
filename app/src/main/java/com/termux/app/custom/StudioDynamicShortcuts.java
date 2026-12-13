package com.termux.app.custom;

import android.content.Context;
import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.core.content.pm.ShortcutInfoCompat;
import androidx.core.content.pm.ShortcutManagerCompat;
import androidx.core.graphics.drawable.IconCompat;

import com.termux.R;
import com.termux.shared.logger.Logger;

import java.util.Arrays;
import java.util.List;

/**
 * Publishes dynamic launcher shortcuts (long-press app icon on Samsung One UI Home &amp; Pixel
 * Launcher) and supports pinning custom Termux Studio quick-actions to the home screen.
 */
public final class StudioDynamicShortcuts {

    private static final String LOG_TAG = "StudioDynamicShortcuts";

    private StudioDynamicShortcuts() {}

    /** Registers/refreshes Termux Studio's dynamic app shortcuts safely on API 25+. */
    public static void syncDynamicShortcuts(@NonNull Context context) {
        try {
            Context appCtx = context.getApplicationContext();
            ShortcutInfoCompat x11 = new ShortcutInfoCompat.Builder(appCtx, "studio_dyn_x11")
                .setShortLabel("Native X11")
                .setLongLabel("Launch Native X11 Desktop")
                .setIcon(IconCompat.createWithResource(appCtx, R.drawable.ic_ai_fullscreen))
                .setIntent(StudioQuickSettingsTiles.buildQuickActionIntent(appCtx, StudioQuickSettingsTiles.ACTION_LAUNCH_X11))
                .setRank(0)
                .build();

            ShortcutInfoCompat tunnels = new ShortcutInfoCompat.Builder(appCtx, "studio_dyn_tunnels")
                .setShortLabel("Port Tunnels")
                .setLongLabel("Local Port Forwarder & Tunnels")
                .setIcon(IconCompat.createWithResource(appCtx, R.drawable.ic_status_server))
                .setIntent(StudioQuickSettingsTiles.buildQuickActionIntent(appCtx, StudioQuickSettingsTiles.ACTION_OPEN_TUNNELS))
                .setRank(1)
                .build();

            ShortcutInfoCompat clipboard = new ShortcutInfoCompat.Builder(appCtx, "studio_dyn_clipboard")
                .setShortLabel("Clipboard")
                .setLongLabel("Clipboard History & Secret Guard")
                .setIcon(IconCompat.createWithResource(appCtx, R.drawable.ic_status_vault))
                .setIntent(StudioQuickSettingsTiles.buildQuickActionIntent(appCtx, StudioQuickSettingsTiles.ACTION_OPEN_CLIPBOARD))
                .setRank(2)
                .build();

            ShortcutInfoCompat vault = new ShortcutInfoCompat.Builder(appCtx, "studio_dyn_vault")
                .setShortLabel("Secret Vault")
                .setLongLabel("Open Secret Vault")
                .setIcon(IconCompat.createWithResource(appCtx, R.drawable.ic_status_vault))
                .setIntent(StudioQuickSettingsTiles.buildQuickActionIntent(appCtx, StudioQuickSettingsTiles.ACTION_OPEN_VAULT))
                .setRank(3)
                .build();

            List<ShortcutInfoCompat> list = Arrays.asList(x11, tunnels, clipboard, vault);
            ShortcutManagerCompat.setDynamicShortcuts(appCtx, list);
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "Dynamic shortcuts sync skipped: " + t.getMessage());
        }
    }

    /** Reports shortcut usage to Android's launcher ranking service (Samsung One UI &amp; Pixel Launcher). */
    public static void reportQuickActionUsed(@NonNull Context context, @NonNull String quickAction) {
        String id;
        switch (quickAction) {
            case StudioQuickSettingsTiles.ACTION_LAUNCH_X11: id = "studio_dyn_x11"; break;
            case StudioQuickSettingsTiles.ACTION_OPEN_TUNNELS: id = "studio_dyn_tunnels"; break;
            case StudioQuickSettingsTiles.ACTION_OPEN_CLIPBOARD: id = "studio_dyn_clipboard"; break;
            case StudioQuickSettingsTiles.ACTION_OPEN_VAULT: id = "studio_dyn_vault"; break;
            default: return;
        }
        try {
            ShortcutManagerCompat.reportShortcutUsed(context.getApplicationContext(), id);
        } catch (Throwable ignored) {}
    }

    /** Pins a quick-action shortcut to the user's home screen when supported by the launcher. */
    public static boolean requestPinQuickAction(@NonNull Context context,
                                                @NonNull String id,
                                                @NonNull String label,
                                                int iconResId,
                                                @NonNull String quickAction) {
        try {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false;
            Intent intent = StudioQuickSettingsTiles.buildQuickActionIntent(context, quickAction);
            ShortcutInfoCompat info = new ShortcutInfoCompat.Builder(context, id)
                .setShortLabel(label)
                .setIcon(IconCompat.createWithResource(context, iconResId))
                .setIntent(intent)
                .build();
            return ShortcutManagerCompat.requestPinShortcut(context, info, null);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Pin shortcut failed: " + t.getMessage());
            return false;
        }
    }
}
