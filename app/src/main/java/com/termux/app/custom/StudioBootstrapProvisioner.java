package com.termux.app.custom;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * Handles provision of alternative repos (tur-repo, root-repo, x11-repo), pip.conf prebuilt wheel URLs,
 * modular starter toolkit profiles, and shell aliases.
 */
public final class StudioBootstrapProvisioner {

    private static final String LOG_TAG = "StudioBootstrapProvisioner";

    public static final String KEY_ENABLE_ALT_REPOS = "studio_enable_alt_repos";
    public static final String KEY_TOOLKIT_PROFILE = "studio_toolkit_profile";

    public static final String PROFILE_MINIMAL = "minimal";
    public static final String PROFILE_DEVELOPER = "developer";
    public static final String PROFILE_SECURITY_NET = "security_net";

    private static final String[] DEVELOPER_PACKAGES = {
        "git", "curl", "wget", "openssh", "tmux", "ripgrep", "fd", "bat", "eza",
        "fzf", "jq", "python", "clang", "cmake", "zstd", "7zip"
    };

    private static final String[] SECURITY_PACKAGES = {
        "git", "curl", "wget", "openssh", "tmux", "ripgrep", "fd", "bat", "eza",
        "fzf", "jq", "python", "clang", "cmake", "zstd", "7zip",
        "nmap", "netcat-openbsd", "socat", "torsocks", "proxychains-ng", "openssl-tool", "dnsutils"
    };

