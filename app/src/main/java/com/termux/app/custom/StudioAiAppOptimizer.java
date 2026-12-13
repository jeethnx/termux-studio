package com.termux.app.custom;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Baked-in AI &amp; system optimization utilities for Termux Studio:
 * <ul>
 *   <li><b>Adaptive Local AI Hardware Auto-Tuner:</b> Picks thermal-safe {@code llama.cpp} thread
 *       counts and context window sizes based on device CPU topology and total RAM without
 *       overwriting manual user settings.</li>
 *   <li><b>Instant Error &amp; Command Failure Triage:</b> Provides deterministic zero-latency
 *       diagnosis for common Termux/Android failures (Phantom Process Killer signal 9, dpkg locks,
 *       SAF/storage permissions, missing libraries, connection refused) and seamlessly escalates
 *       to whichever AI backend is loaded ({@link StudioLlamaBackend}) for tailored fixes.</li>
 *   <li><b>Proactive Storage &amp; Temp Hygiene:</b> Safely prunes leaked {@code .vault_work_*}
 *       staging files and expired cache artifacts to keep app storage lean.</li>
 *   <li><b>Smart Session Title Formatter:</b> Turns verbose paths and shell commands into clean,
 *       scannable terminal tab titles.</li>
 * </ul>
 */
public final class StudioAiAppOptimizer {

    private static final String LOG_TAG = "StudioAiAppOptimizer";
    private static final String PREF_AUTOTUNE_APPLIED = "studio_ai_hardware_autotune_v1";
    private static final long VAULT_TMP_MAX_AGE_MS = 30L * 60L * 1000L;     // 30 minutes
    private static final long CACHE_TMP_MAX_AGE_MS = 24L * 60L * 60L * 1000L; // 24 hours

    private static final Pattern CMD_NOT_FOUND_PATTERN = Pattern.compile(
        "(?i)(?:bash:|sh:|zsh:)?\\s*([a-zA-Z0-9._+-]+):\\s*command not found");
    private static final Pattern PY_MODULE_PATTERN = Pattern.compile(
        "No module named ['\"]([A-Za-z0-9._-]+)['\"]");
    private static final Pattern NODE_MODULE_PATTERN = Pattern.compile(
        "Cannot find module ['\"]([^'\"./][^'\"]*)['\"]");
    private static final Pattern SCRIPT_PERM_DENIED_PATTERN = Pattern.compile(
        "([./A-Za-z0-9_-]+(?:\\.sh)?)\\s*:\\s*Permission denied");
    private static final Pattern DANGEROUS_CMD_PATTERN = Pattern.compile(
        "(?i)(?:^|[;&|`(]\\s*)(?:"
            + "rm\\s+[^\\n;&|]*-(?:[a-zA-Z]*r[a-zA-Z]*f|[a-zA-Z]*f[a-zA-Z]*r)[^\\n;&|]*(?:\\s+/|\\s+~|\\s+\\$HOME|\\s+\\$PREFIX|\\s+\\*)(?:\\s|$)"
            + "|mkfs(?:\\.[a-z0-9]+)?\\b"
            + "|dd\\s+[^\\n;&|]*\\bof=/dev/"
            + "|shred\\b|wipefs\\b|fdisk\\b"
            + "|chmod\\s+-R\\s+777\\s+/"
            + "|reboot\\b|poweroff\\b|shutdown\\b"
            + "|:\\(\\)\\s*\\{"
            + "|>\\s*/dev/(?:sd|mmcblk|block|nvme)"
            + ")");
    private static final Pattern SECRET_KV_PATTERN = Pattern.compile(
        "(?i)\\b(api[_-]?key|access[_-]?token|auth[_-]?token|bearer|password|passwd|secret[_-]?key|client[_-]?secret|private[_-]?key)(\\s*[:=]\\s*['\"]?)([^\\s'\"`,;]{6,})");
    private static final Pattern SECRET_TOKEN_PATTERN = Pattern.compile(
        "\\b(?:sk-(?:proj-|ant-)?[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|gsk_[A-Za-z0-9]{20,}|xai-[A-Za-z0-9_-]{16,}|eyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,})\\b");

    public static final class TuningResult {
        public final boolean applied;
        public final int recommendedThreads;
        public final int recommendedCtx;
        public final long totalRamMb;
        @NonNull public final String summary;

