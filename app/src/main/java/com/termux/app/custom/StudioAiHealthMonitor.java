package com.termux.app.custom;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.app.event.SystemEventReceiver;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Autonomous **AI App Health Monitor** baked into Termux Studio.
 *
 * <ul>
 *   <li>Runs periodic global system-wide health audits across every app module, native bridge,
 *       privilege channel, storage mount, AI engine, vault, X11 display, and system constraint
 *       on a user-configurable hourly interval slider (1–24 hours).</li>
 *   <li>Safely auto-fixes minor bugs and broken/stalled modules (restarting dead loopback bridges,
 *       re-syncing PRoot/Termux wrappers &amp; proxy env, cleaning leaked temp/cache files,
 *       refreshing shortcuts &amp; clipboard guard, re-triggering Wireless ADB / Phantom Killer
 *       guards when opted in, and auto-tuning local AI hardware settings).</li>
 *   <li>Communicates directly with whichever AI is currently loaded ({@link StudioLlamaBackend}:
 *       built-in {@code llama.cpp}, external/LAN Local AI server, or Cloud AI) to synthesize a
 *       clear status report on user request (both from Settings and Atlas AI Chat/HUD).</li>
 * </ul>
 */
public final class StudioAiHealthMonitor {

    private static final String LOG_TAG = "StudioAiHealthMonitor";

    public static final String ACTION_AI_HEALTH_AUDIT = "com.termux.action.AI_HEALTH_AUDIT";
    public static final String PREF_ENABLED = "studio_ai_health_monitor_enabled";
    public static final String PREF_INTERVAL_HOURS = "studio_ai_health_interval_hours";
    public static final String PREF_AUTOFIX_ENABLED = "studio_ai_health_autofix_enabled";

    private static final String PREF_LAST_AUDIT_TS = "studio_ai_health_last_ts";
    private static final String PREF_LAST_SCORE = "studio_ai_health_last_score";
    private static final String PREF_LAST_SUMMARY = "studio_ai_health_last_summary";
    private static final String PREF_LAST_REPORT_TEXT = "studio_ai_health_last_report_text";

    public static final int DEFAULT_INTERVAL_HOURS = 4;
    public static final int MIN_INTERVAL_HOURS = 1;
    public static final int MAX_INTERVAL_HOURS = 24;
    private static final int ALARM_REQUEST_CODE = 8892;