    private static final java.util.concurrent.ExecutorService sProvisionExecutor =
        Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "StudioBootstrapProvisioner");
            t.setDaemon(true);
            return t;
        });

    private StudioBootstrapProvisioner() {}

    /** Runs non-blocking provisioning checks on app / session startup. */
    public static void ensureProvisionedAsync(@NonNull Context context) {
        final Context appContext = context.getApplicationContext();
        sProvisionExecutor.execute(() -> {
            try {
                SystemTelemetryHelper.silenceLegacyMotd();
                setupBashBashrc();

                // Remove stale overriding script since we use an alias now.
                File oldOverride = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/termux-change-repo");
                if (oldOverride.exists() && oldOverride.length() < 500) {
                    //noinspection ResultOfMethodCallIgnored
                    oldOverride.delete();
                }

                StudioCommandAutoCorrect.syncToPrefix(appContext);
                StudioProtectiveProxyServer.syncTermuxProxyConfig(appContext);
                if (StudioPrefsManager.getSharedPreferences(appContext).getBoolean(KEY_ENABLE_ALT_REPOS, true)) {
                    setupPipConfig();
                    ensureAltReposInitialized(appContext);
                }
                setupStudioAliases();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Provisioning check failed: " + t.getMessage());
            }
        });
    }

    public static void saveThemeAccentEnv(@NonNull Context context) {
        try {
            if (!new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg").exists()) return;
            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(context);
            int color = palette.primary;
            int r = android.graphics.Color.red(color);
            int g = android.graphics.Color.green(color);
            int b = android.graphics.Color.blue(color);
            File etcDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/etc");
            if (!etcDir.exists()) etcDir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(etcDir, "termux_theme_accent.env"))) {
                out.write(("THEME_R=" + r + "\nTHEME_G=" + g + "\nTHEME_B=" + b + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    private static void setupPipConfig() {
        try {
            File pipDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".config/pip");
            if (!pipDir.exists()) pipDir.mkdirs();
            File pipConf = new File(pipDir, "pip.conf");
            String content = "[global]\nextra-index-url = https://termux-user-repository.github.io/pypi/\n";
            if (!pipConf.exists() || !content.equals(readFileToString(pipConf))) {
                try (FileOutputStream out = new FileOutputStream(pipConf)) {
                    out.write(content.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to write pip.conf: " + t.getMessage());
        }
    }

    private static void ensureAltReposInitialized(@NonNull Context context) {
        if (!new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg").exists()) return;
        File marker = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/etc/.studio_repos_initialized_v2");
        if (marker.exists()) return;

        File dpkgStatus = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/var/lib/dpkg/status");
        String statusText = dpkgStatus.exists() ? readFileToString(dpkgStatus) : "";
        boolean hasAll = statusText.contains("Package: tur-repo\n")
            && statusText.contains("Package: root-repo\n")
            && statusText.contains("Package: x11-repo\n")
            && statusText.contains("Package: glibc-repo\n");
        if (hasAll) {
            try {
                //noinspection ResultOfMethodCallIgnored
                marker.createNewFile();
                return;
            } catch (Throwable ignored) {}
        }

        // Update index first, install each verified active repo individually so one failure never skips others, then refresh index.
        runAptShellCommand("DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=60 update -y --allow-releaseinfo-change || true");
        boolean anyInstalled = false;
        for (String repoPkg : Arrays.asList("root-repo", "x11-repo", "tur-repo", "glibc-repo")) {
            if (statusText.contains("Package: " + repoPkg + "\n")) continue;
            if (runAptShellCommand("DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=60 install -y --fix-missing "
                + "-o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" " + repoPkg)) {
                anyInstalled = true;
            }
        }
        if (anyInstalled) {
            runAptShellCommand("DEBIAN_FRONTEND=noninteractive apt-get -o DPkg::Lock::Timeout=60 update -y --allow-releaseinfo-change || true");
        }
        try {
            //noinspection ResultOfMethodCallIgnored
            marker.createNewFile();
        } catch (Throwable ignored) {}
    }

    private static boolean runAptShellCommand(@NonNull String cmd) {
        File bash = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/bash");
        if (!bash.exists()) return false;
        try {
            String fullCmd = "unset LD_PRELOAD; export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH
                + "\" HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH
                + "\" TMPDIR=\"$PREFIX/tmp\" LD_LIBRARY_PATH=\"$PREFIX/lib\" PATH=\"$PREFIX/bin:$PATH\"; " + cmd;
            ProcessBuilder pb = new ProcessBuilder(bash.getAbsolutePath(), "-c", fullCmd);
            pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
            pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            pb.environment().put("TMPDIR", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/tmp");
            pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            pb.environment().put("DEBIAN_FRONTEND", "noninteractive");
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            try { proc.getOutputStream().close(); } catch (Throwable ignored) {}
            streamProcessOutputLogcatAndFile(proc);
            return waitForTimeout(proc, 120) && proc.exitValue() == 0;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "APT command error: " + t.getMessage());
            return false;
        }
    }

    public static void setupBashBashrc() {
        try {
            if (!new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg").exists()) return;
            File etcDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/etc");
            if (!etcDir.exists()) etcDir.mkdirs();
            File bashrcFile = new File(etcDir, "bash.bashrc");

            String block = "\n# >>> TERMUX STUDIO CANONICAL HOME >>>\n" +
                "export HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\"\n" +
                "export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "\"\n" +
                "case \"$PWD\" in /data/user/0/" + TermuxConstants.TERMUX_PACKAGE_NAME + "/files/home*|" + TermuxConstants.TERMUX_HOME_DIR_PATH + ") cd \"$HOME\" 2>/dev/null ;; esac\n" +
                "__studio_precmd() { local rc=$?; printf '\\033]133;D;%s\\007\\033]133;A\\007' \"$rc\"; }\n" +
                "case \";${PROMPT_COMMAND:-};\" in *\";__studio_precmd;\"*) ;; *) PROMPT_COMMAND=\"__studio_precmd${PROMPT_COMMAND:+;$PROMPT_COMMAND}\" ;; esac\n" +
                "export PS1='\\['\"\\e[38;5;254m\"'\\]\\w\\['\"\\e[0m\"'\\] \\$ \\['\"\\e]133;B\\a\"'\\]'\n" +
                "export PS0=$'\\033]133;C\\007'\n" +
                "alias termux-change-repo=\"am broadcast -a com.termux.action.CHANGE_REPO -p " + TermuxConstants.TERMUX_PACKAGE_NAME + " >/dev/null 2>&1 || true\"\n" +
                "if [ -f \"$PREFIX/etc/profile.d/studio_autocorrect.sh\" ]; then source \"$PREFIX/etc/profile.d/studio_autocorrect.sh\"; fi\n" +
                "if [ -f \"$PREFIX/etc/profile.d/studio_vault_flag.sh\" ]; then source \"$PREFIX/etc/profile.d/studio_vault_flag.sh\"; fi\n" +
                "# <<< TERMUX STUDIO CANONICAL HOME <<<\n";

            String existingContent = "";
            if (bashrcFile.exists()) {
                byte[] bytes = new byte[(int) bashrcFile.length()];
                try (FileInputStream fis = new FileInputStream(bashrcFile)) {
                    int read = fis.read(bytes);
                    if (read > 0) existingContent = new String(bytes, 0, read, StandardCharsets.UTF_8);
                }
            }

            String originalContent = existingContent;
            if (existingContent.contains("# >>> TERMUX STUDIO CANONICAL HOME >>>")) {
                int start = existingContent.indexOf("# >>> TERMUX STUDIO CANONICAL HOME >>>");
                int end = existingContent.indexOf("# <<< TERMUX STUDIO CANONICAL HOME <<<");
                if (start >= 0 && end > start) {
                    end += "# <<< TERMUX STUDIO CANONICAL HOME <<<".length();
                    if (end < existingContent.length() && existingContent.charAt(end) == '\n') end++;
                    existingContent = existingContent.substring(0, start) + existingContent.substring(end);
                }
            }

            if (existingContent.contains("# >>> TERMUX STUDIO BOOTSTRAP >>>")) {
                int start = existingContent.indexOf("# >>> TERMUX STUDIO BOOTSTRAP >>>");
                int end = existingContent.indexOf("# <<< TERMUX STUDIO BOOTSTRAP <<<");
                if (start >= 0 && end > start) {
                    end += "# <<< TERMUX STUDIO BOOTSTRAP <<<".length();
                    if (end < existingContent.length() && existingContent.charAt(end) == '\n') end++;
                    existingContent = existingContent.substring(0, start) + existingContent.substring(end);
                }
            }

            String newContent = existingContent.trim() + "\n\n" + block;
            if (!newContent.equals(originalContent)) {
                try (FileOutputStream out = new FileOutputStream(bashrcFile, false)) {
                    out.write(newContent.getBytes(StandardCharsets.UTF_8));
                }
                try {
                    android.system.Os.chmod(bashrcFile.getAbsolutePath(), 0644);
                } catch (Throwable ignored) {}
            }

            // Also add lightweight Zsh preexec/precmd OSC 133 hooks if zsh is installed.
            setupZshOsc133Hooks(etcDir);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to setup bash.bashrc: " + t.getMessage());
        }
    }

    private static void setupZshOsc133Hooks(File etcDir) {
        try {
            File zshrcFile = new File(etcDir, "zshrc");
            if (!new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/zsh").exists() && !zshrcFile.exists()) return;
            String existing = "";
            if (zshrcFile.exists()) {
                byte[] bytes = new byte[(int) zshrcFile.length()];
                try (FileInputStream fis = new FileInputStream(zshrcFile)) {
                    int read = fis.read(bytes);
                    if (read > 0) existing = new String(bytes, 0, read, StandardCharsets.UTF_8);
                }
            }
            if (existing.contains("# >>> TERMUX STUDIO OSC133 >>>")) return;
            String zshBlock = "\n# >>> TERMUX STUDIO OSC133 >>>\n" +
                "__studio_zsh_precmd() { printf '\\033]133;D;%s\\007\\033]133;A\\007' \"$?\"; }\n" +
                "__studio_zsh_preexec() { printf '\\033]133;C\\007'; }\n" +
                "autoload -Uz add-zsh-hook 2>/dev/null && add-zsh-hook precmd __studio_zsh_precmd && add-zsh-hook preexec __studio_zsh_preexec\n" +
                "PS1=\"${PS1}%{\\e]133;B\\a%}\"\n" +
                "# <<< TERMUX STUDIO OSC133 <<<\n";
            try (FileOutputStream out = new FileOutputStream(zshrcFile, true)) {
                out.write(zshBlock.getBytes(StandardCharsets.UTF_8));
            }
            try {
                android.system.Os.chmod(zshrcFile.getAbsolutePath(), 0644);
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    private static void setupStudioAliases() {
        try {
            if (!new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg").exists()) return;
            File profileDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/etc/profile.d");
            if (!profileDir.exists()) profileDir.mkdirs();
            
            // Clean up old studio_env.sh if it exists to avoid profile.d race condition
            File oldEnvFile = new File(profileDir, "studio_env.sh");
            if (oldEnvFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                oldEnvFile.delete();
            }

            File aliasesFile = new File(profileDir, "studio_aliases.sh");
            String script = "# Termux Studio Modern Aliases\n" +
                "if command -v eza >/dev/null 2>&1; then alias ll='eza -la'; else alias ll='ls -la'; fi\n" +
                "if command -v bat >/dev/null 2>&1; then alias cat='bat --paging=never --style=plain'; else unalias cat 2>/dev/null || true; fi\n" +
                "if [ \"$PWD\" = \"/data/user/0/" + TermuxConstants.TERMUX_PACKAGE_NAME + "/files/home\" ]; then cd \"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\"; fi\n" +
                "export PS1='\\['\"\\e[38;5;254m\"'\\]\\w\\['\"\\e[0m\"'\\] \\$ \\['\"\\e]133;B\\a\"'\\]'\n";
            try (FileOutputStream out = new FileOutputStream(aliasesFile)) {
                out.write(script.getBytes(StandardCharsets.UTF_8));
            }
            try {
                android.system.Os.chmod(aliasesFile.getAbsolutePath(), 0644);
            } catch (Throwable ignored) {}
            
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to write studio_aliases.sh: " + t.getMessage());
        }
    }

    /** Called when user clicks "Run Toolkit Sync Now" in Settings. */
    public static void syncToolkitAsync(@NonNull Context context) {
        Handler mainHandler = new Handler(Looper.getMainLooper());
        Toast.makeText(context, "Checking missing packages for toolkit sync\u2026", Toast.LENGTH_SHORT).show();

        sProvisionExecutor.execute(() -> {
            String profile = StudioPrefsManager.getSharedPreferences(context).getString(KEY_TOOLKIT_PROFILE, PROFILE_MINIMAL);
            List<String> targetPkgs;
            if (PROFILE_DEVELOPER.equals(profile)) {
                targetPkgs = Arrays.asList(DEVELOPER_PACKAGES);
            } else if (PROFILE_SECURITY_NET.equals(profile)) {
                targetPkgs = Arrays.asList(SECURITY_PACKAGES);
            } else {
                mainHandler.post(() -> Toast.makeText(context, "Minimal profile selected: core packages only.", Toast.LENGTH_SHORT).show());
                return;
            }

            File dpkgStatus = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/var/lib/dpkg/status");
            String installed = dpkgStatus.exists() ? readFileToString(dpkgStatus) : "";

            List<String> missing = new ArrayList<>();
            for (String pkg : targetPkgs) {
                if (!installed.contains("Package: " + pkg + "\n")) {
                    missing.add(pkg);
                }
            }

            if (missing.isEmpty()) {
                mainHandler.post(() -> Toast.makeText(context, "All toolkit packages are already installed!", Toast.LENGTH_SHORT).show());
                return;
            }

            mainHandler.post(() -> Toast.makeText(context, "Installing " + missing.size() + " missing packages in background\u2026", Toast.LENGTH_SHORT).show());

            runPkgInstall(context, missing, () -> {
                mainHandler.post(() -> Toast.makeText(context, "Toolkit sync completed successfully!", Toast.LENGTH_LONG).show());
            });
        });
    }

    private static void runPkgInstall(@NonNull Context context, @NonNull List<String> packages, @Nullable Runnable onComplete) {
        File binPkg = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/pkg");
        File binApt = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/apt");
        if (!binPkg.exists() && !binApt.exists()) return;

        try {
            List<String> command = new ArrayList<>();
            if (binPkg.exists()) {
                command.add(binPkg.getAbsolutePath());
                command.add("install");
                command.add("-y");
            } else {
                command.add(binApt.getAbsolutePath());
                command.add("-o");
                command.add("DPkg::Lock::Timeout=60");
                command.add("install");
                command.add("-y");
                command.add("-o");
                command.add("Dpkg::Options::=--force-confold");
            }
            command.addAll(packages);

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
            pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            pb.environment().put("DEBIAN_FRONTEND", "noninteractive");
            pb.environment().put("TERM", "xterm-256color");
            pb.redirectErrorStream(true);

            Process proc = pb.start();
            streamProcessOutputLogcatAndFile(proc);
            boolean done = waitForTimeout(proc, 60);
            if (done && proc.exitValue() == 0 && onComplete != null) {
                onComplete.run();
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Pkg install error: " + t.getMessage());
        }
    }

    private static boolean waitForTimeout(Process proc, long timeoutSec) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            try {
                boolean done = proc.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
                if (!done) {
                    try { proc.destroy(); } catch (Throwable ignored) {}
                }
                return done;
            } catch (InterruptedException ignored) {
                try { proc.destroy(); } catch (Throwable t) {}
                return false;
            }
        }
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

    private static void streamProcessOutputLogcatAndFile(Process proc) {
        File debugLog = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/tmp/provision_debug.log");
        try {
            File tmpDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "tmp");
            if (!tmpDir.exists()) tmpDir.mkdirs();
        } catch (Throwable ignored) {}

        Thread drainThread = new Thread(() -> {
            try (InputStream in = proc.getInputStream();
                 FileOutputStream fos = new FileOutputStream(debugLog, true)) {
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                    fos.flush();
                    String line = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
                    if (!line.isEmpty()) {
                        android.util.Log.i("TermuxProvisioner", line);
                    }
                }
            } catch (Throwable ignored) {}
        });
        drainThread.setDaemon(true);
        drainThread.start();
    }
    private static String readFileToString(File file) {
        if (!file.exists()) return "";
        try (java.io.FileInputStream in = new java.io.FileInputStream(file);
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }
}
