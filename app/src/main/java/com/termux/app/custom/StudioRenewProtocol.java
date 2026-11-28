package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalSession;

import java.io.File;
import java.util.List;
import java.util.Locale;

/**
 * Implements the **Renew Protocol** (`renew <target>`):
 * <ul>
 *   <li>{@code renew session} — resets the active terminal session to a clean shell.</li>
 *   <li>{@code renew debian | ubuntu | alpine | termux} — resets that environment's state &amp; cache.</li>
 *   <li>{@code renew ai} — resets Atlas AI config, chat state, llama server &amp; cache.</li>
 *   <li>{@code renew filesystem} — clears caches/temp files and restores default workspace folders.</li>
 *   <li>{@code renew settings} — resets Termux Studio preferences to factory defaults.</li>
 *   <li>{@code renew TERMUX} (exact ALL CAPS) — **Mass Renewal**: resets the terminal &amp; app to its
 *       clean default state before any user input or configuration and clears all caches.</li>
 * </ul>
 */
public final class StudioRenewProtocol {

    private static final String LOG_TAG = "StudioRenewProtocol";
    public static final String KEY_RENEW_PROTOCOL_ENABLED = "studio_renew_protocol_enabled";

    public enum Target {
        SESSION("session"),
        DEBIAN("debian"),
        UBUNTU("ubuntu"),
        ALPINE("alpine"),
        TERMUX("termux"),
        AI("ai"),
        FILESYSTEM("filesystem"),
        SETTINGS("settings"),
        MASS_TERMUX("TERMUX");

        public final String canonicalName;

        Target(@NonNull String canonicalName) {
            this.canonicalName = canonicalName;
        }
    }

    public static final class Result {
        public final boolean ok;
        public final String message;

        public Result(boolean ok, @NonNull String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    private StudioRenewProtocol() {}

    public static boolean isEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context)
            .getBoolean(KEY_RENEW_PROTOCOL_ENABLED, true);
    }

