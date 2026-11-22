package com.termux.app.custom;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.logger.Logger;

import java.util.ArrayList;
import java.util.List;

/**
 * Quickstart Permissions flow:
 * <ul>
 *   <li>Keeps the global grayed-out {@link StudioLoadingOverlay} ({@link StudioLoadingOverlay#REASON_PERMISSIONS})
 *       visible while runtime &amp; system permission prompts are appearing and transitioning.</li>
 *   <li>Waits until every prompt has finished before hiding the loading overlay and showing the
 *       single conclusion popup.</li>
 *   <li>Never prompts for Device Admin here (Device Admin only triggers from Self-Elevate inside
 *       {@link StudioNativeAuthority}).</li>
 * </ul>
 */
public final class StudioPermissionWizard {

    private static final String LOG_TAG = "StudioPermissionWizard";
    public static final int REQUEST_CODE_QUICKSTART = 1001;

    public static volatile boolean sWizardActive = false;
    private static volatile boolean sWaitingForRuntimeResult = false;
    private static volatile boolean sStepScheduled = false;
    private static int sStep = 0;

    private static final Handler sHandler = new Handler(Looper.getMainLooper());

    private StudioPermissionWizard() {}

    public static void startFullPermissionFlow(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        sWizardActive = true;
        sWaitingForRuntimeResult = false;
        sStepScheduled = false;
        sStep = 0;

        // Show global grayed-out Loading... screen while Quickstart Permissions prompts run.
        StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_PERMISSIONS);

        // Silently run non-interactive ADB/Shizuku elevation in the background (no Device Admin popup).
        StudioNativeAuthority.selfElevateAllPrivileges(activity);

        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add("android.permission.POST_NOTIFICATIONS");
            perms.add(Manifest.permission.NEARBY_WIFI_DEVICES);
            perms.add(Manifest.permission.READ_MEDIA_IMAGES);
            perms.add(Manifest.permission.READ_MEDIA_VIDEO);
            perms.add(Manifest.permission.READ_MEDIA_AUDIO);
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT);
            perms.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        perms.add(Manifest.permission.CAMERA);
        perms.add(Manifest.permission.RECORD_AUDIO);
        perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        perms.add(Manifest.permission.READ_PHONE_STATE);
        if (Build.VERSION.SDK_INT >= 29) {
            perms.add(Manifest.permission.ACTIVITY_RECOGNITION);
        }

        List<String> toRequest = new ArrayList<>();
        for (String perm : perms) {
            if (ActivityCompat.checkSelfPermission(activity, perm) != PackageManager.PERMISSION_GRANTED) {
                toRequest.add(perm);
            }
        }

        if (!toRequest.isEmpty()) {
            sWaitingForRuntimeResult = true;
            ActivityCompat.requestPermissions(activity, toRequest.toArray(new String[0]), REQUEST_CODE_QUICKSTART);
            return;
        }

        sStep = 1;
        scheduleNextStep(activity, 250L);
    }

    /** Called from Activity.onRequestPermissionsResult() once the system runtime permission prompts finish. */
    public static void onRuntimePermissionsResult(@NonNull Activity activity, int requestCode) {
        if (!sWizardActive || requestCode != REQUEST_CODE_QUICKSTART) return;
        sWaitingForRuntimeResult = false;
        sStep = 1;
        StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_PERMISSIONS);
        scheduleNextStep(activity, 260L);
    }

    /** Called from Activity.onResume() when returning from a system permission settings screen. */
    public static void onActivityResumed(@NonNull Activity activity) {
        if (!sWizardActive) return;
        StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_PERMISSIONS);
        if (sWaitingForRuntimeResult) return;
        scheduleNextStep(activity, 280L);
    }

    /** Backwards-compatible alias for callers invoking continueNextStep on resume. */
    public static void continueNextStep(@NonNull Activity activity) {
        onActivityResumed(activity);
    }

    private static void scheduleNextStep(@NonNull Activity activity, long delayMs) {
        if (sStepScheduled) return;
        sStepScheduled = true;
        sHandler.postDelayed(() -> {
            sStepScheduled = false;
            advanceWizard(activity);
        }, delayMs);
    }

    private static void advanceWizard(@NonNull Activity activity) {
        if (!sWizardActive || sWaitingForRuntimeResult) return;
        if (activity.isFinishing() || activity.isDestroyed()) return;

        // Keep loading overlay active until every prompt has concluded.
        StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_PERMISSIONS);

        switch (sStep) {
            case 1:
                sStep = 2;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
                    try {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                        intent.setData(Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(intent);
                        return;
                    } catch (Throwable t) {
                        try {
                            activity.startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                            return;
                        } catch (Throwable ignored) {}
                    }
                }
                // fallthrough
            case 2:
                sStep = 3;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(activity)) {
                    try {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
                        intent.setData(Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(intent);
                        return;
                    } catch (Throwable t) {
                        Logger.logWarn(LOG_TAG, "Failed to launch WRITE_SETTINGS screen: " + t.getMessage());
                    }
                }
                // fallthrough
            case 3:
                sStep = 4;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(activity)) {
                    try {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
                        intent.setData(Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(intent);
                        return;
                    } catch (Throwable t) {
                        Logger.logWarn(LOG_TAG, "Failed to launch OVERLAY screen: " + t.getMessage());
                    }
                }
                // fallthrough
            case 4:
                sStep = 5;
                PowerManager pm = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && pm != null
                    && !pm.isIgnoringBatteryOptimizations(activity.getPackageName())) {
                    try {
                        Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                        intent.setData(Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(intent);
                        return;
                    } catch (Throwable t) {
                        try {
                            activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                            return;
                        } catch (Throwable ignored) {}
                    }
                }
                // fallthrough
            default:
                finishWizard(activity);
                break;
        }
    }

    private static void finishWizard(@NonNull Activity activity) {
        sWizardActive = false;
        sWaitingForRuntimeResult = false;
        sStepScheduled = false;
        sStep = 0;

        StudioLoadingOverlay.hideGlobal(activity, StudioLoadingOverlay.REASON_PERMISSIONS);

        if (activity.isFinishing() || activity.isDestroyed()) return;

        int grantedGates = 0;
        int totalGates = 4;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()) grantedGates++;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(activity)) grantedGates++;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(activity)) grantedGates++;
        PowerManager pm = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || pm == null || pm.isIgnoringBatteryOptimizations(activity.getPackageName())) grantedGates++;

        String msg = grantedGates == totalGates
            ? "All Quickstart permissions and system gates are granted!\n\nFor elevated ADB/Shizuku privileges or Device Admin, open the Native Authority & Privilege Dashboard."
            : "Quickstart Permissions finished (" + grantedGates + " / " + totalGates + " core system gates enabled).\n\nYou can inspect or self-elevate any remaining privileges in the Native Authority & Privilege Dashboard.";

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setTitle("Quickstart Permissions Complete")
            .setMessage(msg)
            .setPositiveButton("OK", (dialog, which) -> dialog.dismiss());
        StudioDialogHelper.showThemedDialog(builder);
    }
}
