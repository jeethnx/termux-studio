package com.termux.app.custom;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalSession;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Fast, cached inventory of actually installed commands, packages, and current workspace files
 * across Termux Native and PRoot distro environments (Debian, Ubuntu, Alpine).
 *
 * <p>Drives accurate inline Ghost Text autocomplete/autocorrect (never suggesting missing tools
 * as if they were installed) and grounds AI Copilot &amp; Atlas prompts with real system state.</p>
 */
public final class StudioSystemInventory {

    private static final long CACHE_TTL_MS = 60_000L;
    private static final int MAX_CWD_ENTRIES = 120;

    /** Standard POSIX / Bash / Zsh builtins always available regardless of PATH binaries. */
    private static final Set<String> SHELL_BUILTINS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "cd", "pwd", "echo", "printf", "export", "unset", "alias", "unalias", "source",
        "history", "exit", "logout", "clear", "jobs", "fg", "bg", "kill", "wait", "set",
        "shopt", "type", "command", "builtin", "exec", "eval", "read", "test", "true", "false",
        "umask", "ulimit", "trap", "pushd", "popd", "dirs", "local", "return", "shift", "times"
    )));

    /** Key developer tools checked explicitly so AI knows what IS and IS NOT installed. */
    private static final List<String> NOTABLE_TOOLS = Arrays.asList(
        "git", "python3", "python", "pip", "node", "npm", "npx", "clang", "gcc", "g++",
        "cmake", "make", "cargo", "rustc", "go", "java", "javac", "sqlite3", "ffmpeg",
        "curl", "wget", "ssh", "scp", "rsync", "nmap", "jq", "tmux", "vim", "nvim",
        "nano", "htop", "rg", "fd", "bat", "fzf", "tar", "zip", "unzip", "7z",
        "proot-distro", "llama-server", "rish", "hint", "termux-api"
    );

    /** Maps common command names to the package that provides them (for install suggestions). */
    private static final Map<String, String> COMMAND_TO_PACKAGE = new HashMap<>();
    static {
        COMMAND_TO_PACKAGE.put("git", "git");
        COMMAND_TO_PACKAGE.put("python", "python");
        COMMAND_TO_PACKAGE.put("python3", "python");
        COMMAND_TO_PACKAGE.put("pip", "python-pip");
        COMMAND_TO_PACKAGE.put("node", "nodejs");
        COMMAND_TO_PACKAGE.put("npm", "nodejs");
        COMMAND_TO_PACKAGE.put("npx", "nodejs");
        COMMAND_TO_PACKAGE.put("clang", "clang");
        COMMAND_TO_PACKAGE.put("gcc", "clang");
        COMMAND_TO_PACKAGE.put("g++", "clang");
        COMMAND_TO_PACKAGE.put("cmake", "cmake");
        COMMAND_TO_PACKAGE.put("make", "make");
        COMMAND_TO_PACKAGE.put("cargo", "rust");
        COMMAND_TO_PACKAGE.put("rustc", "rust");
        COMMAND_TO_PACKAGE.put("go", "golang");
        COMMAND_TO_PACKAGE.put("java", "openjdk-17");
        COMMAND_TO_PACKAGE.put("javac", "openjdk-17");
        COMMAND_TO_PACKAGE.put("sqlite3", "sqlite");
        COMMAND_TO_PACKAGE.put("ffmpeg", "ffmpeg");
        COMMAND_TO_PACKAGE.put("nmap", "nmap");
        COMMAND_TO_PACKAGE.put("jq", "jq");
        COMMAND_TO_PACKAGE.put("tmux", "tmux");
        COMMAND_TO_PACKAGE.put("vim", "vim");
        COMMAND_TO_PACKAGE.put("nvim", "neovim");
        COMMAND_TO_PACKAGE.put("nano", "nano");
        COMMAND_TO_PACKAGE.put("htop", "htop");
        COMMAND_TO_PACKAGE.put("rg", "ripgrep");
        COMMAND_TO_PACKAGE.put("fd", "fd");
        COMMAND_TO_PACKAGE.put("bat", "bat");
        COMMAND_TO_PACKAGE.put("fzf", "fzf");
        COMMAND_TO_PACKAGE.put("wget", "wget");
        COMMAND_TO_PACKAGE.put("curl", "curl");
        COMMAND_TO_PACKAGE.put("ssh", "openssh");
        COMMAND_TO_PACKAGE.put("scp", "openssh");
        COMMAND_TO_PACKAGE.put("rsync", "rsync");
        COMMAND_TO_PACKAGE.put("zip", "zip");
        COMMAND_TO_PACKAGE.put("unzip", "unzip");
        COMMAND_TO_PACKAGE.put("tree", "tree");
        COMMAND_TO_PACKAGE.put("ncdu", "ncdu");
        COMMAND_TO_PACKAGE.put("gh", "gh");
    }

    public static final class Snapshot {
        @NonNull public final String envName;
        @NonNull public final Set<String> installedCommands;
        @NonNull public final Set<String> installedPackages;
        @NonNull public final List<String> notableInstalled;
        @NonNull public final List<String> notableMissing;
        public final long capturedAtMs;

        public Snapshot(@NonNull String envName,
                        @NonNull Set<String> installedCommands,
                        @NonNull Set<String> installedPackages,
                        @NonNull List<String> notableInstalled,
                        @NonNull List<String> notableMissing,
                        long capturedAtMs) {
            this.envName = envName;
            this.installedCommands = Collections.unmodifiableSet(installedCommands);
            this.installedPackages = Collections.unmodifiableSet(installedPackages);
            this.notableInstalled = Collections.unmodifiableList(notableInstalled);
            this.notableMissing = Collections.unmodifiableList(notableMissing);
            this.capturedAtMs = capturedAtMs;
        }

        public boolean isCommandInstalled(@NonNull String cmd) {
            return installedCommands.contains(cmd);
        }

        public boolean isPackageInstalled(@NonNull String pkg) {
            return installedPackages.contains(pkg.toLowerCase(Locale.ROOT));
        }

        @NonNull
        public String getPackageManager() {
            if ("alpine".equalsIgnoreCase(envName)) return "apk";
            if ("native".equalsIgnoreCase(envName)) return "pkg";
            return "apt";
        }

        @NonNull
        public String buildInstallCommand(@NonNull String packageOrCmd) {
            String pkg = COMMAND_TO_PACKAGE.get(packageOrCmd);
            if (pkg == null) pkg = packageOrCmd;
            if ("alpine".equalsIgnoreCase(envName)) {
                if ("python-pip".equals(pkg)) pkg = "py3-pip";
                else if ("python".equals(pkg)) pkg = "python3";
                else if ("openjdk-17".equals(pkg)) pkg = "openjdk17";
                return "apk add " + pkg;
            }
            if ("native".equalsIgnoreCase(envName)) {
                return "pkg install -y " + pkg;
            }
            if ("python-pip".equals(pkg)) pkg = "python3-pip";
            else if ("python".equals(pkg)) pkg = "python3";
            return "apt install -y " + pkg;
        }
    }

    private static volatile Snapshot sCachedSnapshot = null;
    private static final ExecutorService sScanExecutor = Executors.newSingleThreadExecutor();
    private static volatile boolean sScanInFlight = false;

    private StudioSystemInventory() {}

    /** Returns the latest cached snapshot (never blocks UI thread) and kicks off an async refresh if stale. */
    @NonNull
    public static Snapshot getSnapshot(@NonNull Context context, @NonNull String envName) {
        Snapshot snap = sCachedSnapshot;
        long now = System.currentTimeMillis();
        if (snap == null || !envName.equalsIgnoreCase(snap.envName) || (now - snap.capturedAtMs) > CACHE_TTL_MS) {
            refreshAsync(context.getApplicationContext(), envName);
        }
        if (snap != null) return snap;
        // Immediate fallback snapshot before the first 15ms scan completes
        return new Snapshot(envName, new HashSet<>(SHELL_BUILTINS), Collections.emptySet(),
            Collections.emptyList(), Collections.emptyList(), 0L);
    }

    /** Forces an immediate background rescan (e.g. right after pkg/apt/apk install or distro switch). */
    public static void invalidateAndRefresh(@NonNull Context context, @NonNull String envName) {
        sCachedSnapshot = null;
        refreshAsync(context.getApplicationContext(), envName);
    }

    public static void refreshAsync(@NonNull Context appContext, @NonNull String envName) {
        if (sScanInFlight) return;
        sScanInFlight = true;
        sScanExecutor.execute(() -> {
            try {
                sCachedSnapshot = scanNow(envName);
            } catch (Throwable ignored) {
            } finally {
                sScanInFlight = false;
            }
        });
    }

    @NonNull
    public static Snapshot scanNow(@NonNull String envName) {
        Set<String> commands = new HashSet<>(SHELL_BUILTINS);
        Set<String> packages = new HashSet<>();

        String prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH;

        // 1. Scan binaries for active environment
        if ("native".equalsIgnoreCase(envName)) {
            scanBinDir(new File(prefix, "bin"), commands);
            scanBinDir(new File(prefix, "bin/applets"), commands);
            scanBinDir(new File(prefix, "opt/termux-studio/bin"), commands);
            scanBinDir(new File("/system/bin"), commands);
            // Installed dpkg packages
            parseDpkgStatus(new File(prefix, "var/lib/dpkg/status"), packages);
        } else {
            File rootfs = new File(prefix, "var/lib/proot-distro/installed-rootfs/" + envName.toLowerCase(Locale.ROOT));
            if (rootfs.isDirectory()) {
                scanBinDir(new File(rootfs, "usr/bin"), commands);
                scanBinDir(new File(rootfs, "bin"), commands);
                scanBinDir(new File(rootfs, "usr/local/bin"), commands);
                scanBinDir(new File(rootfs, "usr/sbin"), commands);
                scanBinDir(new File(prefix, "opt/termux-studio/bin"), commands);
                if ("alpine".equalsIgnoreCase(envName)) {
                    parseApkInstalled(new File(rootfs, "lib/apk/db/installed"), packages);
                } else {
                    parseDpkgStatus(new File(rootfs, "var/lib/dpkg/status"), packages);
                }
            } else {
                // Fallback to native prefix if rootfs hasn't been installed yet
                scanBinDir(new File(prefix, "bin"), commands);
                scanBinDir(new File(prefix, "opt/termux-studio/bin"), commands);
                parseDpkgStatus(new File(prefix, "var/lib/dpkg/status"), packages);
            }
        }

        // Also check common ~/.local/bin and ~/go/bin user binaries
        File home = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
        scanBinDir(new File(home, ".local/bin"), commands);
        scanBinDir(new File(home, "go/bin"), commands);
        scanBinDir(new File(home, ".cargo/bin"), commands);

        List<String> installedNotable = new ArrayList<>();
        List<String> missingNotable = new ArrayList<>();
        for (String tool : NOTABLE_TOOLS) {
            if (commands.contains(tool)) {
                installedNotable.add(tool);
            } else {
                missingNotable.add(tool);
            }
        }

        return new Snapshot(envName, commands, packages, installedNotable, missingNotable, System.currentTimeMillis());
    }

    /** Returns known package name if {@code cmd} is a popular tool that can be installed. */
    @Nullable
    public static String getKnownPackageForCommand(@NonNull String cmd) {
        return COMMAND_TO_PACKAGE.get(cmd);
    }

    /** Lists files/directories in the active session's CWD (names end with '/' for directories). */
    @NonNull
    public static List<String> listCwdEntries(@Nullable TerminalSession session) {
        String cwd = resolveSessionCwd(session);
        File dir = new File(cwd);
        if (!dir.isDirectory()) return Collections.emptyList();
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return Collections.emptyList();
        List<String> out = new ArrayList<>(Math.min(files.length, MAX_CWD_ENTRIES));
        for (File f : files) {
            if (out.size() >= MAX_CWD_ENTRIES) break;
            String name = f.getName();
            if (name == null || name.isEmpty()) continue;
            out.add(f.isDirectory() ? (name + "/") : name);
        }
        Collections.sort(out);
        return out;
    }

    @NonNull
    public static String resolveSessionCwd(@Nullable TerminalSession session) {
        if (session != null) {
            try {
                String cwd = session.getCwd();
                if (cwd != null && !cwd.trim().isEmpty()) return cwd.trim();
            } catch (Throwable ignored) {}
        }
        return TermuxConstants.TERMUX_HOME_DIR_PATH;
    }

    /** Detects project type(s) from files in CWD so AI advice is grounded in the actual workspace. */
    @NonNull
    public static String detectProjectType(@NonNull List<String> cwdEntries) {
        Set<String> set = new HashSet<>(cwdEntries);
        List<String> tags = new ArrayList<>();
        if (set.contains(".git/")) tags.add("Git repo");
        if (set.contains("package.json")) tags.add("Node.js");
        if (set.contains("requirements.txt") || set.contains("pyproject.toml") || set.contains("setup.py")) tags.add("Python");
        if (set.contains("Cargo.toml")) tags.add("Rust");
        if (set.contains("go.mod")) tags.add("Go");
        if (set.contains("build.gradle") || set.contains("build.gradle.kts")) tags.add("Android/Gradle");
        if (set.contains("CMakeLists.txt") || set.contains("Makefile")) tags.add("C/C++");
        if (set.contains("index.html")) tags.add("Web/HTML");
        return tags.isEmpty() ? "General shell directory" : joinList(tags, ", ");
    }

    /** Builds a concise, accurate environment & installed-packages brief for AI Copilot & Atlas. */
    @NonNull
    public static String buildAiContextSummary(@NonNull Context context,
                                               @NonNull String envName,
                                               @Nullable TerminalSession session) {
        Snapshot snap = getSnapshot(context, envName);
        String cwd = resolveSessionCwd(session);
        List<String> cwdEntries = listCwdEntries(session);
        String projectType = detectProjectType(cwdEntries);

        StringBuilder sb = new StringBuilder();
        sb.append("Environment: ").append("native".equalsIgnoreCase(envName) ? "Termux Native (Android, no sudo)" : ("PRoot Linux (" + envName + ")"));
        sb.append(" | Package manager: ").append(snap.getPackageManager()).append('\n');
        sb.append("Working dir: ").append(cwd).append(" (").append(projectType).append(")\n");

        if (!cwdEntries.isEmpty()) {
            List<String> visible = new ArrayList<>();
            for (String e : cwdEntries) {
                if (!e.startsWith(".")) visible.add(e);
                if (visible.size() >= 14) break;
            }
            if (!visible.isEmpty()) {
                sb.append("Files in CWD: ").append(joinList(visible, ", ")).append('\n');
            }
        }

        sb.append("Installed packages: ").append(snap.installedPackages.size())
            .append(" | Available commands: ").append(snap.installedCommands.size()).append('\n');
        if (!snap.notableInstalled.isEmpty()) {
            sb.append("Installed tools: ").append(joinList(snap.notableInstalled, ", ")).append('\n');
        }
        if (!snap.notableMissing.isEmpty()) {
            int maxMiss = Math.min(12, snap.notableMissing.size());
            sb.append("NOT installed: ").append(joinList(snap.notableMissing.subList(0, maxMiss), ", ")).append('\n');
        }
        return sb.toString();
    }

    private static void scanBinDir(@NonNull File dir, @NonNull Set<String> out) {
        if (!dir.isDirectory()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String name = f.getName();
            if (name != null && !name.isEmpty() && !name.startsWith(".") && f.canExecute() && !f.isDirectory()) {
                out.add(name);
            }
        }
    }

    private static void parseDpkgStatus(@NonNull File statusFile, @NonNull Set<String> out) {
        if (!statusFile.isFile()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
            new FileInputStream(statusFile), StandardCharsets.UTF_8), 16384)) {
            String line;
            String currentPkg = null;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("Package: ")) {
                    currentPkg = line.substring(9).trim().toLowerCase(Locale.ROOT);
                } else if (line.startsWith("Status: ") && currentPkg != null) {
                    if (line.contains("installed")) {
                        out.add(currentPkg);
                    }
                } else if (line.isEmpty()) {
                    currentPkg = null;
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void parseApkInstalled(@NonNull File apkFile, @NonNull Set<String> out) {
        if (!apkFile.isFile()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
            new FileInputStream(apkFile), StandardCharsets.UTF_8), 16384)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("P:")) {
                    String pkg = line.substring(2).trim().toLowerCase(Locale.ROOT);
                    if (!pkg.isEmpty()) out.add(pkg);
                }
            }
        } catch (Throwable ignored) {}
    }

    @NonNull
    private static String joinList(@NonNull List<String> items, @NonNull String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    /** Creates an in-memory snapshot for unit tests without touching device filesystems. */
    @NonNull
    public static Snapshot createTestSnapshot(@NonNull String envName,
                                              @NonNull Set<String> commands,
                                              @NonNull Set<String> packages) {
        Set<String> allCmds = new LinkedHashSet<>(SHELL_BUILTINS);
        allCmds.addAll(commands);
        List<String> inst = new ArrayList<>();
        List<String> miss = new ArrayList<>();
        for (String t : NOTABLE_TOOLS) {
            if (allCmds.contains(t)) inst.add(t);
            else miss.add(t);
        }
        return new Snapshot(envName, allCmds, packages, inst, miss, System.currentTimeMillis());
    }
}
