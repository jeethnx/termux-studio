package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Universal multi-server OpenSSH / SFTP / FTP hub.
 * <ul>
 *   <li>Saved server profiles (never including passwords) live in the studio preferences.</li>
 *   <li>Passwords are kept in memory only, and reach the connector script solely through the one-shot
 *   environment of the dedicated session that executes it directly (no shell-typing race).</li>
 *   <li><b>OpenSSH / SFTP</b> servers connect via a smart cascade: multiplexed SSH master
 *   ({@code ~/.termux/remote/c_<id>}) with automatic key discovery, permission repair, legacy algorithm
 *   fallback, host-key change recovery, and seamless direct SFTP fallback for SFTP-only servers.</li>
 *   <li><b>FTP</b> servers are connected while their interactive {@code lftp} session lives (tracked by a
 *   PID state file written by the script).</li>
 * </ul>
 */
public final class RemoteServerManager {

    private static final String LOG_TAG = "RemoteServerManager";

    public static final String PROTOCOL_SFTP = "sftp";
    public static final String PROTOCOL_FTP = "ftp";

    public static final String AUTH_AUTO = "auto";
    public static final String AUTH_KEY = "key";
    public static final String AUTH_PASSWORD = "password";
    public static final String AUTH_INTERACTIVE = "interactive";

    private static final String KEY_SERVERS = "studio_remote_servers_json";
    private static final long POLL_INTERVAL_MS = 2000L;
    private static final long CLI_STABILITY_MS = 800L;
    private static final int MAX_SESSIONS = 8;

    private static final List<String> PREFERRED_KEY_NAMES = Arrays.asList(
        "id_ed25519", "id_ed25519_sk", "id_ecdsa", "id_ecdsa_sk", "id_rsa", "id_dsa");

    /** A saved server profile. Passwords and keys are encrypted natively in {@link RemoteServerSecurityStore}. */
    public static final class Server {
        public final String id;
        public String name;
        public String protocol;
        public String host;
        public int port;
        public String user;
        /** Optional SSH private key path (SFTP/SSH only), kept blank in prefs and encrypted in store. */
        public String keyPath;
        /** Auth strategy: {@code auto} (universal try-all cascade), {@code key}, {@code password}, {@code interactive}. */
        public String authMode;
        /** Optional SSH Bastion / Jump Host ({@code -J user@bastion:port}). */
        public String jumpHost;
        /** Optional extra SSH flags/options (e.g. {@code -4 -A -C -D 1080 -o ProxyCommand=...}). */
        public String extraOptions;
        /** Optional "Remote AI / Web Interface Port or URL" exactly as typed. */
        public String uiSpec;
        /** Local end of the SFTP tunnel to the remote web interface (0 = none). */
        public int localPort;

        public Server(@NonNull String id) {
            this.id = id;
            this.name = "";
            this.protocol = PROTOCOL_SFTP;
            this.host = "";
            this.port = 22;
            this.user = "";
            this.keyPath = "";
            this.authMode = AUTH_AUTO;
            this.jumpHost = "";
            this.extraOptions = "";
            this.uiSpec = "";
        }

        public boolean isSftp() {
            return PROTOCOL_SFTP.equals(protocol);
        }

        @NonNull
        public String getEffectiveAuthMode() {
            return normalizeAuthMode(authMode);
        }

        @Nullable
        public UiTarget getUiTarget() {
            return parseUiSpec(uiSpec);
        }

        public boolean hasUi() {
            UiTarget target = getUiTarget();
            return target != null && (!isSftp() || localPort > 0);
        }

        /** The URL the sandbox should load, or {@code null} if no interface is configured. */
        @Nullable
        public String getUiUrl() {
            UiTarget target = getUiTarget();
            if (target == null) return null;
            if (isSftp()) {
                if (localPort <= 0) return null;
                return target.scheme + "://127.0.0.1:" + localPort + target.path;
            }
            // FTP has no tunnel: a loopback URL can only mean "on the server itself".
            String h = isLoopback(target.host) ? this.host : target.host;
            return target.scheme + "://" + h + ":" + target.port + target.path;
        }

        @NonNull
        public String getEndpoint() {
            if (user == null || user.isEmpty()) return host + ":" + port;
            return user + "@" + host + ":" + port;
        }

        @NonNull
        public String getDisplayName() {
            return name == null || name.trim().isEmpty() ? getEndpoint() : name.trim();
        }
    }

    /** Parsed remote web interface target. */
    public static final class UiTarget {
        public final String scheme;
        public final String host;
        public final int port;
        /** Path plus optional query, e.g. "/chat?x=1" (may be empty). */
        public final String path;

        UiTarget(String scheme, String host, int port, String path) {
            this.scheme = scheme;
            this.host = host;
            this.port = port;
            this.path = path;
        }
    }

    /** Parsed result from an OpenSSH/SFTP/sshpass/autossh/mosh command line, URI, or user@host:port string. */
    public static final class ParsedConnection {
        @Nullable public String protocol;
        @Nullable public String aliasName;
        @Nullable public String host;
        public int port = -1;
        @Nullable public String user;
        @Nullable public String keyPath;
        @Nullable public String password;
        @Nullable public String jumpHost;
        @Nullable public String extraOptions;
        @Nullable public String uiSpec;
        public boolean preferSftpFiles;
    }

    /** A host entry discovered from {@code ~/.ssh/config}. */
    public static final class SshConfigEntry {
        public final String alias;
        public final String host;
        public final int port;
        public final String user;
        public final String keyPath;
        public final String jumpHost;

        SshConfigEntry(@NonNull String alias, @NonNull String host, int port,
                       @NonNull String user, @NonNull String keyPath) {
            this(alias, host, port, user, keyPath, "");
        }

        SshConfigEntry(@NonNull String alias, @NonNull String host, int port,
                       @NonNull String user, @NonNull String keyPath, @NonNull String jumpHost) {
            this.alias = alias;
            this.host = host;
            this.port = port;
            this.user = user;
            this.keyPath = keyPath;
            this.jumpHost = jumpHost;
        }
    }

    /** Live external CLI SSH / SFTP process detected via {@code /proc/<pid>/cmdline}. */
    private static final class DetectedCliSsh {
        final int pid;
        @NonNull final ParsedConnection parsed;
        final boolean isSftp;

        DetectedCliSsh(int pid, @NonNull ParsedConnection parsed, boolean isSftp) {
            this.pid = pid;
            this.parsed = parsed;
            this.isSftp = isSftp;
        }
    }

    public interface Listener {
        /** Always called on the main thread with the servers that are connected right now. */
        void onConnectedServersChanged(@NonNull List<Server> connected);
    }

    private static volatile RemoteServerManager sInstance;

    @NonNull
    public static RemoteServerManager getInstance(@NonNull Context context) {
        RemoteServerManager instance = sInstance;
        if (instance == null) {
            synchronized (RemoteServerManager.class) {
                instance = sInstance;
                if (instance == null) {
                    instance = new RemoteServerManager(context.getApplicationContext());
                    sInstance = instance;
                }
            }
        }
        return instance;
    }

    private static final Set<String> sManagedSessionHandles = Collections.newSetFromMap(new ConcurrentHashMap<>());

    /** Returns true if {@code session} was launched by the Remote Server module (excluded from Secret Vault monitor). */
    public static boolean isManagedServerSession(@Nullable TerminalSession session) {
        return session != null && session.mHandle != null && sManagedSessionHandles.contains(session.mHandle);
    }

    private final Context mContext;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> mListeners = new CopyOnWriteArrayList<>();
    private final Map<String, String> mPasswords = new ConcurrentHashMap<>();
    private final Map<String, TerminalSession> mActiveSessions = new ConcurrentHashMap<>();
    private final Map<String, Set<Integer>> mExternalSshPids = new ConcurrentHashMap<>();
    private final Map<String, String> mExternalConnectionNotes = new ConcurrentHashMap<>();
    private final Map<Integer, Long> mFirstSeenCliPids = new ConcurrentHashMap<>();
    private final ScheduledExecutorService mExecutor = Executors.newSingleThreadScheduledExecutor();
    private ScheduledFuture<?> mPollFuture;
    private volatile List<Server> mConnected = new ArrayList<>();
    private volatile String mLastConnectedKey = null;

