package com.termux.app.custom;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class StudioMassSyncEngine {

    private static final String LOG_TAG = "StudioMassSyncEngine";

    public static final String CHANNEL_ID_MINOR = "studio_mass_sync_minor";
    public static final int NOTIF_ID_MINOR = 20261115;
    public static final String EXTRA_SHOW_SYNC_REPORT = "extra_show_sync_report";
    private static final String PREF_LAST_AUTO_SYNC_MS = "studio_last_auto_sync_ms";
    private static final long STARTUP_AUDIT_DELAY_MS = 15_000L;

    private static final ExecutorService sExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "StudioMassSyncEngine");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean sIsRunning = new AtomicBoolean(false);
    private static final AtomicBoolean sStartupAuditScheduled = new AtomicBoolean(false);

    /** Verified active Termux main mirrors (tested live HTTP 200 OK). */
    public static final String[][] VERIFIED_MAIN_MIRRORS = new String[][]{
        {"Cloudflare CDN (Global)", "https://packages-cf.termux.dev/apt/termux-main"},
        {"Primary Origin (packages.termux.dev)", "https://packages.termux.dev/apt/termux-main"},
        {"MWT Mirror (North America)", "https://mirror.mwt.me/termux/main"},
        {"ACCUM Mirror (Europe)", "https://mirror.accum.se/mirror/termux.dev/termux-main"},
        {"FAU Mirror (Germany)", "https://ftp.fau.de/termux/termux-main"},
        {"Purdue RCAC Mirror (US)", "https://plug-mirror.rcac.purdue.edu/termux/termux-main"}
    };

    private StudioMassSyncEngine() {}

    public static void scheduleIntervalPolling(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        try {
            int hours = StudioPrefsManager.getSharedPreferences(appContext).getInt("studio_sync_interval_hours", 1);
            if (hours < 1) hours = 1;
            if (hours > 24) hours = 24;

            Intent intent = new Intent(appContext, com.termux.app.event.SystemEventReceiver.class);
            intent.setAction("com.termux.action.HOURLY_MASS_SYNC");
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(appContext, 8881, intent, flags);

            AlarmManager am = (AlarmManager) appContext.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                long intervalMs = hours * AlarmManager.INTERVAL_HOUR;
                am.setInexactRepeating(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + intervalMs,
                    intervalMs,
                    pi
                );
                Logger.logInfo(LOG_TAG, "Auto sync alarm scheduled for every " + hours + " hour(s).");
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to schedule auto sync alarm: " + t.getMessage());
        }
    }

    public static void cancelPolling(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        try {
            Intent intent = new Intent(appContext, com.termux.app.event.SystemEventReceiver.class);
            intent.setAction("com.termux.action.HOURLY_MASS_SYNC");
            int flags = PendingIntent.FLAG_NO_CREATE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(appContext, 8881, intent, flags);
            if (pi != null) {
                AlarmManager am = (AlarmManager) appContext.getSystemService(Context.ALARM_SERVICE);
                if (am != null) am.cancel(pi);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Quietly schedules a background audit &amp; sync after boot settles, ONLY if the configured
     * sync interval has elapsed since the last completed sync. Prevents heavy APT/dpkg work and
     * lock contention during initial app launch.
     */
    public static void scheduleStartupAuditIfDue(@NonNull Context context) {
        final Context appContext = context.getApplicationContext();
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(appContext);
        if (!sp.getBoolean("studio_auto_mass_sync_enabled", true)) return;
        int hours = sp.getInt("studio_sync_interval_hours", 1);
        if (hours < 1) hours = 1;
        long intervalMs = hours * AlarmManager.INTERVAL_HOUR;
        long lastRunMs = sp.getLong(PREF_LAST_AUTO_SYNC_MS, 0L);
        if (lastRunMs == 0L) {
            // Seed timestamp on initial launch so first-boot terminal/distro/X11 usage never hits APT lock contention.
            sp.edit().putLong(PREF_LAST_AUTO_SYNC_MS, System.currentTimeMillis()).apply();
            return;
        }
        if ((System.currentTimeMillis() - lastRunMs) < intervalMs) {
            return;
        }
        if (!sStartupAuditScheduled.compareAndSet(false, true)) return;
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            sStartupAuditScheduled.set(false);
            if (!StudioPrefsManager.getSharedPreferences(appContext).getBoolean("studio_auto_mass_sync_enabled", true)) {
                return;
            }
            if (EnvironmentLoginDialog.isSetupInProgress() || NativeX11Launcher.isLaunching()) {
                return;
            }
            if (!new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg").exists()) {
                return;
            }
            runFullAuditAndSync(appContext, false);
        }, STARTUP_AUDIT_DELAY_MS);
    }

    public static void runFullAuditAndSync(@NonNull Context context, boolean showDialogWhenDone) {
        if (!sIsRunning.compareAndSet(false, true)) {
            if (showDialogWhenDone && context instanceof Activity) {
                Toast.makeText(context, "Toolkit sync is already running in background...", Toast.LENGTH_SHORT).show();
            }
            return;
        }

        final LiveChecklistDialog liveDialog = (showDialogWhenDone && context instanceof Activity)
            ? new LiveChecklistDialog((Activity) context)
            : null;
        if (liveDialog != null) {
            liveDialog.show();
        }

        sExecutor.execute(() -> {
            try {
                Context appContext = context.getApplicationContext();
                ensureNotificationChannel(appContext);
                postMinorNotification(appContext, "Toolkit & Dependency Sync",
                    "Tracking installed packages/tools & searching missing dependencies...");

                // Step 0: Audit broken packages first
                if (liveDialog != null) liveDialog.markRunning(0);
                String brokenAudit = checkBrokenPackages(appContext);
                if (!brokenAudit.isEmpty() && context instanceof Activity) {
                    new Handler(Looper.getMainLooper()).post(() -> {
                        if (context instanceof Activity && !((Activity) context).isFinishing() && !((Activity) context).isDestroyed()) {
                            showBrokenPackageDialog((Activity) context, brokenAudit);
                        }
                    });
                }
                if (liveDialog != null) {
                    liveDialog.markDone(0, brokenAudit.isEmpty() ? "Package database healthy" : "Broken packages flagged");
                }

                // Step 1: Harvest & snapshot current installed packages & tools
                if (liveDialog != null) liveDialog.markRunning(1);
                StudioUserPackagePlugin.harvestUserInstalledPackages();
                StudioUserPackagePlugin.ensureChecklistCliScript(appContext);
                Map<String, String> beforeMap = captureInstalledPackageMap();
                if (liveDialog != null) {
                    liveDialog.markDone(1, beforeMap.size() + " installed packages scanned");
                }

                // Step 2: Probe & fortify active repositories (main mirror + alt repos if enabled)
                if (liveDialog != null) liveDialog.markRunning(2);
                Map<String, String> repoHealth = fortifyAndUpgradeRepositories(appContext);
                if (liveDialog != null) {
                    liveDialog.markDone(2, repoHealth.size() + " repository sources verified");
                }

                // Step 3: Search & install missing APT dependencies
                if (liveDialog != null) liveDialog.markRunning(3);
                List<String> resolvedAptDeps = resolveAndInstallMissingAptDependencies(appContext, beforeMap);
                if (liveDialog != null) {
                    liveDialog.markDone(3, resolvedAptDeps.isEmpty()
                        ? "All APT dependencies satisfied"
                        : resolvedAptDeps.size() + " APT dependencies installed");
                }

                // Step 4: Check & resolve Python (pip) dependencies
                if (liveDialog != null) liveDialog.markRunning(4);
                List<String> resolvedPipDeps = resolveAndInstallMissingPipDependencies(appContext);
                if (liveDialog != null) {
                    liveDialog.markDone(4, resolvedPipDeps.isEmpty()
                        ? "Python dependencies satisfied"
                        : resolvedPipDeps.size() + " pip packages resolved");
                }

                // Step 5: Upgrade installed packages cleanly & repair any lingering broken deps
                if (liveDialog != null) liveDialog.markRunning(5);
                upgradeInstalledPackages(appContext);
                Map<String, String> afterMap = captureInstalledPackageMap();

                List<String> newlyInstalled = new ArrayList<>();
                List<String> upgraded = new ArrayList<>();
                for (Map.Entry<String, String> entry : afterMap.entrySet()) {
                    String pkg = entry.getKey();
                    String newVer = entry.getValue();
                    if (!beforeMap.containsKey(pkg)) {
                        newlyInstalled.add("+ " + pkg + " (" + newVer + ")");
                    } else {
                        String oldVer = beforeMap.get(pkg);
                        if (oldVer != null && !oldVer.equals(newVer)) {
                            upgraded.add("^ " + pkg + " (" + oldVer + " -> " + newVer + ")");
                        }
                    }
                }
                if (liveDialog != null) {
                    liveDialog.markDone(5, upgraded.isEmpty()
                        ? "All packages up to date"
                        : upgraded.size() + " packages upgraded");
                }

                // Step 6: Snapshot updated inventory & record full audit log
                if (liveDialog != null) liveDialog.markRunning(6);
                InventorySnapshot snapshot = saveInstalledInventorySnapshot(appContext, afterMap);
                StudioUserPackagePlugin.harvestUserInstalledPackages();

                List<String> depSummary = new ArrayList<>();
                for (String d : resolvedAptDeps) depSummary.add("apt: " + d);
                for (String p : resolvedPipDeps) depSummary.add("pip: " + p);

                String auditLog = scanAndLogFullEnvironment(
                    appContext, beforeMap, afterMap, newlyInstalled, upgraded, depSummary, repoHealth, snapshot);
                if (liveDialog != null) {
                    liveDialog.markDone(6, afterMap.size() + " pkgs · " + snapshot.binCount + " tools logged");
                    liveDialog.finishWithFullLog(auditLog,
                        "Completed · " + afterMap.size() + " packages tracked, "
                            + depSummary.size() + " deps fetched, " + upgraded.size() + " upgraded");
                }

                StudioPrefsManager.getSharedPreferences(appContext).edit()
                    .putLong(PREF_LAST_AUTO_SYNC_MS, System.currentTimeMillis())
                    .apply();
                postFinishedNotification(appContext, newlyInstalled.size(), upgraded.size(), depSummary.size());
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Mass sync audit failed: " + t.getMessage());
                StudioErrorLogManager.getInstance(context).record(
                    StudioErrorLogManager.Severity.MEDIUM, "sync", "Toolkit sync failed: " + t.getMessage());
                if (liveDialog != null) {
                    liveDialog.finishWithFullLog("Toolkit sync error: " + t.getMessage(),
                        "Sync failed: " + t.getMessage());
                }
            } finally {
                sIsRunning.set(false);
            }
        });
    }

    private static String checkBrokenPackages(@NonNull Context context) {
        try {
            File dpkgBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg");
            if (!dpkgBin.exists()) return "";

            ProcessBuilder pb = new ProcessBuilder(dpkgBin.getAbsolutePath(), "--audit");
            pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            String out = readStream(proc.getInputStream()).trim();
            proc.waitFor();
            return out;
        } catch (Throwable t) {
            return "";
        }
    }

    public static void showBrokenPackageDialog(@NonNull Activity activity, String brokenDetails) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        activity.runOnUiThread(() -> {
            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(48, 36, 48, 36);

            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF161B22);
            bg.setCornerRadius(16f * activity.getResources().getDisplayMetrics().density);
            bg.setStroke((int) (1.5f * activity.getResources().getDisplayMetrics().density), 0xFFFF5555);
            root.setBackground(bg);

            TextView title = new TextView(activity);
            title.setText("Broken Packages / Dependencies Detected");
            title.setTextSize(18);
            title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            title.setTextColor(0xFFFF5555);
            root.addView(title);

            TextView logView = new TextView(activity);
            logView.setTypeface(android.graphics.Typeface.MONOSPACE);
            logView.setTextSize(11);
            logView.setTextColor(0xFFC9D1D9);
            logView.setText(brokenDetails.isEmpty() ? "Broken or unconfigured packages found in dpkg audit." : brokenDetails);
            logView.setPadding(0, 16, 0, 16);

            ScrollView scroll = new ScrollView(activity);
            scroll.addView(logView);
            scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (180 * activity.getResources().getDisplayMetrics().density)
            ));
            root.addView(scroll);

            MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
            builder.setView(root)
                .setPositiveButton("Restore / Repair", (dialog, which) -> {
                    Toast.makeText(activity, "Repairing broken packages...", Toast.LENGTH_SHORT).show();
                    runCommandAsync("DEBIAN_FRONTEND=noninteractive dpkg --configure -a && DEBIAN_FRONTEND=noninteractive apt-get -f install -y");
                })
                .setNeutralButton("Try Upgrade", (dialog, which) -> {
                    Toast.makeText(activity, "Upgrading and repairing packages...", Toast.LENGTH_SHORT).show();
                    runCommandAsync("DEBIAN_FRONTEND=noninteractive apt-get update -y && DEBIAN_FRONTEND=noninteractive apt-get full-upgrade -y --fix-broken");
                })
                .setNegativeButton("Install New", (dialog, which) -> {
                    promptInstallNewPackage(activity);
                });

            StudioDialogHelper.showThemedDialog(builder);
        });
    }

    private static void promptInstallNewPackage(@NonNull Activity activity) {
        EditText input = new EditText(activity);
        input.setHint("Enter package name to install");
        input.setInputType(InputType.TYPE_CLASS_TEXT);

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setTitle("Install New Replacement Package")
            .setView(input)
            .setPositiveButton("Install", (dialog, which) -> {
                String pkg = input.getText().toString().trim().toLowerCase(Locale.ROOT);
                if (!pkg.isEmpty()) {
                    Toast.makeText(activity, "Installing '" + pkg + "'...", Toast.LENGTH_SHORT).show();
                    runCommandAsync("DEBIAN_FRONTEND=noninteractive apt-get install -y " + pkg);
                }
            })
            .setNegativeButton("Cancel", null);

        StudioDialogHelper.showThemedDialog(builder);
    }

    private static void runCommandAsync(String cmd) {
        sExecutor.execute(() -> {
            try {
                String fullCmd = "unset LD_PRELOAD; export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "\" HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\" TMPDIR=\"$PREFIX/tmp\" LD_LIBRARY_PATH=\"$PREFIX/lib\" PATH=\"$PREFIX/bin:$PATH\"; " + cmd;
                ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", fullCmd);
                pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
                pb.environment().put("TMPDIR", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/tmp");
                pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
                pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
                pb.redirectErrorStream(true);
                Process proc = pb.start();
                proc.waitFor();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Async command failed: " + t.getMessage());
            }
        });
    }

    private static Map<String, String> captureInstalledPackageMap() {
        Map<String, String> map = new HashMap<>();
        try {
            File dpkgBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg-query");
            if (!dpkgBin.exists()) return map;

            ProcessBuilder pb = new ProcessBuilder(dpkgBin.getAbsolutePath(), "-W", "-f=${Package}\t${Version}\n");
            pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String[] parts = line.split("\t");
                    if (parts.length >= 2) {
                        map.put(parts[0].trim().toLowerCase(Locale.ROOT), parts[1].trim());
                    }
                }
            }
            proc.waitFor();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed capturing dpkg map: " + t.getMessage());
        }
        return map;
    }

    private static boolean isUrlReachable(@NonNull String urlStr) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("HEAD");
            conn.setRequestProperty("User-Agent", "Termux-Studio-Sync");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            int code = conn.getResponseCode();
            return code >= 200 && code < 400;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @NonNull
    private static String runBashCapture(@NonNull String cmd, long timeoutSec) {
        File bash = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/bash");
        if (!bash.exists()) return "";
        try {
            String fullCmd = "unset LD_PRELOAD; export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH
                + "\" HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH
                + "\" TMPDIR=\"$PREFIX/tmp\" LD_LIBRARY_PATH=\"$PREFIX/lib\" PATH=\"$PREFIX/bin:$PATH\" DEBIAN_FRONTEND=noninteractive; " + cmd;
            ProcessBuilder pb = new ProcessBuilder(bash.getAbsolutePath(), "-c", fullCmd);
            pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            pb.environment().put("TMPDIR", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/tmp");
            pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
            pb.environment().put("DEBIAN_FRONTEND", "noninteractive");
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            try { proc.getOutputStream().close(); } catch (Throwable ignored) {}
            String out = readStream(proc.getInputStream());
            waitForTimeout(proc, timeoutSec);
            return out;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Bash command failed: " + t.getMessage());
            return "";
        }
    }

    @NonNull
    private static Map<String, String> fortifyAndUpgradeRepositories(@NonNull Context context) {
        Map<String, String> health = new java.util.LinkedHashMap<>();
        try {
            File aptDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/apt");
            if (!aptDir.exists()) aptDir.mkdirs();

            // 1. Preserve working mirror if reachable; otherwise automatically pick fastest verified mirror.
            File sourcesList = new File(aptDir, "sources.list");
            String existingMirrorUrl = null;
            if (sourcesList.exists()) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(sourcesList), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        String trimmed = line.trim();
                        if (trimmed.startsWith("deb ")) {
                            String[] parts = trimmed.split("\\s+");
                            for (String part : parts) {
                                if (part.startsWith("http://") || part.startsWith("https://")) {
                                    existingMirrorUrl = part.replaceAll("/+$", "");
                                    break;
                                }
                            }
                            if (existingMirrorUrl != null) break;
                        }
                    }
                } catch (Throwable ignored) {}
            }

            String activeMirror = null;
            if (existingMirrorUrl != null && isUrlReachable(existingMirrorUrl + "/dists/stable/Release")) {
                activeMirror = existingMirrorUrl;
            } else {
                for (String[] cand : VERIFIED_MAIN_MIRRORS) {
                    if (isUrlReachable(cand[1] + "/dists/stable/Release")) {
                        activeMirror = cand[1];
                        break;
                    }
                }
                if (activeMirror == null) activeMirror = VERIFIED_MAIN_MIRRORS[0][1];
                String content = "deb " + activeMirror + " stable main\n";
                try (FileOutputStream fos = new FileOutputStream(sourcesList, false)) {
                    fos.write(content.getBytes(StandardCharsets.UTF_8));
                }
            }
            health.put("termux-main (" + activeMirror + ")", isUrlReachable(activeMirror + "/dists/stable/Release") ? "Active (200 OK)" : "Unreachable");

            // 2. Remove dead/legacy repo files that cause APT warnings or skipped updates.
            File sourcesListD = new File(aptDir, "sources.list.d");
            File[] files = sourcesListD.listFiles();
            if (sourcesListD.exists() && files != null) {
                for (File f : files) {
                    String n = f.getName().toLowerCase(Locale.ROOT);
                    if (n.contains("privacy") || n.contains("tor") || n.equals("game.list")
                        || n.equals("science.list") || n.equals("unstable.list")) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }

            // Clean stale APT locks & repair half-configured dpkg before updating
            runBashCapture("rm -f \"$PREFIX/var/lib/dpkg/lock\"* \"$PREFIX/var/cache/apt/archives/lock\"* 2>/dev/null || true; "
                + "dpkg --configure -a 2>/dev/null || true; "
                + "apt-get update -y --allow-releaseinfo-change || true", 120);

            boolean enableAltRepos = StudioPrefsManager.getSharedPreferences(context)
                .getBoolean(StudioBootstrapProvisioner.KEY_ENABLE_ALT_REPOS, true);

            if (enableAltRepos) {
                // Prebuilt Termux Python wheels index (TUR PyPI)
                File pipDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".config/pip");
                if (!pipDir.exists()) pipDir.mkdirs();
                File pipConf = new File(pipDir, "pip.conf");
                String pipContent = "[global]\nextra-index-url = https://termux-user-repository.github.io/pypi/\n";
                try (FileOutputStream fos = new FileOutputStream(pipConf, false)) {
                    fos.write(pipContent.getBytes(StandardCharsets.UTF_8));
                }

                // Install each active alternative repository individually so one failure never skips the others.
                String[][] altRepos = new String[][]{
                    {"root-repo", "https://packages-cf.termux.dev/apt/termux-root/dists/root/Release"},
                    {"x11-repo", "https://packages-cf.termux.dev/apt/termux-x11/dists/x11/Release"},
                    {"tur-repo", "https://tur.kcubeterm.com/dists/tur-packages/Release"},
                    {"glibc-repo", "https://packages-cf.termux.dev/apt/termux-glibc/dists/glibc/Release"}
                };
                boolean installedNewRepo = false;
                for (String[] repo : altRepos) {
                    String pkgName = repo[0];
                    String checkUrl = repo[1];
                    boolean reachable = isUrlReachable(checkUrl);
                    String checkInst = runBashCapture("dpkg-query -W -f='${Status}' " + pkgName + " 2>/dev/null || true", 10);
                    if (!checkInst.contains("install ok installed")) {
                        String out = runBashCapture("apt-get install -y --fix-missing "
                            + "-o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" " + pkgName, 90);
                        if (!out.contains("Unable to locate package")) {
                            installedNewRepo = true;
                        } else {
                            StudioErrorLogManager.getInstance(context).record(
                                StudioErrorLogManager.Severity.MINOR, "apt", "Repo package unavailable: " + pkgName);
                        }
                    }
                    String verifyInst = runBashCapture("dpkg-query -W -f='${Status}' " + pkgName + " 2>/dev/null || true", 10);
                    boolean installed = verifyInst.contains("install ok installed");
                    health.put(pkgName, installed ? (reachable ? "Active (200 OK)" : "Installed (Offline)") : "Not Installed");
                }
                health.put("tur-pypi-wheels", isUrlReachable("https://termux-user-repository.github.io/pypi/") ? "Active (200 OK)" : "Offline");

                // Refresh APT indexes a second time so all newly enabled repo catalogs are live!
                if (installedNewRepo) {
                    runBashCapture("apt-get update -y --allow-releaseinfo-change || true", 120);
                }
            } else {
                health.put("alternative-repos", "Disabled in Settings");
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Repository fortification failed: " + t.getMessage());
            StudioErrorLogManager.getInstance(context).record(
                StudioErrorLogManager.Severity.MEDIUM, "apt", "Repository sync error: " + t.getMessage());
        }
        return health;
    }

    /**
     * Searches APT metadata for every currently installed package (plus user-tracked packages and
     * enabled Settings features), finds any missing dependencies or recommended runtime packages
     * that exist in the active APT cache, and installs them safely.
     */
    @NonNull
    private static List<String> resolveAndInstallMissingAptDependencies(@NonNull Context context, @NonNull Map<String, String> installedMap) {
        List<String> installedDeps = new ArrayList<>();
        try {
            // 1. Always let APT repair any broken/missing direct dependencies first
            runBashCapture("apt-get -f install -y --fix-missing "
                + "-o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" || true", 180);

            // 2. Scan Depends, Pre-Depends, and Recommends of all currently installed packages
            String metaOut = runBashCapture(
                "dpkg-query -W -f='${Package}|${Pre-Depends}|${Depends}|${Recommends}\n' 2>/dev/null || true", 30);

            Set<String> installedNames = new java.util.HashSet<>(installedMap.keySet());
            // Also track virtual "Provides" so we don't try to install a package already satisfied by a virtual provider
            String providesOut = runBashCapture("dpkg-query -W -f='${Provides}\n' 2>/dev/null || true", 20);
            for (String line : providesOut.split("\n")) {
                for (String token : line.split(",")) {
                    String clean = cleanDepToken(token);
                    if (!clean.isEmpty()) installedNames.add(clean);
                }
            }

            java.util.LinkedHashSet<String> candidateMissing = new java.util.LinkedHashSet<>();

            for (String line : metaOut.split("\n")) {
                String[] cols = line.split("\\|", -1);
                if (cols.length < 4) continue;
                for (int c = 1; c <= 3; c++) {
                    String field = cols[c].trim();
                    if (field.isEmpty()) continue;
                    for (String group : field.split(",")) {
                        String[] alts = group.split("\\|");
                        boolean satisfied = false;
                        String firstValidAlt = null;
                        for (String alt : alts) {
                            String pkg = cleanDepToken(alt);
                            if (pkg.isEmpty()) continue;
                            if (installedNames.contains(pkg)) {
                                satisfied = true;
                                break;
                            }
                            if (firstValidAlt == null) firstValidAlt = pkg;
                        }
                        if (!satisfied && firstValidAlt != null) {
                            candidateMissing.add(firstValidAlt);
                        }
                    }
                }
            }

            // 3. Include user-tracked packages saved in ~/.studio_user_checklist.json
            org.json.JSONObject userJson = StudioUserPackagePlugin.loadUserChecklist();
            org.json.JSONArray userArr = userJson.optJSONArray("user_packages");
            if (userArr != null) {
                for (int i = 0; i < userArr.length(); i++) {
                    String u = userArr.optString(i, "").trim().toLowerCase(Locale.ROOT);
                    if (!u.isEmpty() && !installedNames.contains(u)
                        && StudioUserPackagePlugin.PKG_NAME_PATTERN.matcher(u).matches()) {
                        candidateMissing.add(u);
                    }
                }
            }

            // 4. Settings-driven feature dependencies (only for features actively enabled in Settings)
            SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
            if (sp.getBoolean(StudioPrefsManager.KEY_STUDIO_PROXY_TUNNEL_ENABLED, false)) {
                if (!installedNames.contains("torsocks")) candidateMissing.add("torsocks");
                if (!installedNames.contains("proxychains-ng")) candidateMissing.add("proxychains-ng");
            }
            if (installedNames.contains("python") && !installedNames.contains("python-pip")) {
                candidateMissing.add("python-pip");
            }

            if (candidateMissing.isEmpty()) return installedDeps;

            // 5. Verify every candidate exists in active APT repos so nonexistent/virtual names never abort a batch
            List<String> verifiedInstallable = new ArrayList<>();
            StringBuilder checkCmd = new StringBuilder();
            for (String cand : candidateMissing) {
                if (!StudioUserPackagePlugin.PKG_NAME_PATTERN.matcher(cand).matches()) continue;
                checkCmd.append("apt-cache show ").append(cand).append(" >/dev/null 2>&1 && echo ").append(cand).append("; ");
            }
            if (checkCmd.length() > 0) {
                String availOut = runBashCapture(checkCmd.toString(), 60);
                for (String line : availOut.split("\n")) {
                    String p = line.trim();
                    if (!p.isEmpty() && !installedNames.contains(p) && !verifiedInstallable.contains(p)) {
                        verifiedInstallable.add(p);
                    }
                }
            }

            if (verifiedInstallable.isEmpty()) return installedDeps;

            // 6. Install verified missing dependencies in safe batches with per-package fallback
            int batchSize = 20;
            for (int i = 0; i < verifiedInstallable.size(); i += batchSize) {
                List<String> batch = verifiedInstallable.subList(i, Math.min(i + batchSize, verifiedInstallable.size()));
                StringBuilder pkgList = new StringBuilder();
                for (String p : batch) pkgList.append(' ').append(p);
                String out = runBashCapture(
                    "apt-get install -y --fix-broken --fix-missing "
                        + "-o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\"" + pkgList,
                    240);
                if (out.contains("Unable to locate package") || out.contains("E: ")) {
                    // Fallback: install individually so one bad package cannot block valid dependencies
                    for (String p : batch) {
                        String singleOut = runBashCapture(
                            "apt-get install -y --fix-missing "
                                + "-o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" " + p,
                            90);
                        if (!singleOut.contains("E: ")) {
                            installedDeps.add(p);
                        }
                    }
                } else {
                    installedDeps.addAll(batch);
                }
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Dependency resolution failed: " + t.getMessage());
            StudioErrorLogManager.getInstance(context).record(
                StudioErrorLogManager.Severity.MEDIUM, "sync", "APT dependency check failed: " + t.getMessage());
        }
        return installedDeps;
    }

    /**
     * If Python/pip is installed, runs {@code pip check} to search for missing Python package
     * dependencies and installs them using the configured TUR PyPI wheel index.
     */
    @NonNull
    private static List<String> resolveAndInstallMissingPipDependencies(@NonNull Context context) {
        List<String> fixed = new ArrayList<>();
        File pythonBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/python3");
        if (!pythonBin.exists()) return fixed;
        try {
            String checkOut = runBashCapture("python3 -m pip check 2>&1 || true", 30);
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("requires ([A-Za-z0-9_.-]+).*which is not installed")
                .matcher(checkOut);
            java.util.LinkedHashSet<String> missingPip = new java.util.LinkedHashSet<>();
            while (m.find()) {
                String dep = m.group(1);
                if (dep != null && !dep.isEmpty()) missingPip.add(dep);
            }
            for (String dep : missingPip) {
                String out = runBashCapture("python3 -m pip install --no-input " + dep + " 2>&1 || true", 120);
                if (out.contains("Successfully installed")) {
                    fixed.add(dep);
                }
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Pip dependency check failed: " + t.getMessage());
        }
        return fixed;
    }

    private static void upgradeInstalledPackages(@NonNull Context context) {
        runBashCapture(
            "apt-get upgrade -y --fix-broken --fix-missing "
                + "-o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" || true; "
                + "apt-get autoremove -y 2>/dev/null || true; apt-get clean 2>/dev/null || true",
            240);
    }

    @NonNull
    private static String cleanDepToken(@NonNull String raw) {
        String s = raw.trim();
        int paren = s.indexOf('(');
        if (paren >= 0) s = s.substring(0, paren).trim();
        int colon = s.indexOf(':');
        if (colon >= 0) s = s.substring(0, colon).trim();
        s = s.toLowerCase(Locale.ROOT);
        return StudioUserPackagePlugin.PKG_NAME_PATTERN.matcher(s).matches() ? s : "";
    }

    private static final class InventorySnapshot {
        int binCount;
        List<String> pipPackages = new ArrayList<>();
        List<String> npmPackages = new ArrayList<>();
    }

    /**
     * Tracks all installed APT packages, $PREFIX/bin tools, pip packages, and global npm packages
     * into ~/.studio_installed_inventory.json on every hourly sync and on tap.
     */
    @NonNull
    private static InventorySnapshot saveInstalledInventorySnapshot(@NonNull Context context, @NonNull Map<String, String> dpkgMap) {
        InventorySnapshot snap = new InventorySnapshot();
        try {
            File binDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin");
            List<String> bins = new ArrayList<>();
            File[] binFiles = binDir.isDirectory() ? binDir.listFiles() : null;
            if (binFiles != null) {
                for (File f : binFiles) {
                    if (f.isFile() || f.canExecute()) bins.add(f.getName());
                }
                java.util.Collections.sort(bins);
            }
            snap.binCount = bins.size();

            if (new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/python3").exists()) {
                String pipOut = runBashCapture("python3 -m pip list --format=freeze 2>/dev/null || true", 20);
                for (String line : pipOut.split("\n")) {
                    String t = line.trim();
                    if (!t.isEmpty() && t.contains("==")) snap.pipPackages.add(t);
                }
            }

            if (new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/npm").exists()) {
                String npmOut = runBashCapture("npm list -g --depth=0 --parseable 2>/dev/null || true", 20);
                for (String line : npmOut.split("\n")) {
                    String t = line.trim();
                    if (t.contains("node_modules/")) {
                        snap.npmPackages.add(t.substring(t.lastIndexOf("node_modules/") + 13));
                    }
                }
            }

            org.json.JSONObject root = new org.json.JSONObject();
            root.put("updated_at_ms", System.currentTimeMillis());
            root.put("updated_at", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            root.put("apt_package_count", dpkgMap.size());
            root.put("prefix_tool_count", snap.binCount);

            org.json.JSONObject pkgsObj = new org.json.JSONObject();
            for (Map.Entry<String, String> e : dpkgMap.entrySet()) {
                pkgsObj.put(e.getKey(), e.getValue());
            }
            root.put("apt_packages", pkgsObj);

            org.json.JSONArray binArr = new org.json.JSONArray();
            for (String b : bins) binArr.put(b);
            root.put("cli_tools", binArr);

            org.json.JSONArray pipArr = new org.json.JSONArray();
            for (String p : snap.pipPackages) pipArr.put(p);
            root.put("pip_packages", pipArr);

            org.json.JSONArray npmArr = new org.json.JSONArray();
            for (String n : snap.npmPackages) npmArr.put(n);
            root.put("npm_global_packages", npmArr);

            File invFile = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".studio_installed_inventory.json");
            try (FileOutputStream fos = new FileOutputStream(invFile, false)) {
                fos.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed saving installed inventory snapshot: " + t.getMessage());
        }
        return snap;
    }

    private static String scanAndLogFullEnvironment(@NonNull Context context,
                                                    Map<String, String> beforeMap,
                                                    Map<String, String> afterMap,
                                                    List<String> newlyInstalled,
                                                    List<String> upgraded,
                                                    List<String> fetchedDeps,
                                                    Map<String, String> repoHealth,
                                                    InventorySnapshot snapshot) {
        StringBuilder sb = new StringBuilder();
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        String nowStr = sdf.format(new Date());
        int pollHours = StudioPrefsManager.getSharedPreferences(context).getInt("studio_sync_interval_hours", 1);

        sb.append("==========================================").append("\n");
        sb.append(" TERMUX STUDIO TOOLKIT & DEPENDENCY SYNC").append("\n");
        sb.append(" Timestamp: ").append(nowStr).append("\n");
        sb.append(" Auto-Track Interval: Every ").append(pollHours).append(" hour(s)\n");
        sb.append("==========================================").append("\n\n");

        sb.append("[1] TRACKED ENVIRONMENT INVENTORY:\n");
        sb.append("  + APT Packages Installed: ").append(afterMap.size()).append(" packages (total count)\n");
        sb.append("  + CLI Tools in $PREFIX/bin: ").append(snapshot.binCount).append(" binaries\n");
        sb.append("  + Python pip Packages: ").append(snapshot.pipPackages.size()).append(" packages\n");
        sb.append("  + Global npm Packages: ").append(snapshot.npmPackages.size()).append(" packages\n");
        sb.append("  + Saved Inventory: ~/.studio_installed_inventory.json\n\n");

        sb.append("[2] VERIFIED REPOSITORY STATUS:\n");
        for (Map.Entry<String, String> r : repoHealth.entrySet()) {
            sb.append("  + ").append(r.getKey()).append(": ").append(r.getValue()).append("\n");
        }
        sb.append("\n");

        sb.append("[3] MISSING DEPENDENCIES FOUND & INSTALLED (").append(fetchedDeps.size()).append("):\n");
        if (fetchedDeps.isEmpty()) sb.append("  + All dependencies satisfied\n");
        else for (String item : fetchedDeps) sb.append("  + ").append(item).append("\n");
        sb.append("\n");

        sb.append("[4] NEWLY INSTALLED PACKAGES (").append(newlyInstalled.size()).append("):\n");
        if (newlyInstalled.isEmpty()) sb.append("  + None\n");
        else for (String item : newlyInstalled) sb.append("  ").append(item).append("\n");
        sb.append("\n");

        sb.append("[5] UPGRADED PACKAGES (").append(upgraded.size()).append("):\n");
        if (upgraded.isEmpty()) sb.append("  + None\n");
        else for (String item : upgraded) sb.append("  ").append(item).append("\n");
        sb.append("\n");

        sb.append("[6] TRACKED PACKAGES LIST (").append(afterMap.size()).append("):\n");
        List<String> sortedKeys = new ArrayList<>(afterMap.keySet());
        java.util.Collections.sort(sortedKeys);
        for (String key : sortedKeys) {
            sb.append("  - ").append(key).append("=").append(afterMap.get(key)).append("\n");
        }

        String fullReport = sb.toString();

        try {
            File logDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".studio_sync_logs");
            if (!logDir.exists()) logDir.mkdirs();

            File latestFile = new File(logDir, "env_audit_latest.log");
            try (FileOutputStream fos = new FileOutputStream(latestFile, false)) {
                fos.write(fullReport.getBytes(StandardCharsets.UTF_8));
            }

            SimpleDateFormat fileSdf = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
            File histFile = new File(logDir, "audit_" + fileSdf.format(new Date()) + ".log");
            try (FileOutputStream fos = new FileOutputStream(histFile, false)) {
                fos.write(fullReport.getBytes(StandardCharsets.UTF_8));
            }

            File[] files = logDir.listFiles((dir, name) -> name.startsWith("audit_") && name.endsWith(".log"));
            if (files != null && files.length > 15) {
                Arrays.sort(files, (f1, f2) -> Long.compare(f1.lastModified(), f2.lastModified()));
                for (int i = 0; i < files.length - 15; i++) files[i].delete();
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed writing audit log report: " + t.getMessage());
        }

        return fullReport;
    }

    private static void ensureNotificationChannel(@NonNull Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID_MINOR,
                "Termux Studio Mass Sync",
                NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription("Background environment scanning, repo upgrades & package audit notifications");
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private static void postMinorNotification(@NonNull Context context, String title, String body) {
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID_MINOR)
            .setSmallIcon(R.drawable.ic_status_server)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(false)
            .setAutoCancel(true);

        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID_MINOR, builder.build());
    }

    private static void postFinishedNotification(@NonNull Context context, int newCount, int upgradedCount, int fetchedCount) {
        Intent intent = new Intent(context, TermuxActivity.class);
        intent.putExtra(EXTRA_SHOW_SYNC_REPORT, true);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(context, 8882, intent, flags);

        String title = "Environment Sync Completed";
        String body = "New: " + newCount + " | Upgraded: " + upgradedCount + " | GitHub Tools: " + fetchedCount;

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID_MINOR)
            .setSmallIcon(R.drawable.ic_status_server)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)
            .setAutoCancel(true);

        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID_MINOR, builder.build());
    }

    public static void showLatestAuditDialog(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        File latestFile = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".studio_sync_logs/env_audit_latest.log");
        String content = "";
        if (latestFile.exists()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(latestFile), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append("\n");
                content = sb.toString();
            } catch (Throwable ignored) {}
        }
        if (content.isEmpty()) content = "No mass sync audit log found. Tap 'Run Toolkit Sync Now' in Settings.";

        showSyncReportDialog(activity, content, new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    }

    /**
     * Live step-by-step ticked-off checklist dialog for "Run Toolkit Sync Now" with Copy & Print full log actions.
     */
    private static final class LiveChecklistDialog {
        private static final String[] STEP_LABELS = new String[] {
            "Audit package health & broken dependencies",
            "Snapshot installed packages & binaries",
            "Verify & fortify active repositories",
            "Resolve & install missing APT dependencies",
            "Check Python (pip) dependencies",
            "Upgrade installed packages",
            "Save environment inventory & full log"
        };

        private final Activity mActivity;
        private final StudioThemeEngine.Palette mPalette;
        private final TextView[] mIconViews = new TextView[STEP_LABELS.length];
        private final TextView[] mDetailViews = new TextView[STEP_LABELS.length];
        private TextView mSubtitleView;
        private android.widget.Button mCopyBtn;
        private android.widget.Button mPrintBtn;
        private androidx.appcompat.app.AlertDialog mDialog;
        private volatile String mFullLog = "";

        LiveChecklistDialog(@NonNull Activity activity) {
            mActivity = activity;
            mPalette = StudioThemeEngine.getActivePalette(activity);
        }

        void show() {
            mActivity.runOnUiThread(() -> {
                if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
                float d = mActivity.getResources().getDisplayMetrics().density;

                LinearLayout root = new LinearLayout(mActivity);
                root.setOrientation(LinearLayout.VERTICAL);
                root.setPadding((int) (20 * d), (int) (18 * d), (int) (20 * d), (int) (16 * d));

                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xFF161B22);
                bg.setCornerRadius(22f * d);
                bg.setStroke((int) (1.5f * d), mPalette.primary);
                root.setBackground(bg);

                TextView title = new TextView(mActivity);
                title.setText("Toolkit Sync Progress");
                title.setTextSize(17.5f);
                title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                title.setTextColor(mPalette.primary);
                root.addView(title);

                mSubtitleView = new TextView(mActivity);
                mSubtitleView.setText("Running environment sync checks…");
                mSubtitleView.setTextSize(12f);
                mSubtitleView.setTextColor(0xFF9AA4B2);
                mSubtitleView.setPadding(0, (int) (3 * d), 0, (int) (12 * d));
                root.addView(mSubtitleView);

                LinearLayout listCard = new LinearLayout(mActivity);
                listCard.setOrientation(LinearLayout.VERTICAL);
                listCard.setPadding((int) (12 * d), (int) (10 * d), (int) (12 * d), (int) (10 * d));
                GradientDrawable cardBg = new GradientDrawable();
                cardBg.setColor(0xFF1D232A);
                cardBg.setCornerRadius(14f * d);
                cardBg.setStroke((int) d, 0xFF2D333B);
                listCard.setBackground(cardBg);

                for (int i = 0; i < STEP_LABELS.length; i++) {
                    LinearLayout row = new LinearLayout(mActivity);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                    row.setPadding(0, (int) (6 * d), 0, (int) (6 * d));

                    TextView icon = new TextView(mActivity);
                    icon.setText("○");
                    icon.setTextSize(15f);
                    icon.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                    icon.setTextColor(0xFF5A6577);
                    icon.setMinWidth((int) (26 * d));
                    mIconViews[i] = icon;
                    row.addView(icon);

                    LinearLayout col = new LinearLayout(mActivity);
                    col.setOrientation(LinearLayout.VERTICAL);
                    TextView label = new TextView(mActivity);
                    label.setText(STEP_LABELS[i]);
                    label.setTextSize(13f);
                    label.setTextColor(0xFFECEFF1);
                    col.addView(label);

                    TextView detail = new TextView(mActivity);
                    detail.setText("Waiting…");
                    detail.setTextSize(11f);
                    detail.setTextColor(0xFF7B8794);
                    mDetailViews[i] = detail;
                    col.addView(detail);

                    row.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    listCard.addView(row);
                }

                ScrollView scroll = new ScrollView(mActivity);
                scroll.addView(listCard);
                root.addView(scroll, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

                LinearLayout btnRow = new LinearLayout(mActivity);
                btnRow.setOrientation(LinearLayout.HORIZONTAL);
                btnRow.setGravity(android.view.Gravity.END);
                btnRow.setPadding(0, (int) (14 * d), 0, 0);

                mCopyBtn = makeReportPillButton(mActivity, "Copy Log", mPalette.primary, 0xFF121417, d);
                mCopyBtn.setEnabled(false);
                mCopyBtn.setAlpha(0.45f);

                mPrintBtn = makeReportPillButton(mActivity, "Print Log", 0xFF2B313B, 0xFFECEFF1, d);
                mPrintBtn.setEnabled(false);
                mPrintBtn.setAlpha(0.45f);

                android.widget.Button closeBtn = makeReportPillButton(mActivity, "Close", 0xFF232830, 0xFFECEFF1, d);

                LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, (int) (38 * d));
                lpBtn.setMargins((int) (6 * d), 0, 0, 0);
                btnRow.addView(mCopyBtn, lpBtn);
                btnRow.addView(mPrintBtn, lpBtn);
                btnRow.addView(closeBtn, lpBtn);
                root.addView(btnRow);

                StudioFontHelper.applyGlobalFont(mActivity, root);

                MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(mActivity);
                builder.setView(root);
                mDialog = builder.create();
                if (mDialog.getWindow() != null) {
                    mDialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
                }
                mDialog.show();

                mCopyBtn.setOnClickListener(v -> copyLogToClipboard(mActivity, mFullLog));
                mPrintBtn.setOnClickListener(v -> printFullLog(mActivity, mFullLog));
                closeBtn.setOnClickListener(v -> mDialog.dismiss());
            });
        }

        void markRunning(int stepIndex) {
            mActivity.runOnUiThread(() -> {
                if (stepIndex < 0 || stepIndex >= STEP_LABELS.length) return;
                if (mIconViews[stepIndex] != null) {
                    mIconViews[stepIndex].setText("⋯");
                    mIconViews[stepIndex].setTextColor(mPalette.primaryLight);
                }
                if (mDetailViews[stepIndex] != null) {
                    mDetailViews[stepIndex].setText("In progress…");
                    mDetailViews[stepIndex].setTextColor(mPalette.primaryLight);
                }
            });
        }

        void markDone(int stepIndex, @NonNull String detail) {
            mActivity.runOnUiThread(() -> {
                if (stepIndex < 0 || stepIndex >= STEP_LABELS.length) return;
                if (mIconViews[stepIndex] != null) {
                    mIconViews[stepIndex].setText("✓");
                    mIconViews[stepIndex].setTextColor(mPalette.primary);
                }
                if (mDetailViews[stepIndex] != null) {
                    mDetailViews[stepIndex].setText(detail);
                    mDetailViews[stepIndex].setTextColor(0xFFC9D1D9);
                }
            });
        }

        void finishWithFullLog(@NonNull String fullLog, @NonNull String summaryLine) {
            mFullLog = fullLog;
            mActivity.runOnUiThread(() -> {
                if (mSubtitleView != null) {
                    mSubtitleView.setText(summaryLine);
                    mSubtitleView.setTextColor(mPalette.primaryLight);
                }
                if (mCopyBtn != null) {
                    mCopyBtn.setEnabled(true);
                    mCopyBtn.setAlpha(1f);
                }
                if (mPrintBtn != null) {
                    mPrintBtn.setEnabled(true);
                    mPrintBtn.setAlpha(1f);
                }
            });
        }
    }

    public static void showSyncReportDialog(@NonNull Activity activity, String fullReport, List<String> newlyInstalled, List<String> upgraded, List<String> fetchedTools) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        activity.runOnUiThread(() -> {
            float d = activity.getResources().getDisplayMetrics().density;
            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding((int) (20 * d), (int) (18 * d), (int) (20 * d), (int) (16 * d));

            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF161B22);
            bg.setCornerRadius(22f * d);
            bg.setStroke((int) (1.5f * d), palette.primary);
            root.setBackground(bg);

            TextView title = new TextView(activity);
            title.setText("Toolkit Sync Report");
            title.setTextSize(17.5f);
            title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            title.setTextColor(palette.primary);
            root.addView(title);

            // Show neat ticked-off summary extracted from the latest audit log
            LinearLayout summaryCard = new LinearLayout(activity);
            summaryCard.setOrientation(LinearLayout.VERTICAL);
            summaryCard.setPadding((int) (12 * d), (int) (10 * d), (int) (12 * d), (int) (10 * d));
            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setColor(0xFF1D232A);
            cardBg.setCornerRadius(14f * d);
            cardBg.setStroke((int) (1f * d), 0xFF2D333B);
            summaryCard.setBackground(cardBg);

            String[] lines = fullReport != null ? fullReport.split("\n") : new String[0];
            int shown = 0;
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.startsWith("+ ") || trimmed.startsWith("Timestamp:") || trimmed.startsWith("Auto-Track")) {
                    TextView tv = new TextView(activity);
                    tv.setText("✓  " + trimmed.replaceFirst("^\\+\\s*", ""));
                    tv.setTextSize(12.5f);
                    tv.setTextColor(0xFFECEFF1);
                    tv.setPadding(0, (int) (4 * d), 0, (int) (4 * d));
                    summaryCard.addView(tv);
                    shown++;
                    if (shown >= 14) break;
                }
            }
            if (shown == 0) {
                TextView tv = new TextView(activity);
                tv.setText(fullReport == null || fullReport.isEmpty() ? "No sync log available yet." : fullReport);
                tv.setTextSize(12f);
                tv.setTextColor(0xFFC9D1D9);
                summaryCard.addView(tv);
            }

            ScrollView scroll = new ScrollView(activity);
            scroll.addView(summaryCard);
            LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            scrollLp.topMargin = (int) (10 * d);
            root.addView(scroll, scrollLp);

            LinearLayout btnRow = new LinearLayout(activity);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(android.view.Gravity.END);
            btnRow.setPadding(0, (int) (14 * d), 0, 0);

            android.widget.Button copyBtn = makeReportPillButton(activity, "Copy Log", palette.primary, 0xFF121417, d);
            android.widget.Button printBtn = makeReportPillButton(activity, "Print Log", 0xFF2B313B, 0xFFECEFF1, d);
            android.widget.Button closeBtn = makeReportPillButton(activity, "Close", 0xFF232830, 0xFFECEFF1, d);

            LinearLayout.LayoutParams lpBtn = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) (38 * d));
            lpBtn.setMargins((int) (6 * d), 0, 0, 0);
            btnRow.addView(copyBtn, lpBtn);
            btnRow.addView(printBtn, lpBtn);
            btnRow.addView(closeBtn, lpBtn);
            root.addView(btnRow);

            StudioFontHelper.applyGlobalFont(activity, root);

            MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
            builder.setView(root);
            androidx.appcompat.app.AlertDialog dialog = builder.create();
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            }
            dialog.show();

            copyBtn.setOnClickListener(v -> copyLogToClipboard(activity, fullReport));
            printBtn.setOnClickListener(v -> printFullLog(activity, fullReport));
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        });
    }

    private static android.widget.Button makeReportPillButton(@NonNull Context ctx, @NonNull String label,
                                                              int bgColor, int textColor, float d) {
        android.widget.Button btn = new android.widget.Button(ctx);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(12f);
        btn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        btn.setPadding((int) (14 * d), 0, (int) (14 * d), 0);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(20f * d);
        btn.setBackground(gd);
        return btn;
    }

    private static void copyLogToClipboard(@NonNull Activity activity, @Nullable String fullReport) {
        String text = fullReport != null ? fullReport : "";
        ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Termux Studio Toolkit Sync Log", text));
            Toast.makeText(activity, "Full sync log copied to clipboard", Toast.LENGTH_SHORT).show();
        }
    }

    /** Prints or saves as PDF the complete Toolkit Sync log via Android's native PrintManager. */
    private static void printFullLog(@NonNull Activity activity, @Nullable String fullReport) {
        final String content = (fullReport == null || fullReport.trim().isEmpty())
            ? "No Toolkit Sync log recorded yet." : fullReport;
        android.print.PrintManager pm = (android.print.PrintManager) activity.getSystemService(Context.PRINT_SERVICE);
        if (pm == null) {
            Toast.makeText(activity, "Print service unavailable on this device", Toast.LENGTH_SHORT).show();
            return;
        }
        pm.print("Termux_Toolkit_Sync_Log", new android.print.PrintDocumentAdapter() {
            private android.print.PrintAttributes mAttrs;
            private List<String> mLines;
            private final int mLinesPerPage = 54;
            private int mPageCount = 1;

            @Override
            public void onLayout(android.print.PrintAttributes oldAttributes,
                                 android.print.PrintAttributes newAttributes,
                                 android.os.CancellationSignal cancellationSignal,
                                 LayoutResultCallback callback,
                                 android.os.Bundle extras) {
                if (cancellationSignal.isCanceled()) {
                    callback.onLayoutCancelled();
                    return;
                }
                mAttrs = newAttributes;
                mLines = new ArrayList<>();
                for (String raw : content.split("\n")) {
                    // Wrap long lines cleanly to ~88 monospace chars per printed page
                    int idx = 0;
                    if (raw.isEmpty()) {
                        mLines.add("");
                    } else {
                        while (idx < raw.length()) {
                            int end = Math.min(raw.length(), idx + 88);
                            mLines.add(raw.substring(idx, end));
                            idx = end;
                        }
                    }
                }
                mPageCount = Math.max(1, (mLines.size() + mLinesPerPage - 1) / mLinesPerPage);
                android.print.PrintDocumentInfo info = new android.print.PrintDocumentInfo
                    .Builder("termux_toolkit_sync_log.pdf")
                    .setContentType(android.print.PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .setPageCount(mPageCount)
                    .build();
                callback.onLayoutFinished(info, true);
            }

            @Override
            public void onWrite(android.print.PageRange[] pages,
                                android.os.ParcelFileDescriptor destination,
                                android.os.CancellationSignal cancellationSignal,
                                WriteResultCallback callback) {
                android.print.pdf.PrintedPdfDocument pdf = new android.print.pdf.PrintedPdfDocument(activity, mAttrs);
                android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                paint.setTypeface(android.graphics.Typeface.MONOSPACE);
                paint.setTextSize(9.5f);
                paint.setColor(android.graphics.Color.BLACK);

                try {
                    for (int p = 0; p < mPageCount; p++) {
                        if (cancellationSignal.isCanceled()) {
                            callback.onWriteCancelled();
                            pdf.close();
                            return;
                        }
                        android.graphics.pdf.PdfDocument.Page page = pdf.startPage(p);
                        android.graphics.Canvas canvas = page.getCanvas();
                        float x = 36f;
                        float y = 44f;
                        int start = p * mLinesPerPage;
                        int end = Math.min(mLines.size(), start + mLinesPerPage);
                        for (int i = start; i < end; i++) {
                            canvas.drawText(mLines.get(i), x, y, paint);
                            y += 13f;
                        }
                        pdf.finishPage(page);
                    }
                    try (FileOutputStream fos = new FileOutputStream(destination.getFileDescriptor())) {
                        pdf.writeTo(fos);
                    }
                    callback.onWriteFinished(new android.print.PageRange[] { android.print.PageRange.ALL_PAGES });
                } catch (Throwable t) {
                    callback.onWriteFailed(t.getMessage());
                } finally {
                    pdf.close();
                }
            }
        }, null);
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
}
