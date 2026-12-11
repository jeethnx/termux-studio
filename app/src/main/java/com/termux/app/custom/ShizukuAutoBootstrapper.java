package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Environment;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import rikka.shizuku.Shizuku;

public final class ShizukuAutoBootstrapper {

    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";
    private static final long AUTO_START_CMD_TIMEOUT_SEC = 3L;

    private static final AtomicBoolean sChecking = new AtomicBoolean(false);
    private static WeakReference<AlertDialog> sActiveDialogRef = new WeakReference<>(null);

    private ShizukuAutoBootstrapper() {}

    public static void ensureShizukuActiveOrLaunchApp(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        // Prevent stacking duplicate "Shizuku Missing" dialogs on rapid taps.
        AlertDialog existing = sActiveDialogRef.get();
        if (existing != null && existing.isShowing()) {
            return;
        }

        try {
            if (Shizuku.pingBinder()) {
                if (Shizuku.isPreV11()) {
                    Toast.makeText(activity, "Installed Shizuku is too old (pre-v11). Please update it.", Toast.LENGTH_SHORT).show();
                } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                    Shizuku.requestPermission(NativeUpgradeController.SHIZUKU_REQUEST_CODE);
                } else {
                    Toast.makeText(activity, "Shizuku is active and permission is granted.", Toast.LENGTH_SHORT).show();
                }
                return;
            }
        } catch (Throwable ignored) {
            // Binder unavailable or dead; fall through to installation / auto-start check.
        }

        // Fast check: if Shizuku isn't installed at all, show the single missing dialog immediately
        // without spawning background su/adb processes.
        ApplicationInfo shizukuInfo = getShizukuAppInfo(activity);
        if (shizukuInfo == null) {
            showShizukuMissingDialog(activity);
            return;
        }

        // Guard against multiple concurrent auto-start threads on repeated taps.
        if (!sChecking.compareAndSet(false, true)) {
            return;
        }

        Thread t = new Thread(() -> {
            try {
                boolean started = tryAutoStartShizuku(shizukuInfo);
                if (started) {
                    try { Thread.sleep(800); } catch (InterruptedException ignored) {}
                    boolean binderUp = false;
                    try { binderUp = Shizuku.pingBinder(); } catch (Throwable ignored) {}
                    if (binderUp) {
                        activity.runOnUiThread(() -> {
                            if (activity.isFinishing() || activity.isDestroyed()) return;
                            try {
                                if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                                    Shizuku.requestPermission(NativeUpgradeController.SHIZUKU_REQUEST_CODE);
                                } else {
                                    Toast.makeText(activity, "Shizuku auto-started successfully.", Toast.LENGTH_SHORT).show();
                                }
                            } catch (Throwable ignored) {}
                        });
                        return;
                    }
                }

                activity.runOnUiThread(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    PackageManager pm = activity.getPackageManager();
                    Intent launchIntent = pm.getLaunchIntentForPackage(SHIZUKU_PACKAGE);
                    if (launchIntent != null) {
                        Toast.makeText(activity, "Opening Shizuku to start/pair service...", Toast.LENGTH_SHORT).show();
                        try {
                            activity.startActivity(launchIntent);
                        } catch (Throwable err) {
                            Toast.makeText(activity, "Unable to open Shizuku: " + err.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    } else {
                        showShizukuMissingDialog(activity);
                    }
                });
            } finally {
                sChecking.set(false);
            }
        }, "ShizukuAutoBootstrap");
        t.setDaemon(true);
        t.start();
    }

    @Nullable
    private static ApplicationInfo getShizukuAppInfo(@NonNull Context context) {
        try {
            return context.getPackageManager().getApplicationInfo(SHIZUKU_PACKAGE, 0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void showShizukuMissingDialog(@NonNull Activity activity) {
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            AlertDialog existing = sActiveDialogRef.get();
            if (existing != null && existing.isShowing()) return;

            MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity)
                .setTitle("Shizuku Missing")
                .setMessage("Shizuku is required to bypass restrictions and use the Privilege Bridge. Please install it from GitHub.")
                .setCancelable(true)
                .setPositiveButton("Download", (dialog, which) -> {
                    dialog.dismiss();
                    try {
                        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/RikkaApps/Shizuku/releases/latest"));
                        activity.startActivity(intent);
                    } catch (Throwable err) {
                        Toast.makeText(activity, "No browser app found to open download link.", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", (dialog, which) -> dialog.dismiss());

            AlertDialog dialog = StudioDialogHelper.showThemedDialog(activity, builder);
            dialog.setCanceledOnTouchOutside(true);
            dialog.setOnDismissListener(d -> {
                if (sActiveDialogRef.get() == d) {
                    sActiveDialogRef.clear();
                }
            });
            sActiveDialogRef = new WeakReference<>(dialog);
        });
    }

    private static boolean tryAutoStartShizuku(@NonNull ApplicationInfo info) {
        try {
            String elfStarter = info.nativeLibraryDir + "/libshizuku.so";
            String shStarter = Environment.getExternalStorageDirectory().getPath()
                + "/Android/data/" + SHIZUKU_PACKAGE + "/starter.sh";

            final String shellCommand;
            if (new File(elfStarter).isFile()) {
                // libshizuku.so is a compiled native ELF executable — execute it directly, never via 'sh'.
                shellCommand = "\"" + elfStarter.replace("\"", "\\\"") + "\"";
            } else if (new File(shStarter).isFile()) {
                shellCommand = "sh \"" + shStarter.replace("\"", "\\\"") + "\"";
            } else {
                return false;
            }

            if (isSuAvailable()) {
                return runWithTimeout(new String[]{"su", "-c", shellCommand}, false);
            }

            // Loopback ADB attempt only if Wireless ADB is actively connected so adb does not hang waiting for a device.
            String connectedTarget = WirelessAdbEngine.getConnectedTarget();
            File adbFile = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb");
            if (connectedTarget != null && !connectedTarget.isEmpty() && adbFile.exists()) {
                return runWithTimeout(new String[]{adbFile.getAbsolutePath(), "-s", connectedTarget, "shell", shellCommand}, true);
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean isSuAvailable() {
        return runWithTimeout(new String[]{"su", "-c", "id"}, false);
    }

    private static boolean runWithTimeout(@NonNull String[] cmd, boolean useTermuxEnv) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            if (useTermuxEnv) {
                Map<String, String> env = pb.environment();
                env.remove("LD_PRELOAD");
                env.put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
                env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                env.put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
                env.put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":" + System.getenv("PATH"));
            }
            process = pb.start();
            final Process started = process;
            Thread drainer = new Thread(() -> {
                try (java.io.InputStream is = started.getInputStream()) {
                    byte[] buf = new byte[2048];
                    while (is.read(buf) != -1) {
                        // discard to prevent pipe deadlock
                    }
                } catch (Throwable ignored) {}
            }, "ShizukuAutoStart-drain");
            drainer.setDaemon(true);
            drainer.start();

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                boolean finished = process.waitFor(AUTO_START_CMD_TIMEOUT_SEC, TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    return false;
                }
                return process.exitValue() == 0;
            } else {
                long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(AUTO_START_CMD_TIMEOUT_SEC);
                while (System.currentTimeMillis() < deadline) {
                    try {
                        return process.exitValue() == 0;
                    } catch (IllegalThreadStateException stillRunning) {
                        Thread.sleep(50);
                    }
                }
                process.destroy();
                return false;
            }
        } catch (Throwable ignored) {
            if (process != null) {
                try {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        process.destroyForcibly();
                    } else {
                        process.destroy();
                    }
                } catch (Throwable ignored2) {}
            }
            return false;
        }
    }
}
