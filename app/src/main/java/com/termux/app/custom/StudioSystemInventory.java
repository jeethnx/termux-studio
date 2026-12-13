package com.termux.app.custom;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalEmulator;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Fast, cached inventory of actually installed commands, packages, and current workspace files
 * across Termux Native, PRoot distro environments (Debian, Ubuntu, Alpine), and active Remote
 * SSH Server sessions.
 *
 * <p>Drives accurate inline Ghost Text autocomplete/autocorrect (never suggesting missing tools
 * as if they were installed) and grounds AI Copilot &amp; Atlas prompts with real live system state.</p>
 */
public final class StudioSystemInventory {

    private static final long CACHE_TTL_MS = 60_000L;
    private static final long REMOTE_CACHE_TTL_MS = 90_000L;
    private static final int MAX_CWD_ENTRIES = 120;

    /** Standard POSIX / Bash / Zsh builtins always available regardless of PATH binaries. */
    private static final Set<String> SHELL_BUILTINS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "cd", "pwd", "echo", "printf", "export", "unset", "alias", "unalias", "source",
        "history", "exit", "logout", "clear", "jobs", "fg", "bg", "kill", "wait", "set",
        "shopt", "type", "command", "builtin", "exec", "eval", "read", "test", "true", "false",
        "umask", "ulimit", "trap", "pushd", "popd", "dirs", "local", "return", "shift", "times"
    )));

    /** Common POSIX & Linux server commands used as immediate fallback before a remote probe finishes. */
    private static final Set<String> STANDARD_REMOTE_LINUX_COMMANDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "ls", "ll", "cat", "less", "more", "head", "tail", "grep", "egrep", "fgrep", "find",
        "sed", "awk", "cut", "sort", "uniq", "wc", "tr", "xargs", "tee", "diff", "patch",
        "cp", "mv", "rm", "mkdir", "rmdir", "touch", "ln", "chmod", "chown", "stat", "file",
        "tar", "gzip", "gunzip", "zip", "unzip", "df", "du", "free", "uname", "whoami", "id",
        "uptime", "ps", "top", "htop", "killall", "pkill", "pgrep", "nohup", "screen", "tmux",
        "ssh", "scp", "sftp", "rsync", "curl", "wget", "ping", "dig", "nslookup", "nc", "netstat",
        "ss", "ip", "ifconfig", "route", "iptables", "ufw", "systemctl", "journalctl", "service",
        "crontab", "sudo", "su", "env", "printenv", "which", "whereis", "man", "date", "cal",
        "git", "python3", "python", "pip", "pip3", "node", "npm", "npx", "docker", "docker-compose",
        "nginx", "apache2", "vim", "vi", "nano", "jq", "make", "gcc", "g++", "clang", "cargo", "go",
        "apt", "apt-get", "dpkg", "apk", "dnf", "yum", "pacman", "brew"
    )));

    /** Key developer, server, and Termux Studio tools checked explicitly so AI knows what IS and IS NOT installed. */
    private static final List<String> NOTABLE_TOOLS = Arrays.asList(
        "git", "python3", "python", "pip", "node", "npm", "npx", "clang", "gcc", "g++",
        "cmake", "make", "cargo", "rustc", "go", "java", "javac", "sqlite3", "ffmpeg",
        "curl", "wget", "ssh", "scp", "rsync", "nmap", "jq", "tmux", "vim", "nvim",
        "nano", "htop", "rg", "fd", "bat", "fzf", "tar", "zip", "unzip", "7z",
        "docker", "systemctl", "journalctl", "nginx", "sudo", "ss",
        "proot-distro", "llama-server", "rish", "hint", "termux-api",
        "usb-bridge", "bytemixer"
    );

    /** Built-in Termux Studio local tools always surfaced to AI for on-device control. */
    private static final List<String> STUDIO_BUILTIN_TOOLS = Arrays.asList(
        "usb-bridge (USB/OTG device inspection, serial & storage)",
        "bytemixer (hex/binary file inspector & patcher)",
        "open / preview (inline Termux Studio file/media/code viewer)",
        "termux-api (battery, clipboard, sensors, torch, toast, wifi)"
    );

    /** Maps common command names to the package that provides them (for install suggestions). */
    private static final Map<String, String> COMMAND_TO_PACKAGE = new HashMap<>();
    static {
        COMMAND_TO_PACKAGE.put("git", "git");
        COMMAND_TO_PACKAGE.put("python", "python");
        COMMAND_TO_PACKAGE.put("python3", "python");
        COMMAND_TO_PACKAGE.put("pip", "python-pip");
        COMMAND_TO_PACKAGE.put("pip3", "python-pip");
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
        COMMAND_TO_PACKAGE.put("docker", "docker.io");
        COMMAND_TO_PACKAGE.put("nginx", "nginx");
    }

    public static final class Snapshot {
        @NonNull public final String envName;
        @NonNull public final Set<String> installedCommands;
        @NonNull public final Set<String> installedPackages;
        @NonNull public final List<String> notableInstalled;
        @NonNull public final List<String> notableMissing;
        public final long capturedAtMs;
        public final boolean isRemote;
        @Nullable public final String remoteTarget;
        @Nullable public final String detectedPkgManager;
        @Nullable public final String remoteOsInfo;

        public Snapshot(@NonNull String envName,
                        @NonNull Set<String> installedCommands,
                        @NonNull Set<String> installedPackages,
                        @NonNull List<String> notableInstalled,
                        @NonNull List<String> notableMissing,
                        long capturedAtMs) {
            this(envName, installedCommands, installedPackages, notableInstalled, notableMissing,
                capturedAtMs, false, null, null, null);
        }

        public Snapshot(@NonNull String envName,
                        @NonNull Set<String> installedCommands,
                        @NonNull Set<String> installedPackages,
                        @NonNull List<String> notableInstalled,
                        @NonNull List<String> notableMissing,
                        long capturedAtMs,
                        boolean isRemote,
                        @Nullable String remoteTarget,
                        @Nullable String detectedPkgManager,
                        @Nullable String remoteOsInfo) {
            this.envName = envName;
            this.installedCommands = Collections.unmodifiableSet(installedCommands);
            this.installedPackages = Collections.unmodifiableSet(installedPackages);
            this.notableInstalled = Collections.unmodifiableList(notableInstalled);
            this.notableMissing = Collections.unmodifiableList(notableMissing);
            this.capturedAtMs = capturedAtMs;
            this.isRemote = isRemote;
            this.remoteTarget = remoteTarget;
            this.detectedPkgManager = detectedPkgManager;
            this.remoteOsInfo = remoteOsInfo;
        }

        public boolean isCommandInstalled(@NonNull String cmd) {
            return installedCommands.contains(cmd);
        }

        public boolean isPackageInstalled(@NonNull String pkg) {
            return installedPackages.contains(pkg.toLowerCase(Locale.ROOT));
        }

        @NonNull
        public String getPackageManager() {
            if (detectedPkgManager != null && !detectedPkgManager.isEmpty()) {
                return detectedPkgManager;
            }
            if ("alpine".equalsIgnoreCase(envName)) return "apk";
            if ("native".equalsIgnoreCase(envName)) return "pkg";
            return "apt";
        }

        @NonNull
        public String buildInstallCommand(@NonNull String packageOrCmd) {
            String pkg = COMMAND_TO_PACKAGE.get(packageOrCmd);
            if (pkg == null) pkg = packageOrCmd;
            String pm = getPackageManager();
            String sudoPrefix = (isRemote && isCommandInstalled("sudo")
                && (remoteTarget == null || !remoteTarget.startsWith("root@"))) ? "sudo " : "";
            switch (pm) {
                case "pkg":
                    return "pkg install -y " + pkg;
                case "apk":
                    if ("python-pip".equals(pkg)) pkg = "py3-pip";
                    else if ("python".equals(pkg)) pkg = "python3";
                    else if ("openjdk-17".equals(pkg)) pkg = "openjdk17";
                    else if ("docker.io".equals(pkg)) pkg = "docker";
                    return sudoPrefix + "apk add " + pkg;
                case "dnf":
                    if ("python-pip".equals(pkg)) pkg = "python3-pip";
                    else if ("python".equals(pkg)) pkg = "python3";
                    else if ("docker.io".equals(pkg)) pkg = "docker";
                    return sudoPrefix + "dnf install -y " + pkg;
                case "yum":
                    if ("python-pip".equals(pkg)) pkg = "python3-pip";
                    else if ("python".equals(pkg)) pkg = "python3";
                    return sudoPrefix + "yum install -y " + pkg;
                case "pacman":
                    if ("python-pip".equals(pkg)) pkg = "python-pip";
                    else if ("docker.io".equals(pkg)) pkg = "docker";
                    return sudoPrefix + "pacman -S --noconfirm " + pkg;
                case "brew":
                    if ("python-pip".equals(pkg)) pkg = "python3";
                    else if ("docker.io".equals(pkg)) pkg = "docker";
                    return "brew install " + pkg;
                default:
                    if ("python-pip".equals(pkg)) pkg = "python3-pip";
                    else if ("python".equals(pkg)) pkg = "python3";
                    return sudoPrefix + "apt install -y " + pkg;
            }
        }
    }

    private static volatile Snapshot sCachedSnapshot = null;
    private static final Map<String, Snapshot> sRemoteSnapshots = new ConcurrentHashMap<>();
    private static final Set<String> sRemoteProbesInFlight = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final ExecutorService sScanExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "StudioInventory-scan");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService sRemoteProbeExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "StudioInventory-remote");
        t.setDaemon(true);
        return t;
    });
    private static volatile boolean sScanInFlight = false;

    private StudioSystemInventory() {}

    /** Returns the latest cached local/distro snapshot (never blocks UI thread) and kicks off an async refresh if stale. */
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

    /**
     * Returns a snapshot tailored to an active remote SSH server session.
     * Immediately supplies a smart remote Linux/POSIX snapshot (inferred from prompt/transcript)
     * and, when a ControlMaster mux socket exists, probes the actual remote server OS, package
     * manager, and installed binaries asynchronously without disturbing the interactive shell!
     */
    @NonNull
    public static Snapshot getRemoteSnapshot(@NonNull Context context,
                                             @Nullable RemoteServerManager.Server server,
                                             @Nullable String transcriptHint) {
        String key = server != null ? ("ssh:" + server.id) : "ssh:remote";
        String target = server != null ? server.getEndpoint() : "remote SSH host";
        Snapshot cached = sRemoteSnapshots.get(key);
        long now = System.currentTimeMillis();
        if (cached != null && (now - cached.capturedAtMs) <= REMOTE_CACHE_TTL_MS) {
            return cached;
        }
        if (server != null && server.isSftp()) {
            triggerRemoteControlMasterProbeAsync(context.getApplicationContext(), server, key);
        }
        if (cached != null) return cached;

        // Smart immediate fallback inferred from any visible OS/prompt hints in the terminal
        String inferredPm = inferPackageManagerFromHint(transcriptHint);
        String inferredOs = inferOsFromHint(transcriptHint);
        Set<String> cmds = new HashSet<>(SHELL_BUILTINS);
        cmds.addAll(STANDARD_REMOTE_LINUX_COMMANDS);
        List<String> notableInst = new ArrayList<>();
        List<String> notableMiss = new ArrayList<>();
        for (String tool : NOTABLE_TOOLS) {
            if (cmds.contains(tool)) notableInst.add(tool);
            else if (!tool.endsWith("-bridge") && !"bytemixer".equals(tool)
                && !"proot-distro".equals(tool) && !"llama-server".equals(tool) && !"rish".equals(tool)
                && !"hint".equals(tool) && !"termux-api".equals(tool)) {
                notableMiss.add(tool);
            }
        }
        return new Snapshot(key, cmds, Collections.emptySet(), notableInst, notableMiss,
            0L, true, target, inferredPm, inferredOs);
    }

    /** Invalidates cached inventory for a specific remote server (e.g. after running apt/apk/dnf install). */
    public static void invalidateRemote(@NonNull Context context, @Nullable RemoteServerManager.Server server) {
        String key = server != null ? ("ssh:" + server.id) : "ssh:remote";
        sRemoteSnapshots.remove(key);
        if (server != null && server.isSftp()) {
            triggerRemoteControlMasterProbeAsync(context.getApplicationContext(), server, key);
        }
    }

    private static void triggerRemoteControlMasterProbeAsync(@NonNull Context appContext,
                                                             @NonNull RemoteServerManager.Server server,
                                                             @NonNull String cacheKey) {
        File sock = RemoteServerManager.getControlSocket(server);
        if (!sock.exists()) return;
        if (!sRemoteProbesInFlight.add(cacheKey)) return;
        sRemoteProbeExecutor.execute(() -> {
            try {
                File sshBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/ssh");
                if (!sshBin.canExecute()) return;
                String userAtHost = (server.user != null && !server.user.isEmpty())
                    ? (server.user + "@" + server.host) : server.host;
                // Lightweight single-roundtrip probe over the EXISTING ControlMaster socket
                String probeScript = "printf 'OS:'; uname -srm 2>/dev/null; "
                    + "printf 'DISTRO:'; (. /etc/os-release 2>/dev/null && printf '%s' \"$PRETTY_NAME\") || true; echo; "
                    + "printf 'PM:'; for pm in apt apk dnf yum pacman brew pkg; do command -v \"$pm\" >/dev/null 2>&1 && { printf '%s' \"$pm\"; break; }; done; echo; "
                    + "printf 'BINS:'; ls /usr/bin /bin /usr/local/bin /usr/sbin 2>/dev/null | head -n 500 | tr '\\n' ' '; echo";
                ProcessBuilder pb = new ProcessBuilder(
                    sshBin.getAbsolutePath(),
                    "-S", sock.getAbsolutePath(),
                    "-o", "ControlMaster=no",
                    "-o", "BatchMode=yes",
                    "-o", "ConnectTimeout=3",
                    "-p", String.valueOf(server.port > 0 ? server.port : 22),
                    userAtHost,
                    probeScript
                );
                pb.redirectErrorStream(true);
                Process p = pb.start();
                StringBuilder out = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        out.append(line).append('\n');
                    }
                }
                long deadline = System.currentTimeMillis() + 4_000L;
                int exitCode = -1;
                boolean finished = false;
                while (System.currentTimeMillis() < deadline) {
                    try {
                        exitCode = p.exitValue();
                        finished = true;
                        break;
                    } catch (IllegalThreadStateException notDone) {
                        try { Thread.sleep(40L); } catch (InterruptedException ie) { break; }
                    }
                }
                if (!finished) {
                    p.destroy();
                    return;
                }
                if (exitCode != 0 || out.length() == 0) return;

                String osLine = "";
                String distroLine = "";
                String pmLine = "";
                Set<String> cmds = new HashSet<>(SHELL_BUILTINS);
                for (String l : out.toString().split("\n")) {
                    if (l.startsWith("OS:")) osLine = l.substring(3).trim();
                    else if (l.startsWith("DISTRO:")) distroLine = l.substring(7).trim();
                    else if (l.startsWith("PM:")) pmLine = l.substring(3).trim();
                    else if (l.startsWith("BINS:")) {
                        for (String tok : l.substring(5).trim().split("\\s+")) {
                            if (!tok.isEmpty() && !tok.endsWith(":") && !tok.startsWith(".")) {
                                cmds.add(tok);
                            }
                        }
                    }
                }
                if (cmds.size() <= SHELL_BUILTINS.size() + 5) {
                    // Fallback if ls was restricted
                    cmds.addAll(STANDARD_REMOTE_LINUX_COMMANDS);
                }
                String osSummary = distroLine.isEmpty() ? osLine : (distroLine + (osLine.isEmpty() ? "" : (" (" + osLine + ")")));
                String pm = pmLine.isEmpty() ? inferPackageManagerFromHint(osSummary) : pmLine;
                List<String> notableInst = new ArrayList<>();
                List<String> notableMiss = new ArrayList<>();
                for (String tool : NOTABLE_TOOLS) {
                    if (tool.endsWith("-bridge") || "bytemixer".equals(tool)
                        || "proot-distro".equals(tool) || "llama-server".equals(tool)
                        || "rish".equals(tool) || "hint".equals(tool) || "termux-api".equals(tool)) {
                        continue;
                    }
                    if (cmds.contains(tool)) notableInst.add(tool);
                    else notableMiss.add(tool);
                }
                sRemoteSnapshots.put(cacheKey, new Snapshot(
                    cacheKey, cmds, Collections.emptySet(), notableInst, notableMiss,
                    System.currentTimeMillis(), true, server.getEndpoint(), pm,
                    osSummary.isEmpty() ? "Remote Linux/Unix" : osSummary
                ));
            } catch (Throwable ignored) {
            } finally {
                sRemoteProbesInFlight.remove(cacheKey);
            }
        });
    }

    @NonNull
    public static String inferPackageManagerFromHint(@Nullable String hint) {
        if (hint == null || hint.isEmpty()) return "apt";
        String lower = hint.toLowerCase(Locale.ROOT);
        if (lower.contains("alpine") || lower.contains("apk ")) return "apk";
        if (lower.contains("fedora") || lower.contains("rocky") || lower.contains("alma")
            || lower.contains("rhel") || lower.contains("dnf ")) return "dnf";
        if (lower.contains("centos") || lower.contains("amzn") || lower.contains("yum ")) return "yum";
        if (lower.contains("arch") || lower.contains("manjaro") || lower.contains("pacman")) return "pacman";
        if (lower.contains("darwin") || lower.contains("macos") || lower.contains("homebrew")) return "brew";
        if (lower.contains("freebsd") || lower.contains("termux")) return "pkg";
        return "apt";
    }

    @NonNull
    private static String inferOsFromHint(@Nullable String hint) {
        if (hint == null || hint.isEmpty()) return "Remote SSH Linux/POSIX";
        String lower = hint.toLowerCase(Locale.ROOT);
        if (lower.contains("ubuntu")) return "Ubuntu Linux (SSH)";
        if (lower.contains("debian")) return "Debian Linux (SSH)";
        if (lower.contains("alpine")) return "Alpine Linux (SSH)";
        if (lower.contains("fedora")) return "Fedora Linux (SSH)";
        if (lower.contains("centos") || lower.contains("rhel") || lower.contains("rocky")) return "RHEL/CentOS Linux (SSH)";
        if (lower.contains("arch")) return "Arch Linux (SSH)";
        if (lower.contains("darwin") || lower.contains("macos")) return "macOS (SSH)";
        return "Remote SSH Linux/POSIX";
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
            File rootfs = StudioEnvironmentBridge.findDistroRootfs(envName.toLowerCase(Locale.ROOT));
            if (rootfs != null && rootfs.isDirectory()) {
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

    /** Builds a concise, accurate environment & installed-packages brief for AI Copilot & Atlas (local, PRoot, or SSH). */
    @NonNull
    public static String buildAiContextSummary(@NonNull Context context,
                                               @NonNull String envName,
                                               @Nullable TerminalSession session) {
        RemoteServerManager rsm = RemoteServerManager.getInstance(context);
        RemoteServerManager.Server activeServer = rsm.getServerForSession(session);
        String transcriptHint = extractShortTranscriptHint(session);
        boolean looksRemotePrompt = activeServer != null
            || StudioAiCopilotEngine.detectRemotePromptHint(extractCursorRowText(session)) != null;

        StringBuilder sb = new StringBuilder();
        if (looksRemotePrompt) {
            Snapshot snap = getRemoteSnapshot(context, activeServer, transcriptHint);
            String hostLabel = activeServer != null
                ? (activeServer.getDisplayName() + " [" + activeServer.getEndpoint() + "]")
                : "Remote SSH session";
            sb.append("Active Environment: Remote SSH Server — ").append(hostLabel);
            if (snap.remoteOsInfo != null && !snap.remoteOsInfo.isEmpty()) {
                sb.append(" (").append(snap.remoteOsInfo).append(')');
            }
            sb.append(" | Package manager: ").append(snap.getPackageManager()).append('\n');
            sb.append("Note: Commands executed in this terminal run on the REMOTE SERVER, not local Android.\n");
            if (!snap.notableInstalled.isEmpty()) {
                sb.append("Available remote tools: ").append(joinList(snap.notableInstalled, ", ")).append('\n');
            }
            if (!snap.notableMissing.isEmpty()) {
                int maxMiss = Math.min(10, snap.notableMissing.size());
                sb.append("Not detected on remote: ").append(joinList(snap.notableMissing.subList(0, maxMiss), ", ")).append('\n');
            }
        } else {
            Snapshot snap = getSnapshot(context, envName);
            String cwd = resolveSessionCwd(session);
            List<String> cwdEntries = listCwdEntries(session);
            String projectType = detectProjectType(cwdEntries);

            sb.append("Active Environment: ").append("native".equalsIgnoreCase(envName)
                ? "Termux Native (Android, no sudo)"
                : ("PRoot Linux (" + envName + ")"));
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
            sb.append("Termux Studio built-in CLIs: ").append(joinList(STUDIO_BUILTIN_TOOLS, "; ")).append('\n');
        }

        String serversBrief = rsm.getConnectedServersBrief();
        if (!serversBrief.isEmpty()) {
            sb.append("Connected remote servers: ").append(serversBrief).append('\n');
        }
        return sb.toString();
    }

    @Nullable
    private static String extractCursorRowText(@Nullable TerminalSession session) {
        if (session == null) return null;
        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.getScreen() == null) return null;
        int row = emu.getCursorRow();
        if (row < 0 || row >= emu.mRows) return null;
        try {
            return emu.getScreen().getSelectedText(0, row, emu.mColumns - 1, row);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Nullable
    private static String extractShortTranscriptHint(@Nullable TerminalSession session) {
        if (session == null) return null;
        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.getScreen() == null) return null;
        try {
            String full = emu.getScreen().getTranscriptTextWithoutJoinedLines();
            if (full == null || full.isEmpty()) return null;
            return full.length() <= 600 ? full : full.substring(full.length() - 600);
        } catch (Throwable ignored) {
            return null;
        }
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
        return createTestSnapshot(envName, commands, packages, false, null, null, null);
    }

    /** Creates an in-memory local or remote SSH snapshot for unit tests. */
    @NonNull
    public static Snapshot createTestSnapshot(@NonNull String envName,
                                              @NonNull Set<String> commands,
                                              @NonNull Set<String> packages,
                                              boolean isRemote,
                                              @Nullable String remoteTarget,
                                              @Nullable String detectedPkgManager,
                                              @Nullable String remoteOsInfo) {
        Set<String> allCmds = new LinkedHashSet<>(SHELL_BUILTINS);
        allCmds.addAll(commands);
        List<String> inst = new ArrayList<>();
        List<String> miss = new ArrayList<>();
        for (String t : NOTABLE_TOOLS) {
            if (allCmds.contains(t)) inst.add(t);
            else miss.add(t);
        }
        return new Snapshot(envName, allCmds, packages, inst, miss, System.currentTimeMillis(),
            isRemote, remoteTarget, detectedPkgManager, remoteOsInfo);
    }
}