    private RemoteServerManager(@NonNull Context context) {
        mContext = context;
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Listeners / polling                                                                      */
    /* ---------------------------------------------------------------------------------------- */

    public void addListener(@NonNull Listener listener) {
        if (!mListeners.contains(listener)) mListeners.add(listener);
        // Deliver the current state right away.
        final List<Server> snapshot = new ArrayList<>(mConnected);
        mMainHandler.post(() -> listener.onConnectedServersChanged(snapshot));
    }

    public void removeListener(@NonNull Listener listener) {
        mListeners.remove(listener);
    }

    public synchronized void startPolling() {
        if (mPollFuture != null && !mPollFuture.isDone()) return;
        mPollFuture = mExecutor.scheduleWithFixedDelay(this::pollOnce, 0L, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    public synchronized void stopPolling() {
        if (mPollFuture != null) {
            mPollFuture.cancel(false);
            mPollFuture = null;
        }
    }

    /** Re-check every saved server soon (for example right after connecting or disconnecting). */
    public void refreshNow() {
        try {
            mExecutor.execute(this::pollOnce);
        } catch (Exception ignored) {}
    }

    @NonNull
    public List<Server> getConnected() {
        return new ArrayList<>(mConnected);
    }

    public boolean isConnected(@NonNull String serverId) {
        for (Server s : mConnected) if (s.id.equals(serverId)) return true;
        return false;
    }

    /**
     * Resolves the active remote {@link Server} attached to {@code session}, whether launched
     * via the Remote Server GUI (managed session) or started manually via CLI {@code ssh}/{@code sftp}
     * inside that terminal session.
     */
    @Nullable
    public Server getServerForSession(@Nullable TerminalSession session) {
        if (session == null) return null;
        // 1. Direct managed session match
        for (Map.Entry<String, TerminalSession> entry : mActiveSessions.entrySet()) {
            TerminalSession s = entry.getValue();
            if (s == session || (s != null && s.mHandle != null && s.mHandle.equals(session.mHandle))) {
                Server srv = findServerById(entry.getKey());
                if (srv != null) return srv;
            }
        }
        // 2. Descendant CLI ssh/sftp process match under this TerminalSession's shell PID
        int sessionPid = session.getPid();
        if (sessionPid > 0 && !mExternalSshPids.isEmpty()) {
            for (Map.Entry<String, Set<Integer>> entry : mExternalSshPids.entrySet()) {
                Set<Integer> pids = entry.getValue();
                if (pids == null || pids.isEmpty()) continue;
                for (Integer sshPid : pids) {
                    if (sshPid != null && isDescendantPid(sshPid, sessionPid)) {
                        Server srv = findServerById(entry.getKey());
                        if (srv != null) return srv;
                    }
                }
            }
        }
        return null;
    }

    @Nullable
    public Server findServerById(@Nullable String serverId) {
        if (serverId == null || serverId.isEmpty()) return null;
        for (Server s : mConnected) {
            if (serverId.equals(s.id)) return s;
        }
        for (Server s : getServers()) {
            if (serverId.equals(s.id)) return s;
        }
        return null;
    }

    /** Returns a concise one-line brief of currently connected remote servers for AI context. */
    @NonNull
    public String getConnectedServersBrief() {
        List<Server> list = getConnected();
        if (list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            Server s = list.get(i);
            if (i > 0) sb.append(", ");
            sb.append(s.getDisplayName()).append(" (").append(s.getEndpoint()).append(')');
        }
        return sb.toString();
    }

    private static boolean isDescendantPid(int childPid, int ancestorPid) {
        int cur = childPid;
        for (int depth = 0; depth < 8 && cur > 1; depth++) {
            if (cur == ancestorPid) return true;
            int ppid = readParentPid(cur);
            if (ppid <= 1 || ppid == cur) return false;
            cur = ppid;
        }
        return false;
    }

    private static int readParentPid(int pid) {
        try {
            File stat = new File("/proc/" + pid + "/stat");
            if (!stat.isFile()) return -1;
            byte[] buf = new byte[512];
            int n;
            try (java.io.FileInputStream fis = new java.io.FileInputStream(stat)) {
                n = fis.read(buf);
            }
            if (n <= 0) return -1;
            String s = new String(buf, 0, n, StandardCharsets.UTF_8);
            int closeParen = s.lastIndexOf(')');
            if (closeParen < 0 || closeParen + 2 >= s.length()) return -1;
            String[] fields = s.substring(closeParen + 2).trim().split("\\s+");
            // fields[0] = state, fields[1] = ppid
            return fields.length >= 2 ? Integer.parseInt(fields[1]) : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void pollOnce() {
        try {
            // Prune dead sessions from memory so finished TerminalSession objects can be GC'd.
            for (Map.Entry<String, TerminalSession> entry : mActiveSessions.entrySet()) {
                TerminalSession s = entry.getValue();
                if (s == null || !s.isRunning()) {
                    mActiveSessions.remove(entry.getKey(), s);
                    if (s != null && s.mHandle != null) sManagedSessionHandles.remove(s.mHandle);
                }
            }

            // Detect active CLI SSH/SFTP sessions in Termux and auto-save their formatted configuration!
            Map<String, Set<Integer>> liveCliByServer = new HashMap<>();
            Map<String, String> liveCliNotes = new HashMap<>();
            boolean needsStabilityRecheck = detectAndRegisterActiveCliSsh(liveCliByServer, liveCliNotes);

            mExternalSshPids.clear();
            mExternalSshPids.putAll(liveCliByServer);
            mExternalConnectionNotes.clear();
            mExternalConnectionNotes.putAll(liveCliNotes);

            List<Server> connected = new ArrayList<>();
            for (Server server : getServers()) {
                boolean managedAlive = server.isSftp() ? isSftpAlive(server) : isFtpAlive(server);
                Set<Integer> cliPids = liveCliByServer.get(server.id);
                boolean cliAlive = cliPids != null && !cliPids.isEmpty();
                if (managedAlive || cliAlive) connected.add(server);
            }

            StringBuilder key = new StringBuilder();
            for (Server s : connected) {
                key.append(s.id).append(':').append(s.localPort);
                String note = liveCliNotes.get(s.id);
                if (note != null) key.append(':').append(note);
                key.append(';');
            }
            String newKey = key.toString();
            mConnected = connected;
            if (needsStabilityRecheck) {
                mMainHandler.postDelayed(this::refreshNow, CLI_STABILITY_MS + 150L);
            }
            if (newKey.equals(mLastConnectedKey)) return;
            mLastConnectedKey = newKey;

            final List<Server> snapshot = new ArrayList<>(connected);
            mMainHandler.post(() -> {
                for (Listener l : mListeners) l.onConnectedServersChanged(snapshot);
            });
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Polling failed", t);
        }
    }

    /**
     * Scans running own-UID Termux processes in {@code /proc/<pid>/cmdline} to detect active
     * CLI {@code ssh}, {@code sftp}, {@code autossh}, {@code sshpass}, or {@code mosh} connections,
     * auto-saves their formatted configuration into Saved Servers (with any key path or password
     * encrypted natively in {@link RemoteServerSecurityStore}), and maps live PIDs to server IDs.
     */
    private boolean detectAndRegisterActiveCliSsh(@NonNull Map<String, Set<Integer>> outPidsByServer,
                                                  @NonNull Map<String, String> outNotesByServer) {
        boolean needsRecheck = false;
        try {
            File procDir = new File("/proc");
            File[] entries = procDir.listFiles();
            if (entries == null || entries.length == 0) return false;

            Set<Integer> managedPids = collectManagedRemotePids();
            List<SshConfigEntry> sshConfigs = null;
            Set<Integer> seenNow = new HashSet<>();
            long now = System.currentTimeMillis();

            for (File entry : entries) {
                String name = entry.getName();
                if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
                int pid;
                try {
                    pid = Integer.parseInt(name);
                } catch (NumberFormatException ignored) {
                    continue;
                }
                if (managedPids.contains(pid)) continue;

                List<String> argv = readProcCmdline(entry);
                if (argv == null || argv.isEmpty()) continue;
                if (!looksLikeSshBinary(argv.get(0))) continue;

                if (sshConfigs == null) {
                    sshConfigs = discoverSshConfigHosts();
                }
                ParsedConnection parsed = parseSshArgv(argv, sshConfigs);
                if (parsed == null || !isValidHost(parsed.host)) continue;

                seenNow.add(pid);
                Long firstSeen = mFirstSeenCliPids.get(pid);
                if (firstSeen == null) {
                    mFirstSeenCliPids.put(pid, now);
                    needsRecheck = true;
                    continue;
                }
                if (now - firstSeen < CLI_STABILITY_MS) {
                    needsRecheck = true;
                    continue;
                }

                DetectedCliSsh detected = new DetectedCliSsh(pid, parsed, parsed.preferSftpFiles);
                Server saved = upsertDetectedCliServer(detected);
                if (saved == null) continue;

                Set<Integer> pids = outPidsByServer.get(saved.id);
                if (pids == null) {
                    pids = new LinkedHashSet<>();
                    outPidsByServer.put(saved.id, pids);
                }
                pids.add(pid);
                String modeLabel = detected.isSftp ? "CLI SFTP" : "CLI SSH";
                outNotesByServer.put(saved.id, modeLabel + " \u00b7 PID " + pid);
            }

            // Prune exited PIDs from debounce map
            for (Integer pid : new ArrayList<>(mFirstSeenCliPids.keySet())) {
                if (!seenNow.contains(pid)) mFirstSeenCliPids.remove(pid);
            }
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "CLI SSH process scan skipped: " + t.getMessage());
        }
        return needsRecheck;
    }

    @NonNull
    private Set<Integer> collectManagedRemotePids() {
        Set<Integer> pids = new HashSet<>();
        File dir = getStateDir();
        if (!dir.isDirectory()) return pids;
        File[] files = dir.listFiles();
        if (files == null) return pids;
        for (File f : files) {
            String n = f.getName();
            if (n.endsWith(".pid") || n.endsWith(".ftp")) {
                int pid = readPid(f);
                if (pid > 0) pids.add(pid);
            }
        }
        return pids;
    }

    @Nullable
    private static List<String> readProcCmdline(@NonNull File pidDir) {
        File cmdFile = new File(pidDir, "cmdline");
        if (!cmdFile.isFile() || !cmdFile.canRead()) return null;
        try (java.io.FileInputStream fis = new java.io.FileInputStream(cmdFile)) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while (total < buf.length && (read = fis.read(buf, total, buf.length - total)) > 0) {
                total += read;
            }
            if (total <= 0) return null;
            List<String> args = new ArrayList<>();
            int start = 0;
            for (int i = 0; i < total; i++) {
                if (buf[i] == 0) {
                    if (i > start) {
                        args.add(new String(buf, start, i - start, StandardCharsets.UTF_8));
                    }
                    start = i + 1;
                }
            }
            if (start < total) {
                args.add(new String(buf, start, total - start, StandardCharsets.UTF_8));
            }
            return args.isEmpty() ? null : args;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean looksLikeSshBinary(@Nullable String arg0) {
        if (arg0 == null || arg0.isEmpty()) return false;
        String base = arg0;
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        base = base.toLowerCase(Locale.ROOT);
        return base.equals("ssh") || base.equals("sftp") || base.equals("autossh")
            || base.equals("sshpass") || base.equals("mosh") || base.equals("mosh-client");
    }

    @Nullable
    private synchronized Server upsertDetectedCliServer(@NonNull DetectedCliSsh detected) {
        ParsedConnection p = detected.parsed;
        String host = stripBrackets(sanitizeFieldInput(p.host));
        int port = isValidPort(p.port) ? p.port : 22;
        String user = sanitizeFieldInput(p.user);
        if (!isValidHost(host) || !isValidOptionalUser(user)) return null;

        List<Server> existingList = getServers();
        Server match = null;
        for (Server s : existingList) {
            if (!s.isSftp()) continue;
            if (s.host.equalsIgnoreCase(host) && s.port == port && s.user.equals(user)) {
                match = s;
                break;
            }
        }

        boolean changed = false;
        Server target;
        if (match == null) {
            target = newServer();
            target.protocol = PROTOCOL_SFTP;
            target.host = host;
            target.port = port;
            target.user = user;
            target.name = (p.aliasName != null && !p.aliasName.isEmpty()) ? p.aliasName : "";
            target.authMode = AUTH_AUTO;
            target.jumpHost = (p.jumpHost != null && isValidJumpHost(p.jumpHost)) ? p.jumpHost : "";
            target.extraOptions = (p.extraOptions != null && isValidExtraOptions(p.extraOptions)) ? p.extraOptions : "";
            target.uiSpec = (p.uiSpec != null && isValidUiSpec(p.uiSpec)) ? p.uiSpec : "";
            changed = true;
        } else {
            target = match;
            if (target.name.isEmpty() && p.aliasName != null && !p.aliasName.isEmpty()) {
                target.name = p.aliasName;
                changed = true;
            }
            if (p.jumpHost != null && !p.jumpHost.isEmpty() && isValidJumpHost(p.jumpHost)
                && !p.jumpHost.equals(target.jumpHost)) {
                target.jumpHost = p.jumpHost;
                changed = true;
            }
            if (p.extraOptions != null && !p.extraOptions.isEmpty() && isValidExtraOptions(p.extraOptions)
                && !p.extraOptions.equals(target.extraOptions)) {
                target.extraOptions = p.extraOptions;
                changed = true;
            }
            if (target.uiSpec.isEmpty() && p.uiSpec != null && !p.uiSpec.isEmpty() && isValidUiSpec(p.uiSpec)) {
                target.uiSpec = p.uiSpec;
                changed = true;
            }
        }

        Server saved = changed ? saveServer(target) : target;

        // Securely save detected keyPath / sshpass password in encrypted RemoteServerSecurityStore
        String detKey = (p.keyPath != null && !p.keyPath.isEmpty()) ? normalizeKeyPath(p.keyPath) : "";
        String detPass = p.password != null ? p.password : "";
        if (!detKey.isEmpty() || !detPass.isEmpty()) {
            RemoteServerSecurityStore.ServerCredentials prev =
                RemoteServerSecurityStore.loadCredentials(mContext, saved.id);
            String nextKeyPath = (!detKey.isEmpty() && isValidKeyPath(detKey)) ? detKey : prev.keyPath;
            String nextInline = (!detKey.isEmpty() && isValidKeyPath(detKey)) ? "" : prev.inlineKey;
            String nextPass = !detPass.isEmpty() ? detPass : prev.password;
            if (!nextPass.equals(prev.password) || !nextKeyPath.equals(prev.keyPath) || !nextInline.equals(prev.inlineKey)) {
                RemoteServerSecurityStore.saveCredentials(mContext, saved.id,
                    new RemoteServerSecurityStore.ServerCredentials(nextPass, nextKeyPath, nextInline));
            }
        }
        return saved;
    }

    @NonNull
    private static File getStateDir() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH + "/.termux/remote");
    }

    @NonNull
    public static File getControlSocket(@NonNull Server server) {
        return new File(getStateDir(), "c_" + server.id);
    }

    @NonNull
    private static File getLegacyControlSocket(@NonNull Server server) {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH + "/.ssh/ctl_" + server.host + "_" + server.port + "_" + server.user);
    }

    @NonNull
    private static File getRemotePidFile(@NonNull Server server) {
        return new File(getStateDir(), server.id + ".pid");
    }

    @NonNull
    private static File getRemoteMetaFile(@NonNull Server server) {
        return new File(getStateDir(), server.id + ".meta");
    }

    @NonNull
    private static File getStatusFile(@NonNull Server server) {
        return new File(getStateDir(), server.id + ".status");
    }

    /** Returns true if a multiplexed SSH master socket OR direct SSH/SFTP session is alive. */
    private static boolean isSftpAlive(@NonNull Server server) {
        if (isSocketAlive(getControlSocket(server))) return true;
        if (isSocketAlive(getLegacyControlSocket(server))) return true;
        return isPidFileAlive(getRemotePidFile(server));
    }

    /** The SSH master is alive when its control socket accepts a connection. */
    private static boolean isSocketAlive(@NonNull File socket) {
        if (!socket.exists()) return false;
        LocalSocket local = new LocalSocket();
        try {
            local.connect(new LocalSocketAddress(socket.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                local.close();
            } catch (IOException ignored) {}
        }
    }

    @NonNull
    private static File getFtpStateFile(@NonNull Server server) {
        return new File(getStateDir(), server.id + ".ftp");
    }

    private static boolean isFtpAlive(@NonNull Server server) {
        return isPidFileAlive(getFtpStateFile(server));
    }

    private static boolean isPidFileAlive(@NonNull File state) {
        if (!state.isFile()) return false;
        try (BufferedReader reader = new BufferedReader(new FileReader(state))) {
            String line = reader.readLine();
            int pid = line == null ? -1 : Integer.parseInt(line.trim());
            if (pid > 0 && new File("/proc/" + pid).exists()) return true;
        } catch (Exception ignored) {}
        //noinspection ResultOfMethodCallIgnored
        state.delete(); // stale
        return false;
    }

    /** Returns a brief connection status tag (e.g. "CLI SSH · PID 1234", "SFTP-only", or active key). */
    @Nullable
    public static String getActiveConnectionNote(@NonNull Server server) {
        StringBuilder sb = new StringBuilder();
        RemoteServerManager inst = sInstance;
        if (inst != null) {
            String cliNote = inst.mExternalConnectionNotes.get(server.id);
            if (cliNote != null && !cliNote.isEmpty()) {
                sb.append(cliNote);
            }
        }
        File meta = getRemoteMetaFile(server);
        if (meta.isFile()) {
            String mode = null;
            String key = null;
            try (BufferedReader reader = new BufferedReader(new FileReader(meta))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.startsWith("MODE=")) mode = line.substring(5).trim();
                    else if (line.startsWith("KEY=")) key = line.substring(4).trim();
                }
            } catch (Exception ignored) {}
            if (sb.length() == 0) {
                if ("direct-sftp".equals(mode)) sb.append("Direct SFTP");
                else if ("direct-ssh".equals(mode)) sb.append("Direct SSH");
                else if ("mux".equals(mode)) sb.append("Multiplexed");
            }
            if (key != null && !key.isEmpty()) {
                String home = TermuxConstants.TERMUX_HOME_DIR_PATH + "/";
                String shortKey = key.startsWith(home) ? "~/" + key.substring(home.length()) : key;
                int maskLen = (key.contains(".srv_key_") || key.contains(".vault_srv_key_"))
                    ? 16
                    : Math.min(shortKey.length(), 28);
                if (sb.length() > 0) sb.append(" \u00b7 ");
                sb.append("Key: ").append(RemoteServerSecurityStore.maskAsterisks(maskLen));
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Local SSH key & ~/.ssh/config discovery                                                  */
    /* ---------------------------------------------------------------------------------------- */

    /**
     * Scans {@code ~/.ssh} for valid OpenSSH/PEM private keys (excluding {@code .pub}, {@code known_hosts},
     * {@code config}, etc.), ordered with modern standard keys first. Returns {@code ~/.ssh/<name>} paths.
     */
    @NonNull
    public static List<String> discoverLocalSshKeys() {
        File sshDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".ssh");
        if (!sshDir.isDirectory()) return Collections.emptyList();
        File[] files = sshDir.listFiles();
        if (files == null || files.length == 0) return Collections.emptyList();

        Set<String> found = new LinkedHashSet<>();
        for (String pref : PREFERRED_KEY_NAMES) {
            File f = new File(sshDir, pref);
            if (isPrivateKeyFile(f)) found.add("~/.ssh/" + pref);
        }

        List<String> extras = new ArrayList<>();
        for (File f : files) {
            String name = f.getName();
            if (PREFERRED_KEY_NAMES.contains(name)) continue;
            if (isPrivateKeyFile(f)) extras.add("~/.ssh/" + name);
        }
        Collections.sort(extras);
        found.addAll(extras);
        return new ArrayList<>(found);
    }

    private static boolean isPrivateKeyFile(@NonNull File file) {
        if (!file.isFile() || !file.canRead() || file.length() == 0 || file.length() > 65536) return false;
        String name = file.getName();
        if (name.endsWith(".pub") || name.endsWith(".bak") || name.endsWith(".old")
            || name.endsWith(".tmp") || name.endsWith(".ppk")
            || name.equals("known_hosts") || name.startsWith("known_hosts.")
            || name.equals("config") || name.startsWith("config.")
            || name.equals("authorized_keys") || name.startsWith("authorized_keys.")
            || name.startsWith("ctl_") || name.startsWith("c_")) {
            return false;
        }
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String firstLine = reader.readLine();
            return firstLine != null && firstLine.contains("PRIVATE KEY");
        } catch (Exception e) {
            return false;
        }
    }

    /** Parses non-wildcard {@code Host} entries from {@code ~/.ssh/config} for 1-tap quick fill. */
    @NonNull
    public static List<SshConfigEntry> discoverSshConfigHosts() {
        File config = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".ssh/config");
        if (!config.isFile() || !config.canRead()) return Collections.emptyList();

        List<SshConfigEntry> entries = new ArrayList<>();
        List<String> currentAliases = new ArrayList<>();
        String hostName = null;
        int port = 22;
        String user = "";
        String identity = "";
        String jumpHost = "";

        try (BufferedReader reader = new BufferedReader(new FileReader(config))) {
            String raw;
            while ((raw = reader.readLine()) != null) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int sep = findDirectiveSeparator(line);
                if (sep <= 0) continue;
                String keyword = line.substring(0, sep).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(sep + 1).trim();
                if (value.startsWith("=")) value = value.substring(1).trim();
                value = stripQuotes(value);
                if (value.isEmpty()) continue;

                if ("host".equals(keyword)) {
                    flushSshConfigEntries(entries, currentAliases, hostName, port, user, identity, jumpHost);
                    currentAliases.clear();
                    hostName = null;
                    port = 22;
                    user = "";
                    identity = "";
                    jumpHost = "";
                    for (String token : value.split("\\s+")) {
                        if (!token.isEmpty() && !token.contains("*") && !token.contains("?") && !token.startsWith("!")) {
                            currentAliases.add(token);
                        }
                    }
                } else if ("match".equals(keyword)) {
                    flushSshConfigEntries(entries, currentAliases, hostName, port, user, identity, jumpHost);
                    currentAliases.clear();
                } else if (!currentAliases.isEmpty()) {
                    switch (keyword) {
                        case "hostname":
                            if (hostName == null) hostName = value;
                            break;
                        case "port":
                            try {
                                int p = Integer.parseInt(value);
                                if (isValidPort(p)) port = p;
                            } catch (NumberFormatException ignored) {}
                            break;
                        case "user":
                            if (user.isEmpty()) user = value;
                            break;
                        case "identityfile":
                            if (identity.isEmpty()) identity = normalizeKeyPath(value);
                            break;
                        case "proxyjump":
                            if (jumpHost.isEmpty() && isValidJumpHost(value)) jumpHost = value;
                            break;
                        default:
                            break;
                    }
                }
            }
            flushSshConfigEntries(entries, currentAliases, hostName, port, user, identity, jumpHost);
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to read ~/.ssh/config", e);
        }
        return entries;
    }