    public static void setEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(KEY_RENEW_PROTOCOL_ENABLED, enabled)
            .apply();
    }

    /**
     * Parses the target token for {@code renew <target>}.
     * Exact uppercase {@code "TERMUX"} maps to {@link Target#MASS_TERMUX} (Mass Renewal);
     * lowercase {@code "termux"} maps to {@link Target#TERMUX} (Termux shell environment only).
     */
    @Nullable
    public static Target parseTarget(@Nullable String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        if ("TERMUX".equals(trimmed)) {
            return Target.MASS_TERMUX;
        }
        switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "session": return Target.SESSION;
            case "debian": return Target.DEBIAN;
            case "ubuntu": return Target.UBUNTU;
            case "alpine": return Target.ALPINE;
            case "termux": return Target.TERMUX;
            case "ai": return Target.AI;
            case "filesystem":
            case "fs": return Target.FILESYSTEM;
            case "settings":
            case "prefs": return Target.SETTINGS;
            default: return null;
        }
    }

    @NonNull
    public static String usageText() {
        return "Usage: renew <target>\n"
            + "Targets:\n"
            + "  session      Reset the active terminal session\n"
            + "  debian       Reset Debian PRoot environment state & cache\n"
            + "  ubuntu       Reset Ubuntu PRoot environment state & cache\n"
            + "  alpine       Reset Alpine PRoot environment state & cache\n"
            + "  termux       Reset Termux shell state, history & cache\n"
            + "  ai           Reset Atlas AI settings, chat history & cache\n"
            + "  filesystem   Clear caches/temp files & restore default workspace\n"
            + "  settings     Reset Termux Studio settings to defaults\n"
            + "  TERMUX       [ALL CAPS] Mass Renewal: full factory reset & cache wipe";
    }

    @NonNull
    public static Result execute(@NonNull Context context,
                                 @Nullable Activity fgActivity,
                                 @Nullable String rawTarget) {
        if (!isEnabled(context)) {
            return new Result(false, "Renew Protocol is disabled in Settings (Privacy & Security -> Renew Protocol).");
        }
        Target target = parseTarget(rawTarget);
        if (target == null) {
            return new Result(false, "Unknown renew target '" + (rawTarget == null ? "" : rawTarget) + "'.\n" + usageText());
        }

        try {
            switch (target) {
                case SESSION:
                    resetSession(fgActivity);
                    return new Result(true, "Renew Protocol: active terminal session reset.");

                case DEBIAN:
                case UBUNTU:
                case ALPINE:
                    renewDistroEnvironment(context, target.canonicalName);
                    return new Result(true, "Renew Protocol: " + target.canonicalName + " environment state & cache renewed.");

                case TERMUX:
                    renewTermuxShell(context, fgActivity);
                    return new Result(true, "Renew Protocol: Termux shell, history & cache renewed.");

                case AI:
                    renewAi(context);
                    return new Result(true, "Renew Protocol: Atlas AI settings, server & caches renewed.");

                case FILESYSTEM:
                    renewFilesystem(context);
                    return new Result(true, "Renew Protocol: caches cleared and default workspace restored.");

                case SETTINGS:
                    renewSettings(context, fgActivity);
                    return new Result(true, "Renew Protocol: Studio settings restored to defaults.");

                case MASS_TERMUX:
                    executeMassRenewal(context, fgActivity);
                    return new Result(true, "Renew Protocol [MASS RENEWAL]: Termux Studio reset to factory default state & caches cleared.");
            }
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Renew Protocol failed for " + target, t);
            return new Result(false, "Renew Protocol error: " + t.getMessage());
        }
        return new Result(false, "Unhandled renew target");
    }

    private static void resetSession(@Nullable Activity fgActivity) {
        if (!(fgActivity instanceof TermuxActivity)) return;
        TermuxActivity ta = (TermuxActivity) fgActivity;
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (ta.isFinishing() || ta.isDestroyed()) return;
                TerminalSession cur = ta.getCurrentSession();
                if (ta.getTermuxTerminalSessionClient() != null) {
                    ta.getTermuxTerminalSessionClient().addNewSession(false, "TERMUX");
                }
                if (cur != null) {
                    cur.finishIfRunning();
                }
            } catch (Throwable ignored) {}
        });
    }

    private static void renewDistroEnvironment(@NonNull Context context, @NonNull String distro) {
        File home = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
        deleteQuietly(new File(home, ".studio_proot_user_" + distro));

        File tmp = StudioBridgeSupport.tmpDir();
        if (tmp.isDirectory()) {
            deleteRecursive(new File(tmp, ".studio_boot_" + distro + ".lock"));
            deleteQuietly(new File(tmp, DistroLaunchScript.NEW_PASSWORD_FILE_PREFIX + distro));
        }

        // Clear distro apt/apk caches inside rootfs if installed and re-sync Studio native hooks
        File rootfs = StudioEnvironmentBridge.findDistroRootfs(distro);
        if (rootfs != null && rootfs.isDirectory()) {
            deleteChildren(new File(rootfs, "var/cache/apt/archives"));
            deleteChildren(new File(rootfs, "var/cache/apk"));
            deleteChildren(new File(rootfs, "tmp"));
            StudioEnvironmentBridge.prepareDistroEnvironment(context, distro);
        }

        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        if (distro.equalsIgnoreCase(sp.getString("active_distro_name", ""))) {
            sp.edit().remove("active_distro_name").remove("pending_env_login_distro").apply();
        }
    }

    private static void renewTermuxShell(@NonNull Context context, @Nullable Activity fgActivity) {
        File home = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
        deleteQuietly(new File(home, ".bash_history"));
        deleteQuietly(new File(home, ".zsh_history"));
        deleteQuietly(new File(home, ".studio_target_env"));
        clearAppAndTermuxCaches(context);

        StudioBootstrapProvisioner.setupBashBashrc();
        StudioEnvironmentBridge.syncAllEnvironments(context);
        NativeSecretSafeStore.syncVaultCliStateToPrefix(context);

        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        sp.edit()
            .putString(StudioPrefsManager.KEY_STUDIO_DEFAULT_DISTRO_ENV, "native")
            .remove("active_distro_name")
            .remove("pending_env_login_distro")
            .apply();

        resetSession(fgActivity);
    }

    private static void renewAi(@NonNull Context context) {
        try {
            StudioLlamaBackend.getInstance().stopLocalServer();
        } catch (Throwable ignored) {}

        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        SharedPreferences.Editor ed = sp.edit();
        for (String key : sp.getAll().keySet()) {
            if (key != null && (key.startsWith("studio_ai_") || key.startsWith("atlas_"))) {
                ed.remove(key);
            }
        }
        ed.commit();

        File aiCache = new File(context.getCacheDir(), "atlas_ai");
        deleteRecursive(aiCache);
        StudioPrefsManager.notifyConfigChanged();
    }

    private static void renewFilesystem(@NonNull Context context) {
        clearAppAndTermuxCaches(context);

        File home = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
        if (home.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            new File(home, "saf-mounts").mkdirs();
            //noinspection ResultOfMethodCallIgnored
            new File(home, ".termux/boot").mkdirs();
            try {
                File hush = new File(home, ".hushlogin");
                if (!hush.exists()) //noinspection ResultOfMethodCallIgnored
                    hush.createNewFile();
            } catch (Throwable ignored) {}
        }
        StudioBootstrapProvisioner.setupBashBashrc();
        StudioEnvironmentBridge.syncAllEnvironments(context);
    }

    private static void renewSettings(@NonNull Context context, @Nullable Activity fgActivity) {
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        // Preserve vault crypto metadata only on targeted `renew settings`; clear all UI/app prefs
        SharedPreferences.Editor ed = sp.edit();
        for (String key : sp.getAll().keySet()) {
            if (key != null && !key.startsWith("studio_native_safe_")) {
                ed.remove(key);
            }
        }
        ed.putBoolean(KEY_RENEW_PROTOCOL_ENABLED, true);
        ed.commit();

        StudioPrefsManager.notifyConfigChanged();
        StudioEnvironmentBridge.syncAllEnvironments(context);

        if (fgActivity != null && !fgActivity.isFinishing()) {
            new Handler(Looper.getMainLooper()).post(fgActivity::recreate);
        }
    }

    /**
     * **Mass Renewal (`renew TERMUX`)**: resets Termux Studio completely to its clean default state
     * before any user input or configuration, clears all app &amp; terminal caches, resets AI/settings/
     * shell defaults, closes all existing sessions, and drops cleanly into a fresh {@code ~ $}.
     */
    private static void executeMassRenewal(@NonNull Context context, @Nullable Activity fgActivity) {
        // 1. Stop AI server
        try {
            StudioLlamaBackend.getInstance().stopLocalServer();
        } catch (Throwable ignored) {}

        // 2. Wipe all Studio & Charcoal preferences back to clean defaults
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        sp.edit().clear().putBoolean(KEY_RENEW_PROTOCOL_ENABLED, true).commit();
        StudioPrefsManager.sPendingTerminalCommand = null;

        // 3. Clear app caches, code caches, WebView cache, and Termux caches/temp/history
        clearAppAndTermuxCaches(context);

        File home = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
        if (home.isDirectory()) {
            deleteQuietly(new File(home, ".bash_history"));
            deleteQuietly(new File(home, ".zsh_history"));
            deleteQuietly(new File(home, ".bashrc"));
            deleteQuietly(new File(home, ".profile"));
            deleteQuietly(new File(home, ".studio_target_env"));
            for (String d : StudioPrefsManager.SUPPORTED_DISTROS) {
                deleteQuietly(new File(home, ".studio_proot_user_" + d));
            }
            try {
                File hush = new File(home, ".hushlogin");
                if (!hush.exists()) //noinspection ResultOfMethodCallIgnored
                    hush.createNewFile();
            } catch (Throwable ignored) {}
        }

        // 4. Re-provision clean default Studio shell integration & bridges
        StudioBootstrapProvisioner.setupBashBashrc();
        StudioEnvironmentBridge.syncAllEnvironments(context);
        NativeSecretSafeStore.syncVaultCliStateToPrefix(context);
        StudioProtectiveProxyServer.ensureRunningIfEnabledAsync(context, null);
        StudioPrefsManager.notifyConfigChanged();

        // 5. Close all old sessions and launch a clean fresh default session on the UI thread
        if (fgActivity instanceof TermuxActivity) {
            TermuxActivity ta = (TermuxActivity) fgActivity;
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    if (ta.isFinishing() || ta.isDestroyed()) return;
                    TermuxService svc = ta.getTermuxService();
                    if (svc != null) {
                        List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> all = svc.getTermuxSessions();
                        for (int i = all.size() - 1; i >= 0; i--) {
                            TerminalSession s = all.get(i).getTerminalSession();
                            if (s != null) s.finishIfRunning();
                        }
                    }
                    if (ta.getTermuxTerminalSessionClient() != null) {
                        ta.getTermuxTerminalSessionClient().addNewSession(false, "TERMUX");
                    }
                    ta.recreate();
                } catch (Throwable ignored) {}
            });
        }
    }

    private static void clearAppAndTermuxCaches(@NonNull Context context) {
        try { deleteChildren(context.getCacheDir()); } catch (Throwable ignored) {}
        try { deleteChildren(context.getExternalCacheDir()); } catch (Throwable ignored) {}
        try { deleteChildren(new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".cache")); } catch (Throwable ignored) {}
        try { deleteChildren(new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "var/cache/apt/archives")); } catch (Throwable ignored) {}

        // Clean stale temp files in $PREFIX/tmp without deleting live bridge port/token files
        File tmp = StudioBridgeSupport.tmpDir();
        if (tmp.isDirectory()) {
            File[] files = tmp.listFiles();
            if (files != null) {
                for (File f : files) {
                    String n = f.getName();
                    if (n.equals(StudioBridgeSupport.TOKEN_FILE_NAME)
                        || n.endsWith("_port")
                        || n.equals(".studio_proxy_env")
                        || n.equals(".studio_autocorrect_enabled")
                        || n.equals(".studio_vault_flag_cfg")
                        || n.equals(".studio_vault_paths")) {
                        continue;
                    }
                    deleteRecursive(f);
                }
            }
        }
    }

    private static void deleteChildren(@Nullable File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File c : children) {
            deleteRecursive(c);
        }
    }

    private static void deleteRecursive(@Nullable File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void deleteQuietly(@Nullable File f) {
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }
}
