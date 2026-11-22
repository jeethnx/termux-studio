package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.widget.Toast;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.io.File;

import rikka.shizuku.Shizuku;

public final class ShizukuAutoBootstrapper {

    private ShizukuAutoBootstrapper() {}

    public static void ensureShizukuActiveOrLaunchApp(Activity activity) {
        if (Shizuku.pingBinder()) {
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(2026);
            } else {
                Toast.makeText(activity, "Shizuku is active and permission is granted.", Toast.LENGTH_SHORT).show();
            }
            return;
        }

        new Thread(() -> {
            boolean started = tryAutoStartShizuku(activity);
            if (started) {
                try { Thread.sleep(800); } catch (InterruptedException ignored) {}
                if (Shizuku.pingBinder()) {
                    activity.runOnUiThread(() -> {
                        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                            Shizuku.requestPermission(2026);
                        } else {
                            Toast.makeText(activity, "Shizuku auto-started successfully.", Toast.LENGTH_SHORT).show();
                        }
                    });
                    return;
                }
            }

            activity.runOnUiThread(() -> {
                PackageManager pm = activity.getPackageManager();
                try {
                    pm.getApplicationInfo("moe.shizuku.privileged.api", 0);
                    Toast.makeText(activity, "Opening Shizuku to start/pair service...", Toast.LENGTH_SHORT).show();
                    Intent launchIntent = pm.getLaunchIntentForPackage("moe.shizuku.privileged.api");
                    if (launchIntent != null) {
                        activity.startActivity(launchIntent);
                    }
                } catch (PackageManager.NameNotFoundException e) {
                    new MaterialAlertDialogBuilder(activity, com.termux.R.style.TermuxMaterialAlertDialogTheme)
                        .setTitle("Shizuku Missing")
                        .setMessage("Shizuku is required to bypass restrictions and use the Privilege Bridge. Please install it from GitHub.")
                        .setPositiveButton("Download", (dialog, which) -> {
                            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/RikkaApps/Shizuku/releases/latest"));
                            activity.startActivity(intent);
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
                }
            });
        }).start();
    }

    private static boolean tryAutoStartShizuku(Context context) {
        try {
            android.content.pm.ApplicationInfo info = context.getPackageManager().getApplicationInfo("moe.shizuku.privileged.api", 0);
            String starterPath = info.nativeLibraryDir + "/libshizuku.so";
            if (!new File(starterPath).exists()) {
                starterPath = android.os.Environment.getExternalStorageDirectory().getPath() + "/Android/data/moe.shizuku.privileged.api/starter.sh";
            }

            if (isSuAvailable()) {
                Runtime.getRuntime().exec(new String[]{"su", "-c", "sh " + starterPath}).waitFor();
                return true;
            }

            // Loopback ADB attempt
            String prefix = com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;
            File adbFile = new File(prefix + "/bin/adb");
            if (adbFile.exists()) {
                Runtime.getRuntime().exec(new String[]{adbFile.getAbsolutePath(), "shell", "sh " + starterPath}).waitFor();
                return true;
            }

        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isSuAvailable() {
        try {
            Process process = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
            process.waitFor();
            return process.exitValue() == 0;
        } catch (Throwable e) {
            return false;
        }
    }
}