    private static void flushSshConfigEntries(@NonNull List<SshConfigEntry> out,
                                              @NonNull List<String> aliases,
                                              @Nullable String hostName, int port,
                                              @NonNull String user, @NonNull String keyPath,
                                              @NonNull String jumpHost) {
        for (String alias : aliases) {
            String resolvedHost = hostName != null && !hostName.isEmpty() ? hostName : alias;
            if (isValidHost(resolvedHost)) {
                out.add(new SshConfigEntry(alias, resolvedHost, port, user, keyPath, jumpHost));
            }
        }
    }

    private static int findDirectiveSeparator(@NonNull String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == ' ' || c == '\t' || c == '=') return i;
        }
        return -1;
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Universal parser for ssh / sftp / sshpass / autossh / mosh commands, argv, and URIs      */
    /* ---------------------------------------------------------------------------------------- */

    /**
     * Parses any OpenSSH / SFTP / FTP / sshpass / autossh / mosh command or endpoint pasted into the
     * Host field, such as:
     * <ul>
     *   <li>{@code sftp -i ~/.ssh/id_ed25519 -o Port=22022 jeethnx@192.168.0.15}</li>
     *   <li>{@code ssh -p 22022 -i ~/.ssh/id_ed25519 -J jump@bastion -L 8080:127.0.0.1:8080 jeethnx@192.168.0.15}</li>
     *   <li>{@code sshpass -p mypass ssh -p 2222 user@host}</li>
     *   <li>{@code sftp://jeethnx@192.168.0.15:22022} / {@code ftp://user@192.168.0.15:21}</li>
     *   <li>{@code jeethnx@192.168.0.15:22022} / {@code 192.168.0.15:22022}</li>
     * </ul>
     * Returns {@code null} if {@code raw} is just a plain hostname/IP with nothing extra to unpack.
     */
    @Nullable
    public static ParsedConnection parseCommandOrTarget(@Nullable String raw) {
        String input = sanitizeFieldInput(raw);
        if (input.isEmpty()) return null;

        // 1. URI form: sftp://..., ssh://..., ftp://...
        if (input.contains("://") && !input.contains(" ")) {
            try {
                URI uri = new URI(input);
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (scheme.equals("sftp") || scheme.equals("ssh") || scheme.equals("ftp")) {
                    ParsedConnection parsed = new ParsedConnection();
                    parsed.protocol = scheme.equals("ftp") ? PROTOCOL_FTP : PROTOCOL_SFTP;
                    parsed.preferSftpFiles = scheme.equals("sftp");
                    if (uri.getHost() != null) parsed.host = stripBrackets(uri.getHost());
                    if (uri.getPort() > 0 && isValidPort(uri.getPort())) parsed.port = uri.getPort();
                    if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) {
                        String u = uri.getUserInfo();
                        int colon = u.indexOf(':');
                        parsed.user = colon >= 0 ? u.substring(0, colon) : u;
                        if (colon >= 0 && colon + 1 < u.length()) {
                            parsed.password = u.substring(colon + 1);
                        }
                    }
                    return parsed.host != null ? parsed : null;
                }
            } catch (Exception ignored) {}
        }

        // 2. Full shell command: starts with ssh / sftp / sshpass / autossh / mosh / lftp / ftp OR multiple tokens
        List<String> tokens = tokenizeShellArgs(input);
        if (tokens.isEmpty()) return null;

        String firstBase = basenameLower(tokens.get(0));
        boolean isCommand = firstBase.equals("ssh") || firstBase.equals("sftp")
            || firstBase.equals("sshpass") || firstBase.equals("autossh")
            || firstBase.equals("mosh") || firstBase.equals("mosh-client")
            || firstBase.equals("ftp") || firstBase.equals("lftp")
            || tokens.size() > 1;

        if (isCommand) {
            return parseSshArgv(tokens, null);
        }

        // 3. Single token with user@host, user@host:port, [ipv6]:port, or host:port
        if (input.contains("@") || hasExplicitHostPort(input)) {
            ParsedConnection parsed = new ParsedConnection();
            parseUserHostPort(input, parsed);
            return parsed.host != null ? parsed : null;
        }
        return null;
    }

    /**
     * Parses a tokenized SSH / SFTP / sshpass / autossh / mosh command line (or {@code /proc/<pid>/cmdline})
     * into a structured {@link ParsedConnection}, optionally resolving {@code ~/.ssh/config} aliases.
     * Returns {@code null} for non-interactive helper invocations ({@code ssh -G}, {@code ssh -O}, {@code ssh -V},
     * or managed {@code ~/.termux/remote/c_*} control sockets).
     */
    @Nullable
    public static ParsedConnection parseSshArgv(@NonNull List<String> rawTokens,
                                                @Nullable List<SshConfigEntry> sshConfigs) {
        if (rawTokens.isEmpty()) return null;
        ParsedConnection parsed = new ParsedConnection();
        int idx = 0;

        String firstBase = basenameLower(rawTokens.get(0));
        // Unwrap sshpass wrapper (e.g. sshpass -p secret ssh -p 2222 user@host)
        if ("sshpass".equals(firstBase)) {
            idx = 1;
            while (idx < rawTokens.size()) {
                String t = rawTokens.get(idx);
                if (t.equals("-p") && idx + 1 < rawTokens.size()) {
                    parsed.password = rawTokens.get(idx + 1);
                    idx += 2;
                } else if (t.startsWith("-p") && t.length() > 2) {
                    parsed.password = t.substring(2);
                    idx++;
                } else if ((t.equals("-f") || t.equals("-d") || t.equals("-P")) && idx + 1 < rawTokens.size()) {
                    idx += 2;
                } else if (t.startsWith("-")) {
                    idx++;
                } else {
                    break;
                }
            }
            if (idx >= rawTokens.size()) return null;
            firstBase = basenameLower(rawTokens.get(idx));
        }

        // Unwrap autossh wrapper (e.g. autossh -M 0 -p 2222 user@host)
        if ("autossh".equals(firstBase)) {
            parsed.protocol = PROTOCOL_SFTP;
            idx++;
            if (idx < rawTokens.size() && rawTokens.get(idx).equals("-M") && idx + 1 < rawTokens.size()) {
                idx += 2;
            }
        } else if ("sftp".equals(firstBase)) {
            parsed.protocol = PROTOCOL_SFTP;
            parsed.preferSftpFiles = true;
            idx++;
        } else if ("ssh".equals(firstBase)) {
            parsed.protocol = PROTOCOL_SFTP;
            parsed.preferSftpFiles = false;
            idx++;
        } else if ("mosh".equals(firstBase)) {
            parsed.protocol = PROTOCOL_SFTP;
            idx++;
        } else if ("mosh-client".equals(firstBase)) {
            // mosh-client connects directly via UDP without SSH flags; ignore if no target
            return null;
        } else if ("ftp".equals(firstBase) || "lftp".equals(firstBase)) {
            parsed.protocol = PROTOCOL_FTP;
            idx++;
        }

        List<String> extraOpts = new ArrayList<>();
        String targetToken = null;
        boolean afterDoubleDash = false;

        for (int i = idx; i < rawTokens.size(); i++) {
            String tok = rawTokens.get(i);
            if (tok.isEmpty()) continue;

            if (!afterDoubleDash && tok.equals("--")) {
                afterDoubleDash = true;
                continue;
            }

            if (!afterDoubleDash && tok.startsWith("-") && tok.length() > 1 && targetToken == null) {
                // Skip non-session OpenSSH helper queries and internal ProxyJump (-W) stdio forwarders
                if (tok.equals("-G") || tok.equals("-V") || tok.equals("-?") || tok.equals("-h")
                    || tok.equals("--help") || tok.equals("--version") || tok.equals("-Q")
                    || tok.equals("-O") || tok.startsWith("-W")) {
                    return null;
                }

                // mosh --ssh="ssh -p 2222 -i ~/.ssh/key"
                if (tok.startsWith("--ssh=")) {
                    ParsedConnection inner = parseCommandOrTarget(stripQuotes(tok.substring(6)));
                    if (inner != null) {
                        if (inner.port > 0) parsed.port = inner.port;
                        if (inner.keyPath != null) parsed.keyPath = inner.keyPath;
                        if (inner.user != null) parsed.user = inner.user;
                        if (inner.jumpHost != null) parsed.jumpHost = inner.jumpHost;
                    }
                    continue;
                }
                if (tok.startsWith("--")) {
                    if ((tok.equals("--ssh") || tok.equals("--port")) && i + 1 < rawTokens.size()) i++;
                    continue;
                }

                // Exact single-letter options taking a separate or attached argument
                if ((tok.equals("-p") || tok.equals("-P")) && i + 1 < rawTokens.size()) {
                    parsed.port = parsePortSafe(rawTokens.get(++i), parsed.port);
                } else if ((tok.startsWith("-p") || tok.startsWith("-P")) && tok.length() > 2 && tok.substring(2).matches("\\d+")) {
                    parsed.port = parsePortSafe(tok.substring(2), parsed.port);
                } else if (tok.equals("-i") && i + 1 < rawTokens.size()) {
                    parsed.keyPath = normalizeKeyPath(rawTokens.get(++i));
                } else if (tok.startsWith("-i=") && tok.length() > 3) {
                    parsed.keyPath = normalizeKeyPath(tok.substring(3));
                } else if (tok.startsWith("-i") && tok.length() > 2) {
                    parsed.keyPath = normalizeKeyPath(tok.substring(2));
                } else if (tok.equals("-l") && i + 1 < rawTokens.size()) {
                    parsed.user = rawTokens.get(++i);
                } else if (tok.startsWith("-l") && tok.length() > 2) {
                    parsed.user = tok.substring(2);
                } else if (tok.equals("-J") && i + 1 < rawTokens.size()) {
                    parsed.jumpHost = sanitizeFieldInput(rawTokens.get(++i));
                } else if (tok.startsWith("-J") && tok.length() > 2) {
                    parsed.jumpHost = sanitizeFieldInput(tok.substring(2));
                } else if (tok.equals("-o") && i + 1 < rawTokens.size()) {
                    String optVal = rawTokens.get(++i);
                    if (!applySshOption(parsed, optVal)) {
                        String low = optVal.toLowerCase(Locale.ROOT);
                        if (!low.startsWith("controlpath=") && !low.startsWith("controlmaster=")
                            && !low.startsWith("batchmode=") && !low.startsWith("identitiesonly=")
                            && !low.startsWith("stricthostkeychecking=") && !low.startsWith("connecttimeout=")
                            && !low.startsWith("serveralive")) {
                            extraOpts.add("-o");
                            extraOpts.add(optVal);
                        }
                    }
                } else if (tok.startsWith("-o") && tok.length() > 2) {
                    String optVal = tok.substring(2);
                    if (!applySshOption(parsed, optVal)) {
                        String low = optVal.toLowerCase(Locale.ROOT);
                        if (!low.startsWith("controlpath=") && !low.startsWith("controlmaster=")
                            && !low.startsWith("batchmode=")) {
                            extraOpts.add("-o");
                            extraOpts.add(optVal);
                        }
                    }
                } else if (tok.equals("-L") && i + 1 < rawTokens.size()) {
                    String fwd = rawTokens.get(++i);
                    applyLocalForward(parsed, fwd);
                } else if (tok.startsWith("-L") && tok.length() > 2) {
                    applyLocalForward(parsed, tok.substring(2));
                } else if (tok.equals("-S") && i + 1 < rawTokens.size()) {
                    String ctlPath = rawTokens.get(++i);
                    if (ctlPath.contains("/.termux/remote/c_")) {
                        return null; // Already managed by RemoteServerManager
                    }
                } else if (tok.startsWith("-S") && tok.length() > 2) {
                    if (tok.contains("/.termux/remote/c_")) return null;
                } else if ((tok.equals("-D") || tok.equals("-R")) && i + 1 < rawTokens.size()) {
                    extraOpts.add(tok);
                    extraOpts.add(rawTokens.get(++i));
                } else if ((tok.startsWith("-D") || tok.startsWith("-R")) && tok.length() > 2) {
                    extraOpts.add(tok);
                } else if (tok.equals("-4") || tok.equals("-6") || tok.equals("-A") || tok.equals("-C")
                    || tok.equals("-X") || tok.equals("-Y")) {
                    extraOpts.add(tok);
                } else if (tok.equals("-B") || tok.equals("-b") || tok.equals("-c") || tok.equals("-E")
                    || tok.equals("-e") || tok.equals("-F") || tok.equals("-I") || tok.equals("-m")
                    || tok.equals("-w") || (parsed.preferSftpFiles && tok.equals("-s"))) {
                    if (i + 1 < rawTokens.size()) i++; // consume flag's argument so it's never mistaken for host
                } else {
                    // Bundled short flags (e.g. -fN, -4At, -vC, -p2222 already handled)
                    if (tok.indexOf('G') > 0 || tok.indexOf('V') > 0 || tok.indexOf('O') > 0) {
                        return null;
                    }
                    if (tok.indexOf('4') > 0) extraOpts.add("-4");
                    if (tok.indexOf('6') > 0) extraOpts.add("-6");
                    if (tok.indexOf('A') > 0) extraOpts.add("-A");
                    if (tok.indexOf('C') > 0) extraOpts.add("-C");
                    if (tok.indexOf('X') > 0) extraOpts.add("-X");
                    if (tok.indexOf('Y') > 0) extraOpts.add("-Y");
                }
            } else if (targetToken == null) {
                targetToken = tok;
            }
        }

        if (targetToken != null) {
            parseUserHostPort(targetToken, parsed);
        }

        // Resolve ~/.ssh/config alias if present
        if (parsed.host != null && sshConfigs != null && !sshConfigs.isEmpty()) {
            for (SshConfigEntry cfg : sshConfigs) {
                if (cfg.alias.equalsIgnoreCase(parsed.host)) {
                    parsed.aliasName = cfg.alias;
                    parsed.host = cfg.host;
                    if (parsed.port <= 0) parsed.port = cfg.port;
                    if ((parsed.user == null || parsed.user.isEmpty()) && !cfg.user.isEmpty()) {
                        parsed.user = cfg.user;
                    }
                    if ((parsed.keyPath == null || parsed.keyPath.isEmpty()) && !cfg.keyPath.isEmpty()) {
                        parsed.keyPath = cfg.keyPath;
                    }
                    if ((parsed.jumpHost == null || parsed.jumpHost.isEmpty()) && !cfg.jumpHost.isEmpty()) {
                        parsed.jumpHost = cfg.jumpHost;
                    }
                    break;
                }
            }
        }

        if (!extraOpts.isEmpty()) {
            StringBuilder eo = new StringBuilder();
            for (String item : extraOpts) {
                if (eo.length() > 0) eo.append(' ');
                eo.append(item);
            }
            String formatted = eo.toString().trim();
            if (isValidExtraOptions(formatted)) {
                parsed.extraOptions = formatted;
            }
        }

        if (parsed.host != null || parsed.user != null || parsed.port > 0 || parsed.keyPath != null) {
            return parsed;
        }
        return null;
    }

    @NonNull
    private static String basenameLower(@NonNull String path) {
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        return base.toLowerCase(Locale.ROOT);
    }

    /** Returns {@code true} if the option was consumed into a first-class field. */
    private static boolean applySshOption(@NonNull ParsedConnection parsed, @NonNull String opt) {
        int eq = opt.indexOf('=');
        if (eq <= 0) return false;
        String k = opt.substring(0, eq).trim().toLowerCase(Locale.ROOT);
        String v = stripQuotes(opt.substring(eq + 1).trim());
        switch (k) {
            case "port":
                parsed.port = parsePortSafe(v, parsed.port);
                return true;
            case "user":
                if (!v.isEmpty()) parsed.user = v;
                return true;
            case "identityfile":
                if (!v.isEmpty()) parsed.keyPath = normalizeKeyPath(v);
                return true;
            case "hostname":
                if (!v.isEmpty()) parsed.host = stripBrackets(v);
                return true;
            case "proxyjump":
                if (!v.isEmpty()) parsed.jumpHost = v;
                return true;
            default:
                return false;
        }
    }

    private static void applyLocalForward(@NonNull ParsedConnection parsed, @NonNull String spec) {
        // Formats: localPort:remoteHost:remotePort or bindAddr:localPort:remoteHost:remotePort
        String[] parts = spec.split(":");
        if (parts.length == 3) {
            int remotePort = parsePortSafe(parts[2], -1);
            if (remotePort > 0) parsed.uiSpec = parts[1] + ":" + remotePort;
        } else if (parts.length == 4) {
            int remotePort = parsePortSafe(parts[3], -1);
            if (remotePort > 0) parsed.uiSpec = parts[2] + ":" + remotePort;
        }
    }

    private static void parseUserHostPort(@NonNull String token, @NonNull ParsedConnection parsed) {
        String s = stripQuotes(token.trim());
        if (s.contains("://")) {
            ParsedConnection uriParsed = parseCommandOrTarget(s);
            if (uriParsed != null) {
                if (parsed.protocol == null) parsed.protocol = uriParsed.protocol;
                if (parsed.host == null) parsed.host = uriParsed.host;
                if (parsed.port <= 0) parsed.port = uriParsed.port;
                if (parsed.user == null) parsed.user = uriParsed.user;
                return;
            }
        }
        int at = s.lastIndexOf('@');
        if (at > 0) {
            if (parsed.user == null) parsed.user = s.substring(0, at);
            s = s.substring(at + 1);
        }
        // Handle [ipv6]:port or [ipv6]
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close > 1) {
                parsed.host = s.substring(1, close);
                if (close + 2 <= s.length() && s.charAt(close + 1) == ':') {
                    parsed.port = parsePortSafe(s.substring(close + 2), parsed.port);
                }
                return;
            }
        }
        // Handle host:port (only when there is a single colon, so bare IPv6 isn't split)
        int firstColon = s.indexOf(':');
        int lastColon = s.lastIndexOf(':');
        if (firstColon > 0 && firstColon == lastColon) {
            String maybePort = s.substring(firstColon + 1);
            if (maybePort.matches("\\d{1,5}")) {
                parsed.host = s.substring(0, firstColon);
                parsed.port = parsePortSafe(maybePort, parsed.port);
                return;
            }
        }
        parsed.host = stripBrackets(s);
    }

    private static boolean hasExplicitHostPort(@NonNull String s) {
        if (s.startsWith("[") && s.contains("]:")) return true;
        int first = s.indexOf(':');
        int last = s.lastIndexOf(':');
        return first > 0 && first == last && s.substring(first + 1).matches("\\d{1,5}");
    }

    private static int parsePortSafe(@NonNull String raw, int fallback) {
        try {
            int p = Integer.parseInt(raw.trim());
            return isValidPort(p) ? p : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @NonNull
    private static List<String> tokenizeShellArgs(@NonNull String input) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else if (c == '\\' && quote == '"' && i + 1 < input.length()) {
                    cur.append(input.charAt(++i));
                } else {
                    cur.append(c);
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /**
     * Strips invisible Unicode format characters (such as U+2060 Word Joiner, U+200B ZWSP, U+FEFF BOM,
     * soft hyphens, and BiDi marks) that Android keyboards and clipboards often insert during paste,
     * normalizes non-breaking spaces to regular spaces, and trims surrounding whitespace.
     */
    @NonNull
    public static String sanitizeFieldInput(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            int type = Character.getType(c);
            if (type == Character.FORMAT) continue;
            if (c == '\u00A0' || c == '\u2007' || c == '\u202F') {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    @NonNull
    private static String stripQuotes(@NonNull String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"')
                || (first == '\'' && last == '\'')
                || (first == '\u201C' && last == '\u201D')
                || (first == '\u2018' && last == '\u2019')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    @NonNull
    public static String stripBrackets(@NonNull String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    @NonNull
    public static String normalizeKeyPath(@Nullable String path) {
        String p = stripQuotes(sanitizeFieldInput(path));
        if (p.isEmpty()) return "";
        if (p.startsWith("-i ") || p.startsWith("-i=")) {
            p = stripQuotes(p.substring(3).trim());
        }
        if (p.startsWith("file://")) {
            p = p.substring(7);
        }
        p = p.replace('\\', '/')
            .replace('˜', '~')
            .replace('～', '~')
            .replace('∼', '~');
        if (p.startsWith("$HOME/")) p = "~/" + p.substring(6);
        else if (p.startsWith("${HOME}/")) p = "~/" + p.substring(8);
        else if (p.startsWith("$PREFIX/")) p = TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/" + p.substring(8);
        else if (p.startsWith("${PREFIX}/")) p = TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/" + p.substring(10);
        return p;
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Persistence (profiles in prefs; passwords & encryption key paths encrypted natively)     */
    /* ---------------------------------------------------------------------------------------- */

    private SharedPreferences prefs() {
        return StudioPrefsManager.getSharedPreferences(mContext);
    }

    @NonNull
    public synchronized List<Server> getServers() {
        List<Server> result = new ArrayList<>();
        String json = prefs().getString(KEY_SERVERS, null);
        if (json == null) return result;
        boolean migratedPlaintextKey = false;
        try {
            JSONArray array = new JSONArray(json);
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                Server s = new Server(o.getString("id"));
                s.name = o.optString("name", "");
                s.protocol = o.optString("protocol", PROTOCOL_SFTP);
                s.host = o.optString("host", "");
                s.port = o.optInt("port", 22);
                s.user = o.optString("user", "");
                String legacyPlainKey = o.optString("keyPath", "");
                // Migrate any legacy plaintext keyPath into encrypted native Server store & scrub prefs.
                if (!legacyPlainKey.isEmpty()) {
                    if (!legacyPlainKey.startsWith("vault:")) {
                        RemoteServerSecurityStore.ServerCredentials existingCreds =
                            RemoteServerSecurityStore.loadCredentials(mContext, s.id);
                        if (!existingCreds.hasAnyKey()) {
                            RemoteServerSecurityStore.saveCredentials(mContext, s.id,
                                new RemoteServerSecurityStore.ServerCredentials(
                                    existingCreds.password, normalizeKeyPath(legacyPlainKey), ""));
                        }
                    }
                    migratedPlaintextKey = true;
                }
                s.keyPath = ""; // Never keep plaintext saved key path in profile JSON
                s.authMode = normalizeAuthMode(o.optString("authMode", AUTH_AUTO));
                String rawJump = sanitizeFieldInput(o.optString("jumpHost", ""));
                s.jumpHost = isValidJumpHost(rawJump) ? rawJump : "";
                String rawExtra = sanitizeFieldInput(o.optString("extraOptions", ""));
                s.extraOptions = isValidExtraOptions(rawExtra) ? rawExtra : "";
                s.uiSpec = o.optString("ui", "");
                s.localPort = o.optInt("localPort", 0);
                boolean userOk = s.isSftp() ? isValidOptionalUser(s.user) : isValidUser(s.user);
                if (isValidHost(s.host) && userOk && isValidPort(s.port)) result.add(s);
            }
            if (migratedPlaintextKey) {
                writeServers(result);
            }
        } catch (JSONException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Corrupt server list", e);
        }
        return result;
    }

    @Nullable
    public Server getServer(@NonNull String id) {
        for (Server s : getServers()) if (s.id.equals(id)) return s;
        return null;
    }

    /** Insert or update server profile (matching by id, or by protocol + host + port + user). */
    @NonNull
    public synchronized Server saveServer(@NonNull Server server) {
        List<Server> servers = getServers();
        boolean replaced = false;
        Server saved = server;
        for (int i = 0; i < servers.size(); i++) {
            Server existing = servers.get(i);
            if (existing.id.equals(server.id) || (existing.protocol.equals(server.protocol)
                && existing.host.equalsIgnoreCase(server.host) && existing.port == server.port
                && existing.user.equals(server.user))) {
                Server merged = existing.id.equals(server.id) ? server : copyWithId(server, existing.id);
                merged.keyPath = "";
                servers.set(i, merged);
                saved = merged;
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            saved.keyPath = "";
            servers.add(saved);
        }
        writeServers(servers);
        return saved;
    }

    /**
     * Saves a server profile and encrypts its password and encryption key (path or raw key)
     * natively in {@link RemoteServerSecurityStore} (never in the Secret Vault or plaintext prefs).
     * When {@code keepSavedPassword} or {@code keepSavedKey} is {@code true}, existing encrypted
     * values are preserved automatically without ever being revealed to the UI.
     */
    @NonNull
    public synchronized Server saveServerWithNativeSecurity(@NonNull Server server,
                                                            @Nullable String newPassword,
                                                            boolean keepSavedPassword,
                                                            @Nullable String newKeyInput,
                                                            boolean keepSavedKey) {
        Server saved = saveServer(server);
        RemoteServerSecurityStore.ServerCredentials prev =
            RemoteServerSecurityStore.loadCredentials(mContext, saved.id);

        String finalPassword = keepSavedPassword
            ? prev.password
            : (newPassword == null ? "" : newPassword);

        String finalKeyPath = "";
        String finalInlineKey = "";
        if (saved.isSftp()) {
            if (keepSavedKey) {
                finalKeyPath = prev.keyPath;
                finalInlineKey = prev.inlineKey;
            } else if (newKeyInput != null && !newKeyInput.trim().isEmpty()) {
                String trimmed = newKeyInput.trim();
                if (RemoteServerSecurityStore.isKeyPathInput(trimmed)) {
                    finalKeyPath = normalizeKeyPath(trimmed);
                } else {
                    finalInlineKey = trimmed;
                }
            }
        }

        boolean keyChanged = !prev.keyPath.equals(finalKeyPath) || !prev.inlineKey.equals(finalInlineKey);
        RemoteServerSecurityStore.saveCredentials(
            mContext,
            saved.id,
            new RemoteServerSecurityStore.ServerCredentials(finalPassword, finalKeyPath, finalInlineKey)
        );

        if (finalPassword.isEmpty()) {
            mPasswords.remove(saved.id);
        } else {
            mPasswords.put(saved.id, finalPassword);
        }
        if (keyChanged) {
            //noinspection ResultOfMethodCallIgnored
            getRemoteMetaFile(saved).delete();
        }
        return saved;
    }

    public synchronized void forgetServer(@NonNull String id) {
        List<Server> servers = getServers();
        Server removed = null;
        for (int i = 0; i < servers.size(); i++) {
            if (servers.get(i).id.equals(id)) {
                removed = servers.remove(i);
                break;
            }
        }
        if (removed != null && removed.isSftp()) {
            //noinspection ResultOfMethodCallIgnored
            getRemoteMetaFile(removed).delete();
        }
        RemoteServerSecurityStore.deleteCredentials(mContext, id);
        mPasswords.remove(id);
        writeServers(servers);
        refreshNow();
    }

    private static Server copyWithId(@NonNull Server s, @NonNull String id) {
        Server c = new Server(id);
        c.name = s.name;
        c.protocol = s.protocol;
        c.host = s.host;
        c.port = s.port;
        c.user = s.user;
        c.keyPath = "";
        c.authMode = s.getEffectiveAuthMode();
        c.jumpHost = s.jumpHost == null ? "" : s.jumpHost;
        c.extraOptions = s.extraOptions == null ? "" : s.extraOptions;
        c.uiSpec = s.uiSpec;
        c.localPort = s.localPort;
        return c;
    }

    private void writeServers(@NonNull List<Server> servers) {
        try {
            JSONArray array = new JSONArray();
            for (Server s : servers) {
                JSONObject o = new JSONObject();
                o.put("id", s.id);
                o.put("name", s.name);
                o.put("protocol", s.protocol);
                o.put("host", s.host);
                o.put("port", s.port);
                o.put("user", s.user);
                // Key path and password are never stored in plaintext preferences
                o.put("authMode", s.getEffectiveAuthMode());
                if (s.jumpHost != null && !s.jumpHost.isEmpty()) o.put("jumpHost", s.jumpHost);
                if (s.extraOptions != null && !s.extraOptions.isEmpty()) o.put("extraOptions", s.extraOptions);
                o.put("ui", s.uiSpec);
                o.put("localPort", s.localPort);
                array.put(o);
            }
            prefs().edit().putString(KEY_SERVERS, array.toString()).commit();
        } catch (JSONException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to save servers", e);
        }
    }

    @NonNull
    public static Server newServer() {
        String id = Long.toString(System.currentTimeMillis(), 36) + Integer.toString((int) (Math.random() * 1296), 36);
        return new Server(id);
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Validation (everything that reaches the connector script is strictly whitelisted)        */
    /* ---------------------------------------------------------------------------------------- */

    public static boolean isValidHost(@Nullable String host) {
        return host != null && !host.isEmpty() && host.length() <= 253 && host.matches("[A-Za-z0-9.:_-]+");
    }

    public static boolean isValidUser(@Nullable String user) {
        return user != null && !user.isEmpty() && user.length() <= 64 && user.matches("[A-Za-z0-9._@-]+");
    }

    public static boolean isValidOptionalUser(@Nullable String user) {
        return user == null || user.isEmpty() || isValidUser(user);
    }

    public static boolean isValidPort(int port) {
        return port >= 1 && port <= 65535;
    }

    public static boolean isValidKeyPath(@Nullable String path) {
        if (path == null || path.isEmpty()) return true;
        if (path.length() > 512 || path.startsWith("-")) return false;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c < 0x20 || c == 0x7F || Character.getType(c) == Character.FORMAT) return false;
            if (c == ';' || c == '|' || c == '&' || c == '`' || c == '<' || c == '>') return false;
        }
        return true;
    }

    @NonNull
    public static String normalizeAuthMode(@Nullable String mode) {
        if (mode == null) return AUTH_AUTO;
        String m = mode.trim().toLowerCase(Locale.ROOT);
        if (AUTH_KEY.equals(m) || AUTH_PASSWORD.equals(m) || AUTH_INTERACTIVE.equals(m)) {
            return m;
        }
        return AUTH_AUTO;
    }

    /** Validates an OpenSSH {@code -J} / {@code ProxyJump} target list (e.g. {@code user@bastion:2222,hop2}). */
    public static boolean isValidJumpHost(@Nullable String jump) {
        if (jump == null || jump.trim().isEmpty()) return true;
        String s = jump.trim();
        if (s.length() > 256 || s.startsWith("-")) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x21 || c == 0x7F || Character.getType(c) == Character.FORMAT) return false;
            if (c == ';' || c == '|' || c == '&' || c == '`' || c == '<' || c == '>'
                || c == '$' || c == '(' || c == ')' || c == '\'' || c == '"') return false;
        }
        return s.matches("[A-Za-z0-9._:@,\\[\\]-]+");
    }

    /** Validates optional extra SSH flags (blocks shell metacharacters so values stay safe in POSIX sh). */
    public static boolean isValidExtraOptions(@Nullable String opts) {
        if (opts == null || opts.trim().isEmpty()) return true;
        String s = opts.trim();
        if (s.length() > 512) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F || Character.getType(c) == Character.FORMAT) return false;
            if (c == ';' || c == '|' || c == '&' || c == '`' || c == '<' || c == '>'
                || c == '$' || c == '(' || c == ')') return false;
        }
        return true;
    }

    private static boolean isLoopback(@NonNull String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1") || h.equals("0.0.0.0");
    }

    /**
     * Parses "8080", "127.0.0.1:8080" or "http(s)://host[:port][/path]". Returns {@code null} for a blank
     * or invalid value (use {@link #isValidUiSpec} to tell them apart).
     */
    @Nullable
    public static UiTarget parseUiSpec(@Nullable String spec) {
        if (spec == null) return null;
        String s = spec.trim();
        if (s.isEmpty() || s.length() > 300) return null;
        try {
            if (s.matches("\\d{1,5}")) {
                int port = Integer.parseInt(s);
                return isValidPort(port) ? new UiTarget("http", "127.0.0.1", port, "") : null;
            }
            if (!s.contains("://")) s = "http://" + s;
            URI uri = new URI(s);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) return null;
            String host = uri.getHost();
            if (host == null || !host.matches("[A-Za-z0-9._-]+")) return null;
            int port = uri.getPort() != -1 ? uri.getPort() : (scheme.equals("https") ? 443 : 80);
            if (!isValidPort(port)) return null;
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
            return new UiTarget(scheme, host, port, path);
        } catch (Exception e) {
            return null;
        }
    }

    public static boolean isValidUiSpec(@Nullable String spec) {
        return spec == null || spec.trim().isEmpty() || parseUiSpec(spec) != null;
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Connect / sessions / disconnect                                                          */
    /* ---------------------------------------------------------------------------------------- */

    /** Connect (smart auto: SSH shell if supported, auto-falls back to SFTP on SFTP-only servers). */
    public boolean connect(@NonNull TermuxActivity activity, @NonNull Server server, @Nullable String password) {
        return connectInternal(activity, server, password, false);
    }

    /** Connect directly into an interactive SFTP file session via the smart OpenSSH cascade. */
    public boolean connectSftpFiles(@NonNull TermuxActivity activity, @NonNull Server server, @Nullable String password) {
        return connectInternal(activity, server, password, true);
    }

    /**
     * Connects to a saved server using its natively encrypted credentials from
     * {@link RemoteServerSecurityStore} (invoked immediately after Fingerprint authentication).
     */
    public boolean connectSavedWithNativeCredentials(@NonNull TermuxActivity activity,
                                                     @NonNull Server server,
                                                     boolean preferSftpFiles) {
        RemoteServerSecurityStore.ServerCredentials creds =
            RemoteServerSecurityStore.loadCredentials(mContext, server.id);
        String password = creds.hasPassword() ? creds.password : null;
        return connectInternal(activity, server, password, preferSftpFiles);
    }

    private boolean connectInternal(@NonNull TermuxActivity activity, @NonNull Server server,
                                    @Nullable String password, boolean preferSftpFiles) {
        server.host = stripBrackets(server.host == null ? "" : server.host.trim());
        server.authMode = server.getEffectiveAuthMode();
        server.jumpHost = sanitizeFieldInput(server.jumpHost);
        server.extraOptions = sanitizeFieldInput(server.extraOptions);
        boolean userValid = server.isSftp() ? isValidOptionalUser(server.user) : isValidUser(server.user);

        if (!isValidHost(server.host) || !userValid || !isValidPort(server.port)
            || !isValidUiSpec(server.uiSpec)
            || (server.isSftp() && (!isValidJumpHost(server.jumpHost) || !isValidExtraOptions(server.extraOptions)))) {
            Toast.makeText(activity, "Invalid server details", Toast.LENGTH_LONG).show();
            return false;
        }

        // SFTP + web interface: reserve the local end of the tunnel (unless a master already holds it).
        if (server.isSftp() && server.getUiTarget() != null && !isConnected(server.id)) {
            int local = server.localPort > 0 && isPortFree(server.localPort) ? server.localPort : findFreePort();
            if (local <= 0) {
                Toast.makeText(activity, "No free local port for the interface tunnel", Toast.LENGTH_LONG).show();
                return false;
            }
            server.localPort = local;
        } else if (server.getUiTarget() == null) {
            server.localPort = 0;
        }
        Server saved = saveServer(server);
        if (!saved.id.equals(server.id)) server.localPort = saved.localPort;

        RemoteServerSecurityStore.ServerCredentials stored =
            RemoteServerSecurityStore.loadCredentials(mContext, saved.id);
        String effectivePassword = (password != null && !password.isEmpty())
            ? password
            : (stored.hasPassword() ? stored.password : null);
        if (effectivePassword != null && !effectivePassword.isEmpty()) {
            mPasswords.put(saved.id, effectivePassword);
        }

        String action;
        String labelPrefix;
        if (saved.isSftp()) {
            action = preferSftpFiles ? "connect-sftp-files" : "connect-sftp";
            labelPrefix = preferSftpFiles ? "SFTP " : "SSH ";
        } else {
            action = "connect-ftp";
            labelPrefix = "FTP ";
        }

        TerminalSession session = runScriptInNewSession(activity, saved, action,
            labelPrefix + saved.getDisplayName(), effectivePassword);
        if (session == null) return false;
        mActiveSessions.put(saved.id, session);
        refreshSoon();
        return true;
    }

    /** SFTP/SSH: opens a new terminal shell session (reuses multiplex master, or smartly reconnects). */
    public void openShell(@NonNull TermuxActivity activity, @NonNull Server server) {
        if (!server.isSftp()) return;
        String password = mPasswords.get(server.id);
        if (password == null || password.isEmpty()) {
            RemoteServerSecurityStore.ServerCredentials creds =
                RemoteServerSecurityStore.loadCredentials(mContext, server.id);
            if (creds.hasPassword()) password = creds.password;
        }
        TerminalSession session = runScriptInNewSession(activity, server, "shell-sftp",
            "SSH " + server.getDisplayName(), password);
        if (session != null) mActiveSessions.put(server.id, session);
        refreshSoon();
    }

    /** A new file session: {@code sftp} over the master (or smart direct SFTP), or an {@code lftp} session. */
    public void openFiles(@NonNull TermuxActivity activity, @NonNull Server server) {
        String password = mPasswords.get(server.id);
        if (password == null || password.isEmpty()) {
            RemoteServerSecurityStore.ServerCredentials creds =
                RemoteServerSecurityStore.loadCredentials(mContext, server.id);
            if (creds.hasPassword()) password = creds.password;
        }
        TerminalSession session = runScriptInNewSession(activity, server,
            server.isSftp() ? "files-sftp" : "files-ftp",
            (server.isSftp() ? "SFTP " : "FTP ") + server.getDisplayName(), password);
        if (session != null) mActiveSessions.put(server.id, session);
        refreshSoon();
    }

    public void disconnect(@NonNull Server server) {
        mPasswords.remove(server.id);
        final TerminalSession active = mActiveSessions.remove(server.id);
        final Set<Integer> externalPids = mExternalSshPids.remove(server.id);
        mExternalConnectionNotes.remove(server.id);
        mExecutor.execute(() -> {
            if (server.isSftp()) {
                exitMuxMaster(server, getControlSocket(server));
                exitMuxMaster(server, getLegacyControlSocket(server));
                terminateTrackedPid(getRemotePidFile(server), active);
                if (externalPids != null) {
                    for (Integer pid : externalPids) {
                        if (pid != null && pid > 0) {
                            try {
                                android.os.Process.sendSignal(pid, 15);
                            } catch (Throwable ignored) {}
                        }
                    }
                }
                //noinspection ResultOfMethodCallIgnored
                getRemoteMetaFile(server).delete();
            } else {
                terminateTrackedPid(getFtpStateFile(server), active);
            }
            pollOnce();
        });
    }

    private void terminateTrackedPid(@NonNull File state, @Nullable TerminalSession session) {
        int pid = readPid(state);
        if (session != null) {
            mMainHandler.post(() -> {
                if (session.isRunning()) session.finishIfRunning();
            });
        }
        if (pid > 0) {
            try {
                android.os.Process.sendSignal(pid, 15);
            } catch (Throwable ignored) {}
        }
        //noinspection ResultOfMethodCallIgnored
        state.delete();
    }

    private void refreshSoon() {
        // The master / state file appears a moment after the session starts: check a few times.
        for (long delay : new long[]{1200L, 3000L, 6000L, 12000L}) {
            mMainHandler.postDelayed(this::refreshNow, delay);
        }
    }

    private static int readPid(@NonNull File state) {
        if (!state.isFile()) return -1;
        try (BufferedReader reader = new BufferedReader(new FileReader(state))) {
            String line = reader.readLine();
            return line == null ? -1 : Integer.parseInt(line.trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private void exitMuxMaster(@NonNull Server server, @NonNull File socket) {
        if (!socket.exists()) return;
        try {
            File ssh = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "ssh");
            String target = (server.user == null || server.user.isEmpty())
                ? server.host : (server.user + "@" + server.host);
            ProcessBuilder pb = new ProcessBuilder(ssh.getAbsolutePath(), "-S", socket.getAbsolutePath(),
                "-p", String.valueOf(server.port), "-O", "exit", target);
            Map<String, String> env = pb.environment();
            env.clear();
            env.put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH);
            env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            env.put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            env.put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            env.put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_LIB_PREFIX_DIR_PATH);
            pb.redirectErrorStream(true);
            pb.directory(new File(TermuxConstants.TERMUX_HOME_DIR_PATH));
            final Process process = pb.start();
            Thread waiter = new Thread(() -> {
                try {
                    process.waitFor();
                } catch (InterruptedException ignored) {}
            }, "ssh-exit");
            waiter.start();
            waiter.join(6000L);
            if (waiter.isAlive()) process.destroy();
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to stop the SSH master", e);
        } finally {
            if (!isSocketAlive(socket)) {
                //noinspection ResultOfMethodCallIgnored
                socket.delete();
            }
        }
    }

    /**
     * Launches the connector script directly as the process of a dedicated {@link TerminalSession}.
     * Avoids stdin-typing races, works regardless of the user's default login shell (bash/zsh/fish),
     * and passes any password exclusively through the one-shot in-memory session environment.
     */
    @Nullable
    private TerminalSession runScriptInNewSession(@NonNull TermuxActivity activity, @NonNull Server server,
                                                  @NonNull String action, @NonNull String sessionName,
                                                  @Nullable String password) {
        File script = DistroLaunchScript.writeRemoteConnect(mContext);
        if (script == null) {
            Toast.makeText(activity, "Failed to prepare the connector script", Toast.LENGTH_LONG).show();
            return null;
        }
        TermuxTerminalSessionActivityClient client = activity.getTermuxTerminalSessionClient();
        TermuxService service = activity.getTermuxService();
        if (client == null || service == null) {
            Toast.makeText(activity, "Terminal service is not ready yet", Toast.LENGTH_SHORT).show();
            return null;
        }
        if (service.getTermuxSessionsSize() >= MAX_SESSIONS) {
            StudioDialogHelper.showThemedDialog(activity, StudioDialogHelper.newThemedBuilder(activity)
                .setTitle(R.string.title_max_terminals_reached)
                .setMessage(R.string.msg_max_terminals_reached)
                .setPositiveButton(android.R.string.ok, null));
            return null;
        }

        File statusFile = getStatusFile(server);
        if (statusFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            statusFile.delete();
        }

        File termuxSh = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "sh");
        String shExecutable = termuxSh.canExecute() ? termuxSh.getAbsolutePath() : "/system/bin/sh";
        String resolvedKeyArg = resolveExecutableKeyArg(activity, server);
        if (resolvedKeyArg == null) {
            return null;
        }
        String[] args = buildScriptArgs(script, action, server, resolvedKeyArg);

        Map<String, String> env = new HashMap<>();
        if (password != null && !password.isEmpty()) {
            env.put("STUDIO_REMOTE_PASS", password);
        }
        if (server.isSftp() && server.extraOptions != null && !server.extraOptions.trim().isEmpty()
            && isValidExtraOptions(server.extraOptions)) {
            env.put("STUDIO_REMOTE_EXTRA_OPTS", server.extraOptions.trim());
        }
        if (!env.isEmpty()) {
            StudioSessionEnvironment.queueNextSessionEnvironment(env);
        }

        TermuxSession termuxSession;
        try {
            termuxSession = service.createTermuxSession(shExecutable, args, null,
                TermuxConstants.TERMUX_HOME_DIR_PATH, false, sessionName);
        } finally {
            StudioSessionEnvironment.clearPendingEnvironment();
        }

        if (termuxSession == null) {
            Toast.makeText(activity, "Failed to start connection session", Toast.LENGTH_LONG).show();
            return null;
        }

        TerminalSession session = termuxSession.getTerminalSession();
        if (session != null && session.mHandle != null) {
            sManagedSessionHandles.add(session.mHandle);
        }
        client.setCurrentSession(session);
        NativeUpgradeController upgrades = activity.getNativeUpgradeController();
        if (upgrades != null) {
            upgrades.onTerminalSessionCreated(session, false);
            upgrades.showLoadingOverlay();
        }
        if (activity.getDrawer() != null) {
            activity.getDrawer().closeDrawers();
        }
        watchConnectionStatus(activity, session, statusFile, 0);
        return session;
    }

    private void watchConnectionStatus(@NonNull TermuxActivity activity,
                                       @NonNull TerminalSession session,
                                       @NonNull File statusFile,
                                       int attempt) {
        mMainHandler.postDelayed(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            NativeUpgradeController upgrades = activity.getNativeUpgradeController();
            String status = readFirstLine(statusFile);

            if (status != null) {
                if (status.startsWith("ERROR|")) {
                    String msg = status.substring(6).trim();
                    if (msg.isEmpty()) msg = "Connection failed.";
                    if (upgrades != null) upgrades.hideLoadingOverlay();
                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
                    StudioErrorLogManager.getInstance(mContext).pollNow();
                    refreshNow();
                    //noinspection ResultOfMethodCallIgnored
                    statusFile.delete();
                    return;
                }
                if ("READY".equals(status)) {
                    if (upgrades != null) upgrades.hideLoadingOverlay();
                    StudioErrorLogManager.getInstance(mContext).pollNow();
                    refreshNow();
                    //noinspection ResultOfMethodCallIgnored
                    statusFile.delete();
                    return;
                }
                if ("INTERACTIVE".equals(status)) {
                    if (upgrades != null) upgrades.hideLoadingOverlay();
                } else if ("CONNECTING".equals(status) && activity.getCurrentSession() == session
                    && session.isRunning() && upgrades != null && !upgrades.isLoadingOverlayShowing()) {
                    upgrades.showLoadingOverlay();
                }
            }

            if (!session.isRunning()) {
                // One last check in case ERROR| was flushed right as the process exited.
                String finalStatus = readFirstLine(statusFile);
                if (finalStatus != null && finalStatus.startsWith("ERROR|")) {
                    String msg = finalStatus.substring(6).trim();
                    if (!msg.isEmpty()) Toast.makeText(activity, msg, Toast.LENGTH_LONG).show();
                }
                if (upgrades != null) upgrades.hideLoadingOverlay();
                StudioErrorLogManager.getInstance(mContext).pollNow();
                refreshNow();
                //noinspection ResultOfMethodCallIgnored
                statusFile.delete();
                return;
            }

            if (attempt < 450) { // ~54s max watch window
                watchConnectionStatus(activity, session, statusFile, attempt + 1);
            } else if (upgrades != null) {
                upgrades.hideLoadingOverlay();
            }
        }, attempt == 0 ? 100L : 120L);
    }

    @Nullable
    private static String readFirstLine(@NonNull File file) {
        if (!file.isFile()) return null;
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line = reader.readLine();
            return line == null ? null : line.trim();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Resolves the SSH key argument for {@code remote_connect.sh} exclusively from the
     * Server module's native encrypted store ({@link RemoteServerSecurityStore}):
     * <ul>
     *   <li>Returns {@code "-"} when no key is saved for this server (password auth only,
     *       never spraying unrelated SSH keys).</li>
     *   <li>Returns the decrypted key file path if a path was saved for this server.</li>
     *   <li>Materializes a saved raw/pasted private key to a {@code 0600} ephemeral file
     *       {@code $TMPDIR/.srv_key_*} that {@code remote_connect.sh} deletes immediately.</li>
     * </ul>
     */
    @Nullable
    private String resolveExecutableKeyArg(@NonNull TermuxActivity activity, @NonNull Server server) {
        if (!server.isSftp()) return "-";
        RemoteServerSecurityStore.ServerCredentials creds =
            RemoteServerSecurityStore.loadCredentials(mContext, server.id);
        if (creds.hasKeyPath()) {
            return creds.keyPath;
        }
        if (creds.hasInlineKey()) {
            try {
                File tmp = StudioBridgeSupport.tmpDir();
                if (!tmp.isDirectory() && !tmp.mkdirs()) {
                    Toast.makeText(activity, "Failed to prepare temporary directory for server key", Toast.LENGTH_LONG).show();
                    return null;
                }
                File tmpKey = new File(tmp, ".srv_key_" + server.id + "_" + System.currentTimeMillis());
                String content = creds.inlineKey.endsWith("\n") ? creds.inlineKey : (creds.inlineKey + "\n");
                StudioBridgeSupport.writeFile(tmpKey, content.getBytes(StandardCharsets.UTF_8), 0600);
                return tmpKey.getAbsolutePath();
            } catch (Throwable t) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed materializing server inline key", t);
                Toast.makeText(activity, "Failed loading saved server key: " + t.getMessage(), Toast.LENGTH_LONG).show();
                return null;
            }
        }
        return "-";
    }

    @NonNull
    private static String[] buildScriptArgs(@NonNull File script, @NonNull String action,
                                            @NonNull Server s, @NonNull String resolvedKeyArg) {
        UiTarget ui = s.getUiTarget();
        boolean tunnel = s.isSftp() && ui != null && s.localPort > 0;
        boolean ftpUi = !s.isSftp() && ui != null;

        String userArg = (s.user == null || s.user.isEmpty()) ? "-" : s.user;
        String keyArg = (!s.isSftp() || resolvedKeyArg.isEmpty()) ? "-" : resolvedKeyArg;
        String lportArg = String.valueOf(tunnel ? s.localPort : 0);
        String uiHostArg = tunnel ? ui.host : "-";
        String uiPortArg = String.valueOf(tunnel ? ui.port : (ftpUi ? ui.port : 0));
        String authModeArg = s.isSftp() ? s.getEffectiveAuthMode() : AUTH_AUTO;
        String jumpArg = (s.isSftp() && s.jumpHost != null && !s.jumpHost.trim().isEmpty())
            ? s.jumpHost.trim() : "-";

        return new String[]{
            script.getAbsolutePath(),
            action,
            s.id,
            s.host,
            String.valueOf(s.port),
            userArg,
            keyArg,
            lportArg,
            uiHostArg,
            uiPortArg,
            authModeArg,
            jumpArg
        };
    }

    private static boolean isPortFree(int port) {
        try (ServerSocket socket = new ServerSocket(port, 0, InetAddress.getByName("127.0.0.1"))) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static int findFreePort() {
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        } catch (IOException e) {
            return 0;
        }
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Sandbox                                                                                  */
    /* ---------------------------------------------------------------------------------------- */

    /**
     * Opens the process-isolated sandbox on the connected servers that have a web interface.
     * @param preferredServerId the server to show first, or {@code null} for the first one.
     */
    public boolean openSandbox(@NonNull Activity activity, @Nullable String preferredServerId) {
        ArrayList<String> names = new ArrayList<>();
        ArrayList<String> urls = new ArrayList<>();
        int selected = 0;
        for (Server s : getConnected()) {
            String url = s.getUiUrl();
            if (url == null) continue;
            if (s.id.equals(preferredServerId)) selected = names.size();
            names.add(s.getDisplayName());
            urls.add(url);
        }
        if (urls.isEmpty()) {
            Toast.makeText(activity, "No connected server has a web interface configured", Toast.LENGTH_LONG).show();
            return false;
        }
        Intent intent = new Intent(activity, RemoteSandboxActivity.class);
        intent.putStringArrayListExtra(RemoteSandboxActivity.EXTRA_NAMES, names);
        intent.putStringArrayListExtra(RemoteSandboxActivity.EXTRA_URLS, urls);
        intent.putExtra(RemoteSandboxActivity.EXTRA_SELECTED, selected);
        activity.startActivity(intent);
        return true;
    }
}