        public TuningResult(boolean applied, int recommendedThreads, int recommendedCtx,
                            long totalRamMb, @NonNull String summary) {
            this.applied = applied;
            this.recommendedThreads = recommendedThreads;
            this.recommendedCtx = recommendedCtx;
            this.totalRamMb = totalRamMb;
            this.summary = summary;
        }
    }

    public static final class HygieneResult {
        public final int filesRemoved;
        public final long bytesFreed;
        @NonNull public final String summary;

        public HygieneResult(int filesRemoved, long bytesFreed, @NonNull String summary) {
            this.filesRemoved = filesRemoved;
            this.bytesFreed = bytesFreed;
            this.summary = summary;
        }
    }

    public static final class ErrorDiagnosis {
        @NonNull public final String explanation;
        @Nullable public final String suggestedCommand;
        public final boolean fromLoadedAi;

        public ErrorDiagnosis(@NonNull String explanation,
                              @Nullable String suggestedCommand,
                              boolean fromLoadedAi) {
            this.explanation = explanation;
            this.suggestedCommand = suggestedCommand;
            this.fromLoadedAi = fromLoadedAi;
        }
    }

    public interface DiagnosisCallback {
        void onDiagnosisReady(@NonNull ErrorDiagnosis diagnosis);
    }

    private StudioAiAppOptimizer() {}

    /* ------------------------------------------------------------------------------------ */
    /* 1. Adaptive Local AI Hardware Auto-Tuner (Samsung / Pixel big.LITTLE + RAM aware)    */
    /* ------------------------------------------------------------------------------------ */

    /**
     * Computes a thermal-safe {@code llama.cpp} thread count for mobile big.LITTLE SoCs
     * (Snapdragon, Exynos, Tensor): uses half of logical cores clamped to {@code [2, 6]} so
     * inference stays fast without triggering thermal throttling or starving the Android UI.
     */
    public static int computeRecommendedLlamaThreads(int cpuCores) {
        int safeCores = Math.max(2, cpuCores);
        return Math.max(2, Math.min(6, safeCores / 2));
    }

    /**
     * Computes an optimal KV-cache context size based on physical RAM so on-device GGUF models
     * avoid Android LMK kills on 4–8 GB devices while utilizing larger windows on 12–16 GB phones.
     */
    public static int computeRecommendedLlamaContext(long totalRamBytes) {
        long ramGb = totalRamBytes / (1024L * 1024L * 1024L);
        if (ramGb >= 14L) return 8192;
        if (ramGb >= 7L) return 4096;
        return 2048;
    }

    /**
     * Auto-tunes local {@code llama.cpp} context size on first run (or when {@code force} is true)
     * without clobbering manual user overrides.
     */
    @NonNull
    public static TuningResult autoTuneLocalAiForDevice(@NonNull Context context, boolean force) {
        Context appContext = context.getApplicationContext();
        int cores = Math.max(2, Runtime.getRuntime().availableProcessors());
        long totalRamBytes = queryTotalRamBytes(appContext);
        long totalRamMb = totalRamBytes > 0L ? (totalRamBytes / (1024L * 1024L)) : 0L;

        int recThreads = computeRecommendedLlamaThreads(cores);
        int recCtx = totalRamBytes > 0L ? computeRecommendedLlamaContext(totalRamBytes) : 4096;

        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(appContext);
        boolean alreadyApplied = sp.getBoolean(PREF_AUTOTUNE_APPLIED, false);
        if (!force && alreadyApplied) {
            return new TuningResult(false, recThreads, recCtx, totalRamMb,
                "Already hardware-tuned (" + recThreads + " threads, ctx " + StudioAiConfig.getLlamaContextSize(appContext) + ")");
        }

        boolean changed = false;
        int currentCtx = StudioAiConfig.getLlamaContextSize(appContext);
        if (force || currentCtx == 4096) {
            if (currentCtx != recCtx) {
                StudioAiConfig.setLlamaContextSize(appContext, recCtx);
                changed = true;
            }
        }
        // Keep threads in Auto (0) unless forced, or set optimal thread count when forced
        if (force) {
            StudioAiConfig.setLlamaThreads(appContext, recThreads);
            changed = true;
        }
        sp.edit().putBoolean(PREF_AUTOTUNE_APPLIED, true).apply();

        String summary = "Auto-tuned AI for " + cores + " cores / "
            + (totalRamMb > 0 ? (totalRamMb + " MB RAM") : "device RAM")
            + " → ctx=" + recCtx + ", threads=" + recThreads;
        Logger.logInfo(LOG_TAG, summary);
        return new TuningResult(changed, recThreads, recCtx, totalRamMb, summary);
    }

