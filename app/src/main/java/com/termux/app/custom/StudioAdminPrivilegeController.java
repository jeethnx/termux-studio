package com.termux.app.custom;

import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * One-tap Device Admin privilege launcher &amp; in-app revocation controller.
 *
 * <ul>
 *   <li>When Device Admin is <b>inactive</b>: tapping the blank HUD admin pill immediately
 *       launches Android's one-time native <i>Activate device admin app</i> prompt
 *       ({@link DevicePolicyManager#ACTION_ADD_DEVICE_ADMIN}).</li>
 *   <li>When Device Admin is <b>active</b>: tapping the lit HUD admin pill opens a simple,
 *       curved Material 3 control dialog with a one-tap <b>Revoke Admin Privileges</b> button
 *       that revokes Device Admin directly inside the app via
 *       {@link DevicePolicyManager#removeActiveAdmin(ComponentName)}.</li>
 * </ul>
 */
public final class StudioAdminPrivilegeController {

    public static final String ACTION_ADMIN_STATE_CHANGED = "com.termux.studio.ACTION_ADMIN_CHANGED";
    public static final int REQUEST_CODE_DEVICE_ADMIN = 8842;

    private StudioAdminPrivilegeController() {}

    public static boolean isAdminActive(@NonNull Context context) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm == null) return false;
            return dpm.isAdminActive(StudioDeviceAdminReceiver.getComponentName(context));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Primary click handler for the separate blank HUD Admin button:
     * <ul>
     *   <li>Inactive &rarr; One-tap immediate launch of native Device Admin grant dialog.</li>
     *   <li>Active &rarr; Opens curved M3 Admin dialog with one-tap in-app Revoke.</li>
     * </ul>
     */
    public static void onBlankAdminButtonClicked(@NonNull Activity activity,
                                                 @Nullable Runnable onStateChanged) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (isAdminActive(activity)) {
            showAdminControlDialog(activity, onStateChanged);
        } else {
            launchOneTapAdminGrant(activity, onStateChanged);
        }
    }

    /**
     * Immediately launches the native Android one-tap {@link DevicePolicyManager#ACTION_ADD_DEVICE_ADMIN}
     * prompt. On Android 13+ sideloaded installs, opportunistically unlocks Restricted Settings via
     * Shizuku/ADB in the background if available so the system "Activate" button is never greyed out.
     */
    public static void launchOneTapAdminGrant(@NonNull Activity activity,
                                              @Nullable Runnable onStateChanged) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            && StudioSystemBridge.isShizukuAvailable()) {
            final Context appCtx = activity.getApplicationContext();
            final String pkg = activity.getPackageName();
            new Thread(() -> {
                try {
                    StudioNativeAuthority.executeElevationCommandsSync(appCtx,
                        new String[]{"cmd appops set " + pkg + " ACCESS_RESTRICTED_SETTINGS allow"});
                } catch (Throwable ignored) {}
            }, "studio-admin-unrestrict").start();
        }

        try {
            ComponentName adminComp = StudioDeviceAdminReceiver.getComponentName(activity);
            Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
            intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComp);
            intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Grant one-tap Device Admin authority to Termux Studio. You can revoke these privileges anytime with a single tap from inside Termux Studio.");
            activity.startActivityForResult(intent, REQUEST_CODE_DEVICE_ADMIN);
        } catch (Throwable t) {
            showRestrictedOrFallbackDialog(activity, onStateChanged, t.getMessage());
        }
    }

    /**
     * Revokes Device Admin privileges immediately from within the app without leaving Termux Studio.
     */
    public static boolean revokeAdminPrivileges(@NonNull Context context) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm == null) return false;
            ComponentName comp = StudioDeviceAdminReceiver.getComponentName(context);
            if (!dpm.isAdminActive(comp)) return true;
            dpm.removeActiveAdmin(comp);
            broadcastAdminStateChanged(context);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void broadcastAdminStateChanged(@NonNull Context context) {
        try {
            Intent b = new Intent(ACTION_ADMIN_STATE_CHANGED);
            b.setPackage(context.getPackageName());
            context.sendBroadcast(b);
        } catch (Throwable ignored) {}
    }

    /**
     * Material 3 curved-corner dialog showing current Admin Privilege state with one-tap Grant or
     * one-tap In-App Revoke.
     */
    public static void showAdminControlDialog(@NonNull Activity activity,
                                              @Nullable Runnable onStateChanged) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        boolean active = isAdminActive(activity);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int padH = dp(activity, 22);
        box.setPadding(padH, dp(activity, 12), padH, dp(activity, 8));

        // Status Card
        LinearLayout statusCard = new LinearLayout(activity);
        statusCard.setOrientation(LinearLayout.VERTICAL);
        statusCard.setPadding(dp(activity, 16), dp(activity, 14), dp(activity, 16), dp(activity, 14));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(active ? ((palette.primary & 0x00FFFFFF) | 0x22000000) : 0xFF222730);
        cardBg.setCornerRadius(dp(activity, 20));
        cardBg.setStroke(dp(activity, 1), active ? palette.primary : 0xFF343C47);
        statusCard.setBackground(cardBg);

        TextView badge = new TextView(activity);
        badge.setText(active ? "● ADMIN PRIVILEGES ACTIVE" : "○ ADMIN PRIVILEGES INACTIVE");
        badge.setTextColor(active ? palette.primary : 0xFFB8C2CC);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        statusCard.addView(badge);

        TextView details = new TextView(activity);
        details.setText(active
            ? "Device Admin receiver is active (force-lock, camera guard, login watch, password policy). You can revoke Device Admin immediately below without opening Android Settings."
            : "Tap Activate Admin Privileges below to open Android's one-tap confirmation prompt. Once granted, return here anytime to revoke privileges in one tap.");
        details.setTextColor(0xFFD0D7DE);
        details.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        details.setPadding(0, dp(activity, 6), 0, 0);
        details.setLineSpacing(dp(activity, 2), 1.08f);
        statusCard.addView(details);
        box.addView(statusCard);

        // Primary Pill Button (One-Tap Activate OR One-Tap In-App Revoke)
        Button primaryBtn = new Button(activity);
        primaryBtn.setAllCaps(false);
        primaryBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        primaryBtn.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable primaryBg = new GradientDrawable();
        primaryBg.setCornerRadius(dp(activity, 999));
        if (active) {
            primaryBtn.setText("Revoke Admin Privileges");
            primaryBtn.setTextColor(0xFFFFB4AB);
            primaryBg.setColor(0xFF3A1D21);
            primaryBg.setStroke(dp(activity, 1), 0xFFFF6B6B);
        } else {
            primaryBtn.setText("Activate Admin Privileges");
            primaryBtn.setTextColor(0xFF0E1114);
            primaryBg.setColor(palette.primary);
        }
        primaryBtn.setBackground(primaryBg);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 46));
        pLp.setMargins(0, dp(activity, 14), 0, dp(activity, 8));
        box.addView(primaryBtn, pLp);

        // Secondary Pill Row (Authority Dashboard + Restricted Settings helper on Android 13+ when inactive)
        LinearLayout secRow = new LinearLayout(activity);
        secRow.setOrientation(LinearLayout.HORIZONTAL);
        secRow.setGravity(Gravity.CENTER_VERTICAL);

        Button authSuiteBtn = createSecondaryPill(activity, "Authority Suite");
        secRow.addView(authSuiteBtn, new LinearLayout.LayoutParams(0, dp(activity, 40), 1f));

        if (!active && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            View gap = new View(activity);
            secRow.addView(gap, new LinearLayout.LayoutParams(dp(activity, 8), 1));
            Button appInfoBtn = createSecondaryPill(activity, "Allow Restricted");
            appInfoBtn.setOnClickListener(v -> {
                try {
                    Intent info = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(info);
                } catch (Throwable ignored) {}
            });
            secRow.addView(appInfoBtn, new LinearLayout.LayoutParams(0, dp(activity, 40), 1f));
        }
        box.addView(secRow);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
        b.setTitle("Admin Privileges")
            .setView(box)
            .setNegativeButton("Close", null);
        AlertDialog dlg = StudioDialogHelper.showThemedDialog(activity, b);

        primaryBtn.setOnClickListener(v -> {
            dlg.dismiss();
            if (active) {
                boolean revoked = revokeAdminPrivileges(activity);
                Toast.makeText(activity,
                    revoked ? "Admin privileges revoked" : "Unable to revoke Admin privileges",
                    Toast.LENGTH_SHORT).show();
                v.postDelayed(() -> {
                    if (onStateChanged != null) onStateChanged.run();
                }, 250L);
                if (onStateChanged != null) onStateChanged.run();
            } else {
                launchOneTapAdminGrant(activity, onStateChanged);
            }
        });

        authSuiteBtn.setOnClickListener(v -> {
            dlg.dismiss();
            StudioNativeAuthority.showAuthorityDashboardDialog(activity);
        });
    }

    private static void showRestrictedOrFallbackDialog(@NonNull Activity activity,
                                                       @Nullable Runnable onStateChanged,
                                                       @Nullable String errorMsg) {
        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
        b.setTitle("Enable Admin Prompt")
            .setMessage("Android blocked direct Device Admin activation"
                + (errorMsg != null ? " (" + errorMsg + ")" : "")
                + ".\n\nOn Android 13+, open App Info → ⋮ menu → 'Allow restricted settings', then tap the blank Admin button again.")
            .setPositiveButton("Open App Info", (d, w) -> {
                try {
                    activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + activity.getPackageName())));
                } catch (Throwable ignored) {}
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(activity, b);
        if (onStateChanged != null) onStateChanged.run();
    }

    @NonNull
    private static Button createSecondaryPill(@NonNull Context ctx, @NonNull String label) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        b.setTextColor(0xFFECEFF1);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF242A33);
        bg.setCornerRadius(dp(ctx, 999));
        bg.setStroke(dp(ctx, 1), 0xFF353D48);
        b.setBackground(bg);
        return b;
    }

    private static int dp(@NonNull Context ctx, int v) {
        return StudioThemeEngine.dpToPx(ctx, v);
    }
}