    private static final ExecutorService sAuditExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "StudioAiHealthMonitor");
        t.setDaemon(true);
        return t;
    });
    private static final Object sAuditLock = new Object();
    private static final long AUDIT_COALESCE_WINDOW_MS = 2_000L;
    @Nullable private static volatile AuditReport sLatestReport;

    public enum Status {
        OK,
        FIXED,
        WARN,
        ERROR
    }

    public static final class ModuleCheck {
        @NonNull public final String moduleName;
        @NonNull public final Status status;
        @NonNull public final String detail;
        @Nullable public final String fixApplied;

        public ModuleCheck(@NonNull String moduleName,
                           @NonNull Status status,
                           @NonNull String detail,
                           @Nullable String fixApplied) {
            this.moduleName = moduleName;
            this.status = status;
            this.detail = detail;
            this.fixApplied = fixApplied;
        }
    }

    public static final class AuditReport {
        public final long timestampMs;
        public final int scorePercent;
        public final int okCount;
        public final int fixedCount;
        public final int warnCount;
        public final int errorCount;
        @NonNull public final String deviceLabel;
        @NonNull public final String loadedAiLabel;
        public final boolean loadedAiReady;
        @NonNull public final List<ModuleCheck> checks;
        @NonNull public final List<String> autoFixes;

        public AuditReport(long timestampMs,
                           int scorePercent,
                           int okCount,
                           int fixedCount,
                           int warnCount,
                           int errorCount,
                           @NonNull String deviceLabel,
                           @NonNull String loadedAiLabel,
                           boolean loadedAiReady,
                           @NonNull List<ModuleCheck> checks,
                           @NonNull List<String> autoFixes) {
            this.timestampMs = timestampMs;
            this.scorePercent = scorePercent;
            this.okCount = okCount;
            this.fixedCount = fixedCount;
            this.warnCount = warnCount;
            this.errorCount = errorCount;
            this.deviceLabel = deviceLabel;
            this.loadedAiLabel = loadedAiLabel;
            this.loadedAiReady = loadedAiReady;
            this.checks = Collections.unmodifiableList(checks);
            this.autoFixes = Collections.unmodifiableList(autoFixes);
        }

        @NonNull
        public String toCompactSummaryLine() {
            StringBuilder sb = new StringBuilder();
            sb.append("Health ").append(scorePercent).append("%");
            sb.append(" · ").append(okCount + fixedCount).append("/").append(checks.size()).append(" healthy");
            if (fixedCount > 0) sb.append(" (").append(fixedCount).append(" auto-fixed)");
            if (warnCount > 0) sb.append(" · ").append(warnCount).append(" warn");
            if (errorCount > 0) sb.append(" · ").append(errorCount).append(" error");
            return sb.toString();
        }

        @NonNull
        public String toStructuredReportText() {
            StringBuilder sb = new StringBuilder();
            String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(timestampMs));
            sb.append("=== Termux Studio AI Health Report ===\n");
            sb.append("Timestamp: ").append(ts).append("\n");
            sb.append("Device: ").append(deviceLabel).append("\n");
            sb.append("Overall Score: ").append(scorePercent).append("% (")
                .append(okCount).append(" OK, ")
                .append(fixedCount).append(" auto-fixed, ")
                .append(warnCount).append(" warn, ")
                .append(errorCount).append(" error)\n");
            sb.append("Loaded AI: ").append(loadedAiLabel)
                .append(loadedAiReady ? " [READY]" : " [NOT CONFIGURED]").append("\n\n");

            sb.append("Module Status:\n");
            for (ModuleCheck c : checks) {
                sb.append("  [").append(c.status.name()).append("] ")
                    .append(c.moduleName).append(": ").append(c.detail);
                if (c.fixApplied != null && !c.fixApplied.isEmpty()) {
                    sb.append(" | Auto-fix: ").append(c.fixApplied);
                }
                sb.append("\n");
            }

            if (!autoFixes.isEmpty()) {
                sb.append("\nAuto-Fixes Applied (").append(autoFixes.size()).append("):\n");
                for (String f : autoFixes) {
                    sb.append("  • ").append(f).append("\n");
                }
            }
            return sb.toString().trim();
        }
    }

    public interface AuditCallback {
        void onAuditCompleted(@NonNull AuditReport report);
    }

    public interface AiStatusReportCallback {
        void onStatusReportReady(@NonNull AuditReport report,
                                 @NonNull String reportText,
                                 boolean generatedByLoadedAi);
    }

    private StudioAiHealthMonitor() {}

    /* ------------------------------------------------------------------------------------ */
    /* Settings & Scheduling                                                                */
    /* ------------------------------------------------------------------------------------ */

    public static int clampIntervalHours(int hours) {
        return Math.max(MIN_INTERVAL_HOURS, Math.min(MAX_INTERVAL_HOURS, hours));
    }

    public static boolean isEnabled(@NonNull Context context) {
        return StudioPrefsManager.safeGetBoolean(
            StudioPrefsManager.getSharedPreferences(context), PREF_ENABLED, true);
    }

    public static void setEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_ENABLED, enabled)
            .apply();
        if (enabled) {
            schedulePeriodicAudit(context);
        } else {
            cancelPeriodicAudit(context);
        }
    }

    public static int getIntervalHours(@NonNull Context context) {
        int raw = StudioPrefsManager.safeGetInt(
            StudioPrefsManager.getSharedPreferences(context), PREF_INTERVAL_HOURS, DEFAULT_INTERVAL_HOURS);
        return clampIntervalHours(raw);
    }

    public static void setIntervalHours(@NonNull Context context, int hours) {
        int clamped = clampIntervalHours(hours);
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putInt(PREF_INTERVAL_HOURS, clamped)
            .apply();
        if (isEnabled(context)) {
            schedulePeriodicAudit(context);
        }
    }

    public static boolean isAutoFixEnabled(@NonNull Context context) {
        return StudioPrefsManager.safeGetBoolean(
            StudioPrefsManager.getSharedPreferences(context), PREF_AUTOFIX_ENABLED, true);
    }

    public static void setAutoFixEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_AUTOFIX_ENABLED, enabled)
            .apply();
    }

    public static void schedulePeriodicAudit(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        if (!isEnabled(appContext)) {
            cancelPeriodicAudit(appContext);
            return;
        }
        try {
            int hours = getIntervalHours(appContext);
            long intervalMs = hours * 60L * 60L * 1000L;
            PendingIntent pi = buildAlarmPendingIntent(appContext);
            AlarmManager am = (AlarmManager) appContext.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(pi);
                am.setInexactRepeating(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + intervalMs,
                    intervalMs,
                    pi);
                Logger.logInfo(LOG_TAG, "Scheduled AI Health Monitor every " + hours + "h");
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed scheduling AI Health Monitor: " + t.getMessage());
        }
    }

    public static void cancelPeriodicAudit(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        try {
            AlarmManager am = (AlarmManager) appContext.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(buildAlarmPendingIntent(appContext));
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Triggers a lightweight background audit on app startup if enabled and the configured
     * interval has elapsed since the previous audit (or no audit has run yet).
     */
    public static void scheduleStartupAuditIfDue(@NonNull Context context) {
        Context appContext = context.getApplicationContext();
        if (!isEnabled(appContext)) return;
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(appContext);
        long lastTs = sp.getLong(PREF_LAST_AUDIT_TS, 0L);
        long intervalMs = getIntervalHours(appContext) * 60L * 60L * 1000L;
        if (lastTs == 0L || (System.currentTimeMillis() - lastTs) >= intervalMs) {
            runGlobalAuditAsync(appContext, isAutoFixEnabled(appContext), null);
        }
    }

    @NonNull
    private static PendingIntent buildAlarmPendingIntent(@NonNull Context appContext) {
        Intent intent = new Intent(appContext, SystemEventReceiver.class);
        intent.setAction(ACTION_AI_HEALTH_AUDIT);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(appContext, ALARM_REQUEST_CODE, intent, flags);
    }

    /* ------------------------------------------------------------------------------------ */
    /* Global System-Wide Audit & Autonomous Auto-Fixer                                     */
    /* ------------------------------------------------------------------------------------ */

    public static void runGlobalAuditAsync(@NonNull Context context,
                                           boolean allowAutoFix,
                                           @Nullable AuditCallback callback) {
        final Context appContext = context.getApplicationContext();
        final Handler main = initMainHandlerSafe();
        sAuditExecutor.execute(() -> {
            AuditReport report = runGlobalAuditBlocking(appContext, allowAutoFix);
            if (callback != null) {
                if (main != null) {
                    main.post(() -> callback.onAuditCompleted(report));
                } else {
                    callback.onAuditCompleted(report);
                }
            }
        });
    }

    @NonNull
    public static AuditReport runGlobalAuditBlocking(@NonNull Context context, boolean allowAutoFix) {
        final Context appContext = context.getApplicationContext();
        synchronized (sAuditLock) {
            AuditReport recent = sLatestReport;
            if (recent != null && (System.currentTimeMillis() - recent.timestampMs) < AUDIT_COALESCE_WINDOW_MS) {
                return recent;
            }
            List<ModuleCheck> checks = new ArrayList<>();
            List<String> autoFixes = new ArrayList<>();

            // 1. Native Loopback Bridges (Shizuku/Rish, Termux API, SAF, Secret Vault)
            checks.add(auditNativeBridges(appContext, allowAutoFix, autoFixes));

            // 2. Protective Privacy Proxy & Threat Shield
            checks.add(auditProtectiveProxy(appContext, allowAutoFix, autoFixes));

            // 3. Embedded Native rish + Privilege Channels (Shizuku / Wireless ADB / Phantom Killer)
            checks.add(auditPrivilegeChannels(appContext, allowAutoFix, autoFixes));

            // 4. Bootstrap, $PREFIX Wrappers, PRoot Portable Bridge & APT/dpkg Lock Health
            checks.add(auditBootstrapAndPackages(appContext, allowAutoFix, autoFixes));

            // 5. AI Suite Engine, Loaded Backend Readiness & Hardware Auto-Tuning
            checks.add(auditAiSuiteBackend(appContext, allowAutoFix, autoFixes));

            // 6. Secret Safe Vault & Stale Staging Temp Isolation
            checks.add(auditSecretVault(appContext, allowAutoFix, autoFixes));

            // 7. SAF Storage Mounts Persisted URI Validity
            checks.add(auditSafMounts(appContext));

            // 8. Port Tunnels, Clipboard Guard & Dynamic Shortcuts
            checks.add(auditTunnelsClipboardShortcuts(appContext, allowAutoFix));

            // 9. Native X11 / Lorie Display & Runtime Hygiene
            checks.add(auditX11Display());

            // 10. Memory Pressure, Storage Hygiene, Error Log & Battery Optimization
            checks.add(auditSystemHealthAndErrors(appContext, allowAutoFix, autoFixes));

            int ok = 0, fixed = 0, warn = 0, err = 0;
            for (ModuleCheck c : checks) {
                switch (c.status) {
                    case OK: ok++; break;
                    case FIXED: fixed++; break;
                    case WARN: warn++; break;
                    case ERROR: err++; break;
                }
            }
            int score = computeHealthScore(ok, fixed, warn, err);

            String deviceLabel = (Build.MANUFACTURER == null ? "" : Build.MANUFACTURER)
                + " " + (Build.MODEL == null ? "Android" : Build.MODEL)
                + " (Android " + Build.VERSION.RELEASE + " / API " + Build.VERSION.SDK_INT + ")";
            String aiLabel = describeLoadedAi(appContext);
            boolean aiReady = StudioAiConfig.isAiLoadedAndReady(appContext);

            AuditReport report = new AuditReport(
                System.currentTimeMillis(),
                score,
                ok,
                fixed,
                warn,
                err,
                deviceLabel.trim(),
                aiLabel,
                aiReady,
                checks,
                autoFixes);

            sLatestReport = report;
            persistLatestReport(appContext, report);
            Logger.logInfo(LOG_TAG, "AI Health Audit finished: " + report.toCompactSummaryLine());
            return report;
        }
    }

    public static int computeHealthScore(int okCount, int fixedCount, int warnCount, int errorCount) {
        int total = okCount + fixedCount + warnCount + errorCount;
        if (total <= 0) return 100;
        double points = (okCount * 1.0) + (fixedCount * 0.95) + (warnCount * 0.55);
        int pct = (int) Math.round((points / total) * 100.0);
        return Math.max(0, Math.min(100, pct));
    }

    @NonNull
    private static ModuleCheck auditNativeBridges(@NonNull Context ctx, boolean allowAutoFix,
                                                  @NonNull List<String> autoFixes) {
        List<StudioNativeServices.BridgeStatus> snap = StudioNativeServices.getBridgeHealthSnapshot(ctx);
        int down = 0;
        StringBuilder downNames = new StringBuilder();
        for (StudioNativeServices.BridgeStatus b : snap) {
            if (!b.running) {
                down++;
                if (downNames.length() > 0) downNames.append(", ");
                downNames.append(b.name);
            }
        }
        if (down == 0) {
            return new ModuleCheck("Native Loopback Bridges", Status.OK,
                "All " + snap.size() + " internal bridges active (rish, API, SAF, Vault)", null);
        }
        if (allowAutoFix) {
            try {
                StudioNativeServices.ensureStartedBlocking(ctx);
                List<StudioNativeServices.BridgeStatus> after = StudioNativeServices.getBridgeHealthSnapshot(ctx);
                int stillDown = 0;
                for (StudioNativeServices.BridgeStatus b : after) {
                    if (!b.running) stillDown++;
                }
                if (stillDown == 0) {
                    String fix = "Restarted " + down + " stopped bridge(s): " + downNames;
                    autoFixes.add(fix);
                    return new ModuleCheck("Native Loopback Bridges", Status.FIXED,
                        "All " + after.size() + " bridges recovered & listening", fix);
                }
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Bridge auto-fix failed: " + t.getMessage());
            }
        }
        return new ModuleCheck("Native Loopback Bridges", Status.ERROR,
            down + " bridge(s) offline: " + downNames, null);
    }

    @NonNull
    private static ModuleCheck auditProtectiveProxy(@NonNull Context ctx, boolean allowAutoFix,
                                                    @NonNull List<String> autoFixes) {
        boolean enabled = StudioPrefsManager.isProxyTunnelEnabled(ctx);
        StudioProtectiveProxyServer proxy = StudioProtectiveProxyServer.getInstance(ctx);
        if (!enabled) {
            return new ModuleCheck("Protective Proxy Shield", Status.OK,
                "Disabled by user preference", null);
        }
        if (proxy.isRunning()) {
            String detail = "Active on 127.0.0.1:" + proxy.getBoundPort()
                + " (" + proxy.getThreatSignatureCount() + " threat rules, "
                + proxy.getBlockedCount() + " blocked)";
            if (StudioProtectiveProxyServer.isTorChainEnabled(ctx) && !StudioProtectiveProxyServer.isLocalTorReachable()) {
                return new ModuleCheck("Protective Proxy Shield", Status.WARN,
                    detail + " — Tor chain enabled but local tor:9050 is not running (using DoH direct)", null);
            }
            return new ModuleCheck("Protective Proxy Shield", Status.OK, detail, null);
        }
        if (allowAutoFix) {
            try {
                proxy.ensureRunningIfEnabled();
                StudioEnvironmentBridge.syncProxyEnvFile(ctx);
                if (proxy.isRunning()) {
                    String fix = "Restarted Protective Proxy on 127.0.0.1:" + proxy.getBoundPort()
                        + " and synced shell proxy env";
                    autoFixes.add(fix);
                    return new ModuleCheck("Protective Proxy Shield", Status.FIXED,
                        "Recovered on 127.0.0.1:" + proxy.getBoundPort(), fix);
                }
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Protective Proxy auto-fix failed: " + t.getMessage());
            }
        }
        return new ModuleCheck("Protective Proxy Shield", Status.ERROR,
            "Enabled in settings but proxy listener is not running", null);
    }

    @NonNull
    private static ModuleCheck auditPrivilegeChannels(@NonNull Context ctx, boolean allowAutoFix,
                                                      @NonNull List<String> autoFixes) {
        boolean hasRish = StudioNativeServices.hasNativeRishBinary(ctx);
        boolean shizukuReady = StudioSystemBridge.isShizukuAvailable();
        boolean wadbEnabled = WirelessAdbEngine.isToggleEnabled(ctx);
        boolean wadbConnected = WirelessAdbEngine.isConnected(ctx);
        boolean phantomDisabled = StudioPhantomKillerManager.isPhantomKillerDisabled(ctx);

        StringBuilder fixNote = new StringBuilder();
        if (allowAutoFix && wadbEnabled && !wadbConnected && WirelessAdbEngine.isLikelyPaired(ctx)) {
            try {
                WirelessAdbEngine.autoConnectIfPossible(ctx);
                fixNote.append("Triggered Wireless ADB reconnect");
            } catch (Throwable ignored) {}
        }
        if (allowAutoFix && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            && StudioPrefsManager.safeGetBoolean(StudioPrefsManager.getSharedPreferences(ctx),
                StudioPhantomKillerManager.KEY_DISABLE_PHANTOM_KILLER, false)
            && !phantomDisabled && (shizukuReady || wadbConnected
                || StudioSystemBridge.hasSecureSettingsPrivilege(ctx))) {
            try {
                StudioPhantomKillerManager.applyOnStartupAsync(ctx);
                if (fixNote.length() > 0) fixNote.append("; ");
                fixNote.append("Re-applied Android 12+ Phantom Process Killer fix");
            } catch (Throwable ignored) {}
        }

        String summary = "librish.so=" + (hasRish ? "embedded" : "missing")
            + ", Shizuku=" + (shizukuReady ? "ready" : "idle")
            + ", WirelessADB=" + (wadbConnected ? "connected" : (wadbEnabled ? "waiting" : "off"))
            + (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? (", PhantomKiller=" + (phantomDisabled ? "disabled" : "active"))
                : "");

        if (!hasRish) {
            return new ModuleCheck("Native rish & Privileges", Status.ERROR,
                "Embedded librish.so binary missing from nativeLibraryDir (" + summary + ")", null);
        }
        if (fixNote.length() > 0) {
            autoFixes.add(fixNote.toString());
            return new ModuleCheck("Native rish & Privileges", Status.FIXED, summary, fixNote.toString());
        }
        if (wadbEnabled && !wadbConnected) {
            return new ModuleCheck("Native rish & Privileges", Status.WARN, summary, null);
        }
        return new ModuleCheck("Native rish & Privileges", Status.OK, summary, null);
    }

    @NonNull
    private static ModuleCheck auditBootstrapAndPackages(@NonNull Context ctx, boolean allowAutoFix,
                                                         @NonNull List<String> autoFixes) {
        File bash = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "bash");
        File apiEntry = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/libexec/termux-api");
        File prootBridge = new File(StudioEnvironmentBridge.getHostBridgeBinDir(), "rish");
        File dpkgLock = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/var/lib/dpkg/lock-frontend");

        if (!bash.isFile()) {
            return new ModuleCheck("Bootstrap & CLI Wrappers", Status.ERROR,
                "Termux bootstrap ($PREFIX/bin/bash) not installed yet", null);
        }

        boolean wrappersMissing = !apiEntry.isFile() || !prootBridge.isFile();
        if (wrappersMissing && allowAutoFix) {
            try {
                StudioNativeServices.ensureStartedBlocking(ctx);
                StudioEnvironmentBridge.syncAllEnvironments(ctx);
                if (apiEntry.isFile() && prootBridge.isFile()) {
                    String fix = "Restored missing $PREFIX/libexec/termux-api & PRoot bridge wrappers";
                    autoFixes.add(fix);
                    return new ModuleCheck("Bootstrap & CLI Wrappers", Status.FIXED,
                        "Bootstrap, Termux:API shims, and PRoot bridge binaries verified", fix);
                }
            } catch (Throwable ignored) {}
        }

        if (wrappersMissing) {
            return new ModuleCheck("Bootstrap & CLI Wrappers", Status.WARN,
                "Some native CLI shims or PRoot bridges are missing", null);
        }

        // Detect shell-hook drift after apt upgrades (re-appeared second-stage fallback or legacy profile.d bash hooks)
        File fallbackHook = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH
            + "/etc/profile.d/01-termux-bootstrap-second-stage-fallback.sh");
        File legacyAcHook = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH
            + "/etc/profile.d/studio_autocorrect.sh");
        File legacyVaultHook = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH
            + "/etc/profile.d/studio_vault_flag.sh");
        boolean hookDrift = fallbackHook.exists() || legacyAcHook.exists() || legacyVaultHook.exists();
        if (hookDrift && allowAutoFix) {
            try {
                if (fallbackHook.exists()) {
                    com.termux.app.TermuxInstaller.runBootstrapSecondStageIfNeeded(ctx);
                }
                if (legacyAcHook.exists()) StudioCommandAutoCorrect.syncToPrefix(ctx);
                if (legacyVaultHook.exists()) StudioNativeServices.ensureStartedBlocking(ctx);
                if (!fallbackHook.exists() && !legacyAcHook.exists() && !legacyVaultHook.exists()) {
                    String fix = "Cleaned drifted profile.d bootstrap/bash hooks for clean terminal startup";
                    autoFixes.add(fix);
                    return new ModuleCheck("Bootstrap & CLI Wrappers", Status.FIXED,
                        "Bootstrap, Termux:API shims & clean shell startup hooks verified", fix);
                }
            } catch (Throwable ignored) {}
        }

        // Warn if dpkg lock file has been untouched for >30m and might indicate an interrupted apt run
        if (dpkgLock.isFile() && dpkgLock.length() > 0
            && (System.currentTimeMillis() - dpkgLock.lastModified()) > 30L * 60L * 1000L) {
            return new ModuleCheck("Bootstrap & CLI Wrappers", Status.WARN,
                "Bootstrap OK, but a stale dpkg lock file exists — run 'dpkg --configure -a' if apt is stuck", null);
        }
        return new ModuleCheck("Bootstrap & CLI Wrappers", Status.OK,
            "Bootstrap, Termux:API shims & PRoot /opt/termux-studio/bin wrappers healthy", null);
    }

    @NonNull
    private static ModuleCheck auditAiSuiteBackend(@NonNull Context ctx, boolean allowAutoFix,
                                                   @NonNull List<String> autoFixes) {
        String mode = StudioAiConfig.getBackendMode(ctx);
        String label = describeLoadedAi(ctx);
        boolean ready = StudioAiConfig.isAiLoadedAndReady(ctx);

        StudioAiAppOptimizer.TuningResult tune = allowAutoFix
            ? StudioAiAppOptimizer.autoTuneLocalAiForDevice(ctx, false)
            : null;
        if (tune != null && tune.applied) {
            autoFixes.add(tune.summary);
        }

        if (StudioAiConfig.BACKEND_CLOUD.equals(mode) && !ready && allowAutoFix) {
            StudioAiConfig.invalidateAutoFetchCache();
            StudioAiConfig.EffectiveCloudConfig eff = StudioAiConfig.resolveEffectiveCloudConfig(ctx);
            if (!eff.apiKey.isEmpty()) {
                String fix = "Refreshed Cloud AI key via " + eff.sourceLabel;
                autoFixes.add(fix);
                return new ModuleCheck("AI Suite & Loaded Model", Status.FIXED,
                    describeLoadedAi(ctx) + " (key resolved)", fix);
            }
        }

        if (StudioAiConfig.BACKEND_LOCAL_LLAMA.equals(mode)) {
            boolean binInstalled = StudioAiConfig.isLlamaBinaryInstalled();
            boolean running = StudioLlamaBackend.getInstance().isLocalServerHealthy();
            String ggufPath = StudioAiConfig.getActiveGgufPath(ctx);
            boolean ggufOk = !TextUtils.isEmpty(ggufPath) && new File(ggufPath).isFile();
            if (binInstalled && ggufOk) {
                String detail = label + (running ? " (server hot)" : " (lazy-start ready)");
                if (tune != null && tune.applied) {
                    return new ModuleCheck("AI Suite & Loaded Model", Status.FIXED, detail, tune.summary);
                }
                return new ModuleCheck("AI Suite & Loaded Model", Status.OK, detail, null);
            }
            return new ModuleCheck("AI Suite & Loaded Model", Status.WARN,
                "Local llama.cpp selected but " + (!binInstalled ? "llama-server not installed" : "no GGUF model selected"),
                null);
        }

        if (ready) {
            if (tune != null && tune.applied) {
                return new ModuleCheck("AI Suite & Loaded Model", Status.FIXED, label + " ready", tune.summary);
            }
            return new ModuleCheck("AI Suite & Loaded Model", Status.OK, label + " ready", null);
        }
        return new ModuleCheck("AI Suite & Loaded Model", Status.WARN,
            label + " — configure an API key or select a Local AI model to unlock AI reports", null);
    }

    @NonNull
    private static ModuleCheck auditSecretVault(@NonNull Context ctx, boolean allowAutoFix,
                                                @NonNull List<String> autoFixes) {
        boolean init = NativeSecretSafeStore.isVaultInitialized(ctx);
        String tier = NativeSecretSafeStore.getEncryptionTierLabel(ctx);
        if (allowAutoFix && init) {
            try {
                NativeSecretSafeStore.syncVaultCliStateToPrefix(ctx);
            } catch (Throwable ignored) {}
        }
        // Check for leaked .vault_work_* files
        File tmpDir = new File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
        int leaked = 0;
        if (tmpDir.isDirectory()) {
            File[] files = tmpDir.listFiles();
            if (files != null) {
                long cutoff = System.currentTimeMillis() - (30L * 60L * 1000L);
                for (File f : files) {
                    if (f.getName().startsWith(".vault_work_") && f.lastModified() < cutoff) leaked++;
                }
            }
        }
        if (leaked > 0 && allowAutoFix) {
            StudioAiAppOptimizer.HygieneResult res = StudioAiAppOptimizer.runStorageHygiene(ctx);
            if (res.filesRemoved > 0) {
                autoFixes.add(res.summary);
                return new ModuleCheck("Secret Safe Vault", Status.FIXED,
                    tier + " · vault staging cleaned", res.summary);
            }
        }
        if (leaked > 0) {
            return new ModuleCheck("Secret Safe Vault", Status.WARN,
                leaked + " stale .vault_work_* staging file(s) in $PREFIX/tmp", null);
        }
        return new ModuleCheck("Secret Safe Vault", Status.OK,
            (init ? "Initialized (" + tier + ")" : "Ready (not yet populated)"), null);
    }

    @NonNull
    private static ModuleCheck auditSafMounts(@NonNull Context ctx) {
        Map<String, String> mounts = StudioPrefsManager.getSafMounts(ctx);
        if (mounts.isEmpty()) {
            return new ModuleCheck("SAF Storage Mounts", Status.OK,
                "No custom SAF folders mounted", null);
        }
        Set<String> validUris = new HashSet<>();
        try {
            List<UriPermission> perms = ctx.getContentResolver().getPersistedUriPermissions();
            for (UriPermission p : perms) {
                if (p.isReadPermission() && p.getUri() != null) {
                    validUris.add(p.getUri().toString());
                }
            }
        } catch (Throwable ignored) {}

        int broken = 0;
        StringBuilder brokenAliases = new StringBuilder();
        for (Map.Entry<String, String> e : mounts.entrySet()) {
            String uriStr = e.getValue();
            boolean valid = uriStr != null && validUris.contains(uriStr);
            if (!valid && uriStr != null) {
                try {
                    valid = validUris.contains(Uri.parse(uriStr).toString());
                } catch (Throwable ignored) {}
            }
            if (!valid) {
                broken++;
                if (brokenAliases.length() > 0) brokenAliases.append(", ");
                brokenAliases.append(e.getKey());
            }
        }
        if (broken > 0) {
            return new ModuleCheck("SAF Storage Mounts", Status.WARN,
                broken + "/" + mounts.size() + " mount(s) lost Android permission: " + brokenAliases
                    + " (re-mount in SAF Storage)", null);
        }
        return new ModuleCheck("SAF Storage Mounts", Status.OK,
            mounts.size() + " SAF mount(s) verified with active persisted permissions", null);
    }

    @NonNull
    private static ModuleCheck auditTunnelsClipboardShortcuts(@NonNull Context ctx, boolean allowAutoFix) {
        int tunnels = StudioTunnelManager.getInstance().getActiveCount();
        if (allowAutoFix) {
            try {
                StudioClipboardManager.getInstance(ctx).startMonitoring();
            } catch (Throwable ignored) {}
            try {
                StudioDynamicShortcuts.syncDynamicShortcuts(ctx);
            } catch (Throwable ignored) {}
        }
        int clipEntries = StudioClipboardManager.getInstance(ctx).getEntries().size();
        String detail = tunnels + " active tunnel(s), Clipboard Guard (" + clipEntries + " items), Dynamic Shortcuts synced";
        return new ModuleCheck("Tunnels, Clipboard & Shortcuts", Status.OK, detail, null);
    }

    @NonNull
    private static ModuleCheck auditX11Display() {
        File x11SocketDir = new File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, ".X11-unix");
        File x0Lock = new File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, ".X0-lock");
        boolean launching = NativeX11Launcher.isLaunching();
        String detail = "Lorie/X11 embedded · "
            + (launching ? "launching" : (x0Lock.isFile() ? "display :0 lock present" : "standby"))
            + (x11SocketDir.isDirectory() ? " (.X11-unix ready)" : "");
        return new ModuleCheck("Native X11 / Lorie Display", Status.OK, detail, null);
    }

    private static boolean isIgnoringBatteryOptimizations(@NonNull Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    @NonNull
    private static ModuleCheck auditSystemHealthAndErrors(@NonNull Context ctx, boolean allowAutoFix,
                                                          @NonNull List<String> autoFixes) {
        StudioAiAppOptimizer.HygieneResult hygiene = allowAutoFix
            ? StudioAiAppOptimizer.runStorageHygiene(ctx)
            : new StudioAiAppOptimizer.HygieneResult(0, 0L, "Hygiene skipped");
        if (hygiene.filesRemoved > 0) {
            autoFixes.add(hygiene.summary);
        }

        boolean batteryExempt = isIgnoringBatteryOptimizations(ctx);
        List<StudioErrorLogManager.Entry> errors = StudioErrorLogManager.getInstance(ctx).getEntries();
        int majorErrs = 0;
        int medErrs = 0;
        for (StudioErrorLogManager.Entry e : errors) {
            if (e.severity == StudioErrorLogManager.Severity.MAJOR) majorErrs++;
            else if (e.severity == StudioErrorLogManager.Severity.MEDIUM) medErrs++;
        }

        boolean lowRam = false;
        long availMb = 0L;
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                lowRam = mi.lowMemory;
                availMb = mi.availMem / (1024L * 1024L);
            }
        } catch (Throwable ignored) {}

        long freeStorageMb = -1L;
        boolean lowStorage = false;
        try {
            File target = ctx.getFilesDir();
            if (target != null && target.exists()) {
                android.os.StatFs statFs = new android.os.StatFs(target.getAbsolutePath());
                freeStorageMb = statFs.getAvailableBytes() / (1024L * 1024L);
                lowStorage = freeStorageMb < 300L;
            }
        } catch (Throwable ignored) {}

        String detail = "RAM avail=" + (availMb > 0 ? (availMb + " MB") : "n/a")
            + (lowRam ? " (LOW)" : "")
            + (freeStorageMb >= 0 ? (", Disk free=" + freeStorageMb + " MB" + (lowStorage ? " (LOW)" : "")) : "")
            + ", BatteryOpt=" + (batteryExempt ? "unrestricted" : "restricted")
            + ", ErrorLog=" + majorErrs + " major / " + medErrs + " med";

        if (hygiene.filesRemoved > 0 && !lowRam && !lowStorage && batteryExempt && majorErrs == 0) {
            return new ModuleCheck("System, RAM & Error Log", Status.FIXED, detail, hygiene.summary);
        }
        if (lowRam || lowStorage || !batteryExempt || majorErrs > 0) {
            StringBuilder hint = new StringBuilder();
            if (lowStorage) hint.append(" — free up storage (run 'apt clean')");
            if (!batteryExempt) hint.append(" — set Battery to Unrestricted for background reliability");
            return new ModuleCheck("System, RAM & Error Log", Status.WARN,
                detail + hint,
                hygiene.filesRemoved > 0 ? hygiene.summary : null);
        }
        return new ModuleCheck("System, RAM & Error Log", Status.OK, detail, null);
    }

    /* ------------------------------------------------------------------------------------ */
    /* Loaded AI Integration (Atlas Chat/HUD + On-Demand AI Status Report)                  */
    /* ------------------------------------------------------------------------------------ */

    /**
     * Detects natural user requests asking for an app health check or module status report
     * inside Atlas AI Chat or HUD.
     */
    public static boolean isHealthReportRequest(@Nullable String prompt) {
        if (prompt == null) return false;
        String lower = prompt.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) return false;
        if ("/health".equals(lower) || "/status".equals(lower) || "/audit".equals(lower)) {
            return true;
        }
        return lower.contains("health report")
            || lower.contains("status report")
            || lower.contains("app health")
            || lower.contains("health monitor")
            || lower.contains("audit app")
            || lower.contains("audit all modules")
            || lower.contains("check all modules")
            || lower.contains("module health")
            || lower.contains("system health check")
            || lower.contains("check app health");
    }

    /**
     * Compact 1-line summary injected into {@link StudioAiCopilotEngine#getLiveTerminalContext()}
     * so whichever AI is loaded always has live app health awareness without wasting tokens.
     */
    @NonNull
    public static String getCompactAiContextSummary(@NonNull Context context) {
        AuditReport latest = sLatestReport;
        if (latest != null) {
            return latest.toCompactSummaryLine() + " (interval " + getIntervalHours(context) + "h)";
        }
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        String saved = sp.getString(PREF_LAST_SUMMARY, null);
        if (saved != null && !saved.isEmpty()) {
            return saved + " (interval " + getIntervalHours(context) + "h)";
        }
        return "AI Health Monitor active (interval " + getIntervalHours(context) + "h, audit pending)";
    }

    /**
     * Summary line shown on the Settings screen preference item.
     */
    @NonNull
    public static String getSettingsSummary(@NonNull Context context) {
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        long lastTs = sp.getLong(PREF_LAST_AUDIT_TS, 0L);
        String lastSummary = sp.getString(PREF_LAST_SUMMARY, null);
        if (lastTs <= 0L || lastSummary == null || lastSummary.isEmpty()) {
            return "Every " + getIntervalHours(context) + "h · Tap to run a global module audit & AI status report";
        }
        String timeStr = new SimpleDateFormat("MMM d, HH:mm", Locale.US).format(new Date(lastTs));
        return lastSummary + " · Last: " + timeStr;
    }

    /**
     * Runs (or reuses) a global system-wide audit and asks whichever AI is currently loaded to
     * deliver a concise, user-friendly status report + action plan. Gracefully returns the local
     * structured report if no AI backend is configured or reachable.
     */
    public static void askLoadedAiForStatusReport(@NonNull Context context,
                                                  boolean runFreshAudit,
                                                  @NonNull AiStatusReportCallback callback) {
        final Context appContext = context.getApplicationContext();
        final Handler main = initMainHandlerSafe();
        sAuditExecutor.execute(() -> {
            AuditReport cached = sLatestReport;
            AuditReport report = (runFreshAudit || cached == null)
                ? runGlobalAuditBlocking(appContext, isAutoFixEnabled(appContext))
                : cached;
            final String structured = report.toStructuredReportText();

            if (!StudioAiConfig.isAiLoadedAndReady(appContext)) {
                String fallback = structured
                    + "\n\n(No AI model/key is currently loaded — configure Local llama.cpp, a Local AI Server, or a Cloud AI key in AI Suite Settings for AI-synthesized reports.)";
                deliverStatus(main, callback, report, fallback, false);
                return;
            }

            String systemPrompt = "You are Termux Studio's built-in AI App Health Monitor reporting to the user. "
                + "Summarize the live global module audit below clearly and concisely:\n"
                + "1) Overall health score and status.\n"
                + "2) Auto-fixes already applied automatically (if any).\n"
                + "3) Any remaining warnings or errors and the exact short step to resolve each.\n"
                + "Be factual — only report what is in the audit data.";

            StudioLlamaBackend.getInstance().sendQuickCompletion(
                appContext,
                systemPrompt,
                structured,
                420,
                (responseText, err) -> {
                    if (responseText != null && !responseText.trim().isEmpty()) {
                        deliverStatus(main, callback, report, responseText.trim(), true);
                    } else {
                        String fallback = structured
                            + "\n\n(Loaded AI did not respond" + (err != null ? ": " + err : "")
                            + " — showing raw audit report above.)";
                        deliverStatus(main, callback, report, fallback, false);
                    }
                });
        });
    }

    private static void deliverStatus(@Nullable Handler main,
                                      @NonNull AiStatusReportCallback cb,
                                      @NonNull AuditReport report,
                                      @NonNull String text,
                                      boolean fromAi) {
        if (main != null) {
            main.post(() -> cb.onStatusReportReady(report, text, fromAi));
        } else {
            cb.onStatusReportReady(report, text, fromAi);
        }
    }

    @NonNull
    public static String describeLoadedAi(@NonNull Context context) {
        String mode = StudioAiConfig.getBackendMode(context);
        String label = StudioAiConfig.getActiveModelDisplayLabel(context);
        if (StudioAiConfig.BACKEND_LOCAL_LLAMA.equals(mode)) {
            return "Local llama.cpp (" + label + ")";
        } else if (StudioAiConfig.BACKEND_LOCAL_SERVER.equals(mode)) {
            return "Local AI Server (" + label + ")";
        } else {
            return "Cloud AI (" + label + ")";
        }
    }

    private static void persistLatestReport(@NonNull Context ctx, @NonNull AuditReport report) {
        try {
            StudioPrefsManager.getSharedPreferences(ctx).edit()
                .putLong(PREF_LAST_AUDIT_TS, report.timestampMs)
                .putInt(PREF_LAST_SCORE, report.scorePercent)
                .putString(PREF_LAST_SUMMARY, report.toCompactSummaryLine())
                .putString(PREF_LAST_REPORT_TEXT, report.toStructuredReportText())
                .apply();
        } catch (Throwable ignored) {}
    }

    /* ------------------------------------------------------------------------------------ */
    /* Material 3 Interactive Health Monitor Dialog (accessible from Settings)              */
    /* ------------------------------------------------------------------------------------ */

    public static void showHealthMonitorDialog(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        int dp8 = StudioThemeEngine.dpToPx(activity, 8);
        int dp12 = StudioThemeEngine.dpToPx(activity, 12);
        int dp16 = StudioThemeEngine.dpToPx(activity, 16);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp16, dp8, dp16, dp8);
        scroll.addView(root);

        TextView headerSummary = new TextView(activity);
        headerSummary.setTextSize(14f);
        headerSummary.setTypeface(Typeface.DEFAULT_BOLD);
        headerSummary.setTextColor(palette.primaryLight);
        headerSummary.setText("Running global system-wide audit…");
        root.addView(headerSummary);

        TextView metaText = new TextView(activity);
        metaText.setTextSize(12f);
        metaText.setTextColor(0xB3ECEFF1);
        metaText.setPadding(0, dp8 / 2, 0, dp12);
        metaText.setText("Schedule: every " + getIntervalHours(activity) + "h · Auto-Fix: "
            + (isAutoFixEnabled(activity) ? "ON" : "OFF")
            + " · Loaded AI: " + describeLoadedAi(activity));
        root.addView(metaText);

        // Action chips row
        LinearLayout actionsRow = new LinearLayout(activity);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);
        actionsRow.setPadding(0, 0, 0, dp12);

        TextView runAuditBtn = makeActionChip(activity, "Run Audit & Auto-Fix", palette.primary);
        TextView askAiBtn = makeActionChip(activity, "Ask Loaded AI Report", 0xFF2B323C);
        LinearLayout.LayoutParams gapLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gapLp.setMarginStart(dp8);
        actionsRow.addView(runAuditBtn);
        actionsRow.addView(askAiBtn, gapLp);
        root.addView(actionsRow);

        // AI Report Box (hidden until requested)
        TextView aiReportBox = new TextView(activity);
        aiReportBox.setTextSize(12.5f);
        aiReportBox.setTextColor(0xFFECEFF1);
        aiReportBox.setPadding(dp12, dp12, dp12, dp12);
        aiReportBox.setVisibility(View.GONE);
        GradientDrawable aiBg = new GradientDrawable();
        aiBg.setColor(0xFF222831);
        aiBg.setCornerRadius(StudioThemeEngine.dpToPx(activity, 14));
        aiBg.setStroke(1, palette.primary);
        aiReportBox.setBackground(aiBg);
        LinearLayout.LayoutParams aiLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        aiLp.bottomMargin = dp12;
        root.addView(aiReportBox, aiLp);

        LinearLayout checksContainer = new LinearLayout(activity);
        checksContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(checksContainer);

        final Runnable[] renderAudit = new Runnable[1];
        renderAudit[0] = () -> {
            headerSummary.setText("Auditing all modules & processes…");
            runAuditBtn.setEnabled(false);
            runGlobalAuditAsync(activity, isAutoFixEnabled(activity), report -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                runAuditBtn.setEnabled(true);
                headerSummary.setText(report.toCompactSummaryLine());
                metaText.setText("Schedule: every " + getIntervalHours(activity) + "h · Auto-Fix: "
                    + (isAutoFixEnabled(activity) ? "ON" : "OFF")
                    + " · Loaded AI: " + report.loadedAiLabel);
                populateModuleRows(activity, checksContainer, report);
                StudioFontHelper.applyGlobalFont(activity, root);
            });
        };

        runAuditBtn.setOnClickListener(v -> renderAudit[0].run());

        askAiBtn.setOnClickListener(v -> {
            askAiBtn.setEnabled(false);
            aiReportBox.setVisibility(View.VISIBLE);
            aiReportBox.setText("Contacting loaded AI (" + describeLoadedAi(activity) + ") with live health telemetry…");
            askLoadedAiForStatusReport(activity, true, (report, reportText, fromAi) -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                askAiBtn.setEnabled(true);
                headerSummary.setText(report.toCompactSummaryLine());
                populateModuleRows(activity, checksContainer, report);
                String prefix = fromAi
                    ? ("AI Status Report (" + report.loadedAiLabel + "):\n\n")
                    : "Local Health Status Report:\n\n";
                aiReportBox.setText(prefix + reportText);
                StudioFontHelper.applyGlobalFont(activity, root);
            });
        });

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity)
            .setTitle("AI App Health Monitor")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .setNeutralButton("Optimize AI Now", (d, w) -> {
                sAuditExecutor.execute(() -> {
                    StudioAiAppOptimizer.TuningResult tr = StudioAiAppOptimizer.autoTuneLocalAiForDevice(activity, true);
                    StudioAiAppOptimizer.HygieneResult hr = StudioAiAppOptimizer.runStorageHygiene(activity);
                    String msg = tr.summary + " · " + hr.summary;
                    activity.runOnUiThread(() -> Toast.makeText(activity, msg, Toast.LENGTH_LONG).show());
                });
            });

        StudioDialogHelper.showThemedDialog(activity, builder);
        renderAudit[0].run();
    }

    private static void populateModuleRows(@NonNull Activity activity,
                                           @NonNull LinearLayout container,
                                           @NonNull AuditReport report) {
        container.removeAllViews();
        int dp6 = StudioThemeEngine.dpToPx(activity, 6);
        int dp10 = StudioThemeEngine.dpToPx(activity, 10);

        for (ModuleCheck check : report.checks) {
            LinearLayout card = new LinearLayout(activity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp10, dp6 + 2, dp10, dp6 + 2);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF1F2329);
            bg.setCornerRadius(StudioThemeEngine.dpToPx(activity, 12));
            card.setBackground(bg);

            LinearLayout top = new LinearLayout(activity);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            TextView badge = new TextView(activity);
            badge.setText(check.status.name());
            badge.setTextSize(10f);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setTextColor(Color.WHITE);
            badge.setPadding(dp6 + 2, 2, dp6 + 2, 2);
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setCornerRadius(StudioThemeEngine.dpToPx(activity, 8));
            badgeBg.setColor(statusColor(check.status));
            badge.setBackground(badgeBg);
            top.addView(badge);

            TextView name = new TextView(activity);
            name.setText("  " + check.moduleName);
            name.setTextSize(13f);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setTextColor(Color.WHITE);
            top.addView(name);
            card.addView(top);

            TextView detail = new TextView(activity);
            detail.setText(check.detail);
            detail.setTextSize(12f);
            detail.setTextColor(0xCCECEFF1);
            detail.setPadding(0, 4, 0, 0);
            card.addView(detail);

            if (check.fixApplied != null && !check.fixApplied.isEmpty()) {
                TextView fix = new TextView(activity);
                fix.setText("Auto-fixed: " + check.fixApplied);
                fix.setTextSize(11.5f);
                fix.setTextColor(0xFF69F0AE);
                fix.setPadding(0, 3, 0, 0);
                card.addView(fix);
            }

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp6;
            container.addView(card, lp);
        }
    }

    private static int statusColor(@NonNull Status status) {
        switch (status) {
            case OK: return 0xFF2E7D32;
            case FIXED: return 0xFF00838F;
            case WARN: return 0xFFEF6C00;
            case ERROR:
            default: return 0xFFC62828;
        }
    }

    @NonNull
    private static TextView makeActionChip(@NonNull Activity activity, @NonNull String label, int bgColor) {
        TextView tv = new TextView(activity);
        tv.setText(label);
        tv.setTextSize(12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(Color.WHITE);
        int hPad = StudioThemeEngine.dpToPx(activity, 12);
        int vPad = StudioThemeEngine.dpToPx(activity, 7);
        tv.setPadding(hPad, vPad, hPad, vPad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(StudioThemeEngine.dpToPx(activity, 18));
        tv.setBackground(bg);
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    @Nullable
    private static Handler initMainHandlerSafe() {
        try {
            Looper looper = Looper.getMainLooper();
            return looper != null ? new Handler(looper) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