    public static long queryTotalRamBytes(@NonNull Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                return mi.totalMem;
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    /* ------------------------------------------------------------------------------------ */
    /* 2. Proactive Storage, Temp & Stale Lock Hygiene                                      */
    /* ------------------------------------------------------------------------------------ */

    @NonNull
    public static HygieneResult runStorageHygiene(@NonNull Context context) {
        int removed = 0;
        long freed = 0L;
        long now = System.currentTimeMillis();

        // 1. Prune leaked Secret Vault staging temp files older than 30 minutes in $PREFIX/tmp
        File tmpDir = new File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
        if (tmpDir.isDirectory()) {
            File[] tmpFiles = tmpDir.listFiles();
            if (tmpFiles != null) {
                for (File f : tmpFiles) {
                    String name = f.getName();
                    if ((name.startsWith(".vault_work_") || name.startsWith(".studio_tmp_"))
                        && (now - f.lastModified()) > VAULT_TMP_MAX_AGE_MS) {
                        long sz = safeLengthRecursive(f);
                        if (deleteRecursive(f)) {
                            removed++;
                            freed += sz;
                        }
                    }
                }
            }
        }

        // 2. Prune stale preview/shared cache files older than 24h in app cacheDir
        File cacheDir = context.getCacheDir();
        if (cacheDir != null && cacheDir.isDirectory()) {
            File[] dirsToCheck = new File[]{
                new File(cacheDir, "shared"),
                new File(cacheDir, "studio_preview_cache"),
                new File(cacheDir, "image_cache")
            };
            for (File sub : dirsToCheck) {
                if (!sub.isDirectory()) continue;
                File[] children = sub.listFiles();
                if (children == null) continue;
                for (File child : children) {
                    if ((now - child.lastModified()) > CACHE_TMP_MAX_AGE_MS) {
                        long sz = safeLengthRecursive(child);
                        if (deleteRecursive(child)) {
                            removed++;
                            freed += sz;
                        }
                    }
                }
            }
        }

        String summary = removed == 0
            ? "Storage & temp directories are clean"
            : ("Cleaned " + removed + " stale temp item(s), freed " + formatSize(freed));
        return new HygieneResult(removed, freed, summary);
    }

    /* ------------------------------------------------------------------------------------ */
    /* 3. Instant Error Triage + Loaded-AI Error Doctor                                     */
    /* ------------------------------------------------------------------------------------ */

    /**
     * Zero-latency deterministic error classifier for the most common Termux, APT, SSH,
     * Android 12+ Phantom Process Killer, and loopback bridge errors.
     */
    @NonNull
    public static ErrorDiagnosis triageErrorLocally(@Nullable String source, @Nullable String errorMessage) {
        String raw = errorMessage == null ? "" : errorMessage.trim();
        String lower = raw.toLowerCase(Locale.ROOT);

        if (lower.contains("signal 9") || lower.contains("sigkill") || lower.contains("exit 137")
            || lower.contains("phantom process")) {
            return new ErrorDiagnosis(
                "Process was terminated with SIGKILL (signal 9) — commonly caused by Android 12+ Phantom Process Killer or low RAM. Enable 'Disable Phantom Process Killer' in Studio Settings (via Shizuku or Wireless ADB) and keep Termux exempt from battery optimization.",
                null,
                false);
        }
        if (lower.contains("could not get lock") || lower.contains("dpkg was interrupted")
            || lower.contains("dpkg: error") || lower.contains("unable to lock the administration directory")) {
            return new ErrorDiagnosis(
                "APT/dpkg was interrupted or holds a stale lock from an earlier install. Repair interrupted packages safely before retrying.",
                "dpkg --configure -a && apt --fix-broken install -y",
                false);
        }
        if (lower.contains("unable to locate package") || lower.contains("404  not found")) {
            return new ErrorDiagnosis(
                "Package index is stale or the selected mirror is out of sync. Refresh APT package lists (or switch mirrors in Studio Repo Changer).",
                "pkg update",
                false);
        }
        if (lower.contains("no space left on device") || lower.contains("enospc")) {
            return new ErrorDiagnosis(
                "Device or app storage ran out of free space. Clean cached APT .deb archives and temporary build files.",
                "apt clean && rm -rf \"$PREFIX/tmp/.studio_tmp_\"*",
                false);
        }
        if (lower.contains("cannot link executable") || lower.contains("needed by")
            || lower.contains("library") && lower.contains("not found")) {
            return new ErrorDiagnosis(
                "Shared library ABI mismatch after a partial upgrade. Upgrade all installed packages together so linked .so versions match.",
                "pkg upgrade -y",
                false);
        }
        if (lower.contains("host key verification failed") || lower.contains("remote host identification has changed")) {
            return new ErrorDiagnosis(
                "The remote SSH server's host fingerprint changed since your last connection. Verify the server identity, then refresh the entry in ~/.ssh/known_hosts.",
                null,
                false);
        }
        if (lower.contains("permission denied (publickey")) {
            return new ErrorDiagnosis(
                "SSH public-key authentication was rejected. Bind the right SSH key in Secret Safe Vault or verify the key is loaded on the remote authorized_keys file.",
                null,
                false);
        }
        if (lower.contains("connection refused") || lower.contains("econnrefused")) {
            return new ErrorDiagnosis(
                "Target service is not listening on that port yet (or a local Termux Studio bridge restarted). Verify the service is running or run an AI Health Audit to restart bridges.",
                null,
                false);
        }
        if (lower.contains("release file for") && (lower.contains("not valid yet") || lower.contains("expired"))
            || lower.contains("badsig") || lower.contains("gpg error")) {
            return new ErrorDiagnosis(
                "APT repository metadata or signing key failed verification (often caused by mirror sync lag or device clock skew). Refresh package lists or switch mirrors.",
                "pkg update -y",
                false);
        }
        if (lower.contains("ssl certificate problem") || lower.contains("certificate_verify_failed")
            || lower.contains("unable to get local issuer certificate")) {
            return new ErrorDiagnosis(
                "TLS/SSL root certificate validation failed. Refreshing Termux's ca-certificates bundle resolves most HTTPS verification errors.",
                "pkg install -y ca-certificates",
                false);
        }
        if (lower.contains("temporary failure resolving") || lower.contains("could not resolve host")
            || lower.contains("name or service not known")) {
            return new ErrorDiagnosis(
                "DNS hostname lookup failed. Verify Wi-Fi/mobile connectivity, VPN, or Protective Proxy DoH settings before retrying.",
                null,
                false);
        }
        if (lower.contains("address already in use") || lower.contains("eaddrinuse")) {
            return new ErrorDiagnosis(
                "Another process is already bound to that TCP/UDP port. Inspect active listeners to find and stop the conflicting PID.",
                "ss -tulpn",
                false);
        }
        Matcher pyMatcher = PY_MODULE_PATTERN.matcher(raw);
        if (pyMatcher.find()) {
            String mod = pyMatcher.group(1);
            if (mod != null && !mod.isEmpty()) {
                return new ErrorDiagnosis(
                    "Python module '" + mod + "' is not installed in the active environment.",
                    "pip install " + mod,
                    false);
            }
        }
        Matcher nodeMatcher = NODE_MODULE_PATTERN.matcher(raw);
        if (nodeMatcher.find()) {
            String mod = nodeMatcher.group(1);
            if (mod != null && !mod.isEmpty() && mod.matches("[a-zA-Z0-9@._/-]{1,64}")) {
                return new ErrorDiagnosis(
                    "Node.js package '" + mod + "' is missing from node_modules.",
                    "npm install " + mod,
                    false);
            }
        }
        if (lower.contains("permission denied") && (lower.contains("/storage") || lower.contains("sdcard"))) {
            return new ErrorDiagnosis(
                "Android scoped storage blocked direct filesystem access. Run termux-setup-storage or mount the folder via Studio SAF Mounts.",
                "termux-setup-storage",
                false);
        }
        Matcher scriptPerm = SCRIPT_PERM_DENIED_PATTERN.matcher(raw);
        if (scriptPerm.find()) {
            String path = scriptPerm.group(1);
            if (path != null && (path.startsWith("./") || path.endsWith(".sh"))) {
                return new ErrorDiagnosis(
                    "Script '" + path + "' does not have execute (+x) permission yet.",
                    "chmod +x " + path,
                    false);
            }
        }
        if (lower.contains("not a git repository")) {
            return new ErrorDiagnosis(
                "Current directory is not inside a Git repository. Initialize one or cd into your project folder.",
                "git init",
                false);
        }
        Matcher cmdMatcher = CMD_NOT_FOUND_PATTERN.matcher(raw);
        if (cmdMatcher.find()) {
            String missingCmd = cmdMatcher.group(1);
            if (missingCmd != null && !missingCmd.isEmpty() && missingCmd.matches("[a-zA-Z0-9._+-]{1,40}")) {
                return new ErrorDiagnosis(
                    "Command '" + missingCmd + "' is not installed in $PATH. Install the package providing it via pkg.",
                    "pkg search " + missingCmd,
                    false);
            }
        }
        return new ErrorDiagnosis(
            "Error detected in " + (source == null || source.trim().isEmpty() ? "session" : source.trim())
                + ". Check the command syntax, permissions, and environment variables, or ask your loaded AI for deeper analysis.",
            null,
            false);
    }

    /**
     * Safety gate preventing any AI-hallucinated destructive command from ever being exposed as a
     * 1-tap {@code Run} action in Error Doctor or Copilot.
     */
    public static boolean isCommandSafeForOneTap(@Nullable String command) {
        if (command == null) return false;
        String trimmed = command.trim();
        if (trimmed.isEmpty() || trimmed.length() > 240) return false;
        return !DANGEROUS_CMD_PATTERN.matcher(trimmed).find();
    }

    /**
     * Redacts API keys, Bearer tokens, JWTs, and inline credentials from terminal output before
     * sending live context to Cloud or Local AI backends.
     */
    @NonNull
    public static String redactSecretsForAi(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String step1 = SECRET_TOKEN_PATTERN.matcher(raw).replaceAll("[REDACTED_TOKEN]");
        return SECRET_KV_PATTERN.matcher(step1).replaceAll("$1$2[REDACTED]");
    }

    /**
     * Diagnoses an error using whichever AI backend is currently loaded (Local {@code llama.cpp},
     * Local AI Server, or Cloud AI). Automatically falls back to {@link #triageErrorLocally} if no
     * AI is loaded or the AI request fails, always invoking {@code callback} on the main thread.
     */
    public static void diagnoseErrorWithLoadedAi(@NonNull Context context,
                                                 @Nullable String source,
                                                 @NonNull String errorMessage,
                                                 @NonNull DiagnosisCallback callback) {
        final Context appContext = context.getApplicationContext();
        final ErrorDiagnosis localFallback = triageErrorLocally(source, errorMessage);
        final Handler main = new Handler(Looper.getMainLooper());

        if (!StudioAiConfig.isAiLoadedAndReady(appContext)) {
            main.post(() -> callback.onDiagnosisReady(localFallback));
            return;
        }

        String systemPrompt = "You are Termux Studio's built-in Error Doctor on Android (Termux). "
            + "Given a terminal/module error, explain the root cause in 1-2 short sentences and, if "
            + "a single safe shell command fixes it, place ONLY that command in a fenced ```sh block. "
            + "Never suggest destructive commands (rm -rf /, wiping user data).";
        String userPrompt = "Source: " + (source == null ? "terminal" : source)
            + "\nError: " + redactSecretsForAi(errorMessage)
            + (localFallback.suggestedCommand != null
                ? ("\nLocal heuristic hint: " + localFallback.suggestedCommand)
                : "");

        StudioLlamaBackend.getInstance().sendQuickCompletion(
            appContext,
            systemPrompt,
            userPrompt,
            260,
            (responseText, err) -> {
                if (responseText != null && !responseText.trim().isEmpty()) {
                    String trimmed = StudioLlamaBackend.stripReasoningTags(responseText).trim();
                    String cmd = StudioLlamaBackend.extractFirstShellCommand(trimmed);
                    if (cmd != null && !isCommandSafeForOneTap(cmd)) {
                        cmd = null;
                    }
                    if ((cmd == null || cmd.trim().isEmpty()) && localFallback.suggestedCommand != null) {
                        cmd = localFallback.suggestedCommand;
                    }
                    final String finalCmd = (cmd != null && !cmd.trim().isEmpty() && isCommandSafeForOneTap(cmd))
                        ? cmd.trim() : null;
                    main.post(() -> callback.onDiagnosisReady(new ErrorDiagnosis(
                        trimmed.isEmpty() ? localFallback.explanation : trimmed, finalCmd, true)));
                } else {
                    main.post(() -> callback.onDiagnosisReady(localFallback));
                }
            });
    }

    /* ------------------------------------------------------------------------------------ */
    /* 4. Smart Session Title Optimizer                                                     */
    /* ------------------------------------------------------------------------------------ */

    /**
     * Normalizes verbose shell titles or long {@code /data/data/com.termux/files/home/...} paths
     * into concise, readable tab labels (e.g. {@code git · termux-app}, {@code ssh · server}).
     */
    @NonNull
    public static String deriveSmartSessionTitle(@Nullable String rawTitle, @Nullable String cwd) {
        String title = rawTitle == null ? "" : rawTitle.trim();
        String dir = cwd == null ? "" : cwd.trim();

        String home = TermuxConstants.TERMUX_HOME_DIR_PATH;
        if (!dir.isEmpty() && home != null && !home.isEmpty()) {
            if (dir.equals(home)) {
                dir = "~";
            } else if (dir.startsWith(home + "/")) {
                dir = "~/" + dir.substring(home.length() + 1);
            }
        }

        String leafDir = "";
        if (!dir.isEmpty()) {
            String trimmedDir = dir.endsWith("/") && dir.length() > 1
                ? dir.substring(0, dir.length() - 1) : dir;
            int slash = trimmedDir.lastIndexOf('/');
            leafDir = (slash >= 0 && slash + 1 < trimmedDir.length())
                ? trimmedDir.substring(slash + 1) : trimmedDir;
        }

        if (title.isEmpty() || "bash".equalsIgnoreCase(title) || "sh".equalsIgnoreCase(title)
            || "zsh".equalsIgnoreCase(title) || "login".equalsIgnoreCase(title)) {
            if (!leafDir.isEmpty()) return leafDir;
            return title.isEmpty() ? "shell" : title;
        }

        // Strip common user@host: prefix from PS1 window titles
        int colonIdx = title.indexOf(": ");
        if (colonIdx > 0 && title.substring(0, colonIdx).contains("@")) {
            title = title.substring(colonIdx + 2).trim();
        }
        if (home != null && !home.isEmpty() && title.startsWith(home)) {
            title = "~" + title.substring(home.length());
        }

        // If title looks like a command ("python3 server.py --port 8080"), compact it
        if (!title.startsWith("~") && !title.startsWith("/") && title.contains(" ")) {
            String[] parts = title.split("\\s+");
            if (parts.length >= 2) {
                String cmd = parts[0];
                String arg = "";
                for (int i = 1; i < parts.length; i++) {
                    if (!parts[i].startsWith("-")) {
                        arg = parts[i];
                        break;
                    }
                }
                if (!arg.isEmpty()) {
                    int slash = arg.lastIndexOf('/');
                    if (slash >= 0 && slash + 1 < arg.length()) arg = arg.substring(slash + 1);
                    String combined = cmd + " \u00b7 " + arg;
                    return combined.length() > 26 ? combined.substring(0, 25) + "\u2026" : combined;
                }
            }
        }

        if (!leafDir.isEmpty() && !title.contains(leafDir) && title.length() <= 10
            && !title.startsWith("~") && !title.startsWith("/")) {
            return title + " \u00b7 " + leafDir;
        }

        return title.length() > 26 ? title.substring(0, 25) + "\u2026" : title;
    }

    /* ------------------------------------------------------------------------------------ */
    /* Internal file helpers                                                                */
    /* ------------------------------------------------------------------------------------ */

    private static long safeLengthRecursive(@NonNull File file) {
        try {
            if (file.isFile()) return file.length();
            if (file.isDirectory()) {
                long sum = 0L;
                File[] children = file.listFiles();
                if (children != null) {
                    for (File c : children) sum += safeLengthRecursive(c);
                }
                return sum;
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    private static boolean deleteRecursive(@NonNull File file) {
        try {
            if (file.isDirectory()) {
                File[] children = file.listFiles();
                if (children != null) {
                    for (File c : children) deleteRecursive(c);
                }
            }
            return file.delete();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @NonNull
    public static String formatSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        return String.format(Locale.US, "%.2f MB", mb);
    }
}
