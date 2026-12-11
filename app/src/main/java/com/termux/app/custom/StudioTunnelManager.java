package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.logger.Logger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native Local TCP Port Forwarder &amp; Listening Port Discovery manager ({@code studio-tunnel}).
 * <ul>
 *   <li>Creates local or LAN-exposed TCP port forwards ({@code 127.0.0.1:L -> host:R} or
 *       {@code 0.0.0.0:L -> host:R}) using a bounded daemon relay pool.</li>
 *   <li>Discovers live listening TCP ports on the device by parsing {@code /proc/net/tcp} and
 *       {@code /proc/net/tcp6} (state {@code 0A}), surfacing local web/dev servers for 1-tap
 *       browser opening or LAN sharing.</li>
 * </ul>
 */
public final class StudioTunnelManager {

    private static final String LOG_TAG = "StudioTunnelManager";
    private static final int RELAY_BUFFER_SIZE = 16 * 1024;
    private static final int TARGET_CONNECT_TIMEOUT_MS = 8_000;

    private static volatile StudioTunnelManager sInstance;

    private final ConcurrentHashMap<Integer, ActiveTunnel> mTunnels = new ConcurrentHashMap<>();
    private final ExecutorService mRelayPool = new ThreadPoolExecutor(
        0, 64, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
        r -> {
            Thread t = new Thread(r, "StudioTunnel-relay");
            t.setDaemon(true);
            return t;
        },
        new ThreadPoolExecutor.CallerRunsPolicy());

    private StudioTunnelManager() {}

    @NonNull
    public static StudioTunnelManager getInstance() {
        StudioTunnelManager inst = sInstance;
        if (inst == null) {
            synchronized (StudioTunnelManager.class) {
                inst = sInstance;
                if (inst == null) {
                    inst = new StudioTunnelManager();
                    sInstance = inst;
                }
            }
        }
        return inst;
    }

    /** Represents a live TCP forward bound by this manager. */
    public static final class ActiveTunnel {
        public final int localPort;
        public final String bindAddress;
        public final String targetHost;
        public final int targetPort;
        public final long startedAtMs;
        final ServerSocket serverSocket;
        final AtomicLong bytesIn = new AtomicLong();
        final AtomicLong bytesOut = new AtomicLong();
        final AtomicInteger activeConnections = new AtomicInteger();
        final AtomicLong totalConnections = new AtomicLong();
        volatile boolean stopped;

        ActiveTunnel(int localPort,
                     @NonNull String bindAddress,
                     @NonNull String targetHost,
                     int targetPort,
                     @NonNull ServerSocket serverSocket) {
            this.localPort = localPort;
            this.bindAddress = bindAddress;
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            this.serverSocket = serverSocket;
            this.startedAtMs = System.currentTimeMillis();
        }

        public long getBytesIn() { return bytesIn.get(); }
        public long getBytesOut() { return bytesOut.get(); }
        public int getActiveConnections() { return activeConnections.get(); }
        public long getTotalConnections() { return totalConnections.get(); }

        void closeQuietly() {
            stopped = true;
            try { serverSocket.close(); } catch (Throwable ignored) {}
        }
    }

    /** Represents a discovered listening TCP socket from {@code /proc/net/tcp*}. */
    public static final class ListeningPort {
        public final int port;
        public final String address;
        public final boolean ipv6;
        public final boolean lanExposed;

        public ListeningPort(int port, @NonNull String address, boolean ipv6, boolean lanExposed) {
            this.port = port;
            this.address = address;
            this.ipv6 = ipv6;
            this.lanExposed = lanExposed;
        }
    }

    /** Result object returned to CLI callers. */
    public static final class CliResult {
        public final boolean ok;
        public final String output;
        public CliResult(boolean ok, @NonNull String output) {
            this.ok = ok;
            this.output = output;
        }
    }

    public int getActiveCount() {
        return mTunnels.size();
    }

    @NonNull
    public List<ActiveTunnel> listActiveTunnels() {
        List<ActiveTunnel> list = new ArrayList<>(mTunnels.values());
        Collections.sort(list, Comparator.comparingInt(t -> t.localPort));
        return list;
    }

    /**
     * Starts a TCP forward listening on {@code localPort} (1024..65535) and forwarding to
     * {@code targetHost:targetPort}. Returns the active tunnel.
     */
    @NonNull
    public ActiveTunnel startForward(int localPort,
                                     @NonNull String targetHost,
                                     int targetPort,
                                     boolean exposeLan) throws IOException {
        if (localPort < 1024 || localPort > 65535) {
            throw new IllegalArgumentException("Local port must be between 1024 and 65535 (Android non-root limit).");
        }
        if (targetPort < 1 || targetPort > 65535) {
            throw new IllegalArgumentException("Target port must be between 1 and 65535.");
        }
        String cleanHost = targetHost.trim();
        if (cleanHost.isEmpty()) {
            cleanHost = "127.0.0.1";
        }
        if (mTunnels.containsKey(localPort)) {
            throw new IOException("Local port " + localPort + " is already forwarded by Termux Studio.");
        }

        String bindAddr = exposeLan ? "0.0.0.0" : "127.0.0.1";
        InetAddress bindInet = exposeLan
            ? InetAddress.getByAddress(new byte[]{0, 0, 0, 0})
            : InetAddress.getByAddress(new byte[]{127, 0, 0, 1});

        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(bindInet, localPort), 32);

        final ActiveTunnel tunnel = new ActiveTunnel(localPort, bindAddr, cleanHost, targetPort, server);
        mTunnels.put(localPort, tunnel);

        Thread acceptThread = new Thread(() -> acceptLoop(tunnel), "StudioTunnel-accept-" + localPort);
        acceptThread.setDaemon(true);
        acceptThread.start();
        return tunnel;
    }

    public boolean stopForward(int localPort) {
        ActiveTunnel removed = mTunnels.remove(localPort);
        if (removed == null) return false;
        removed.closeQuietly();
        return true;
    }

    public int stopAllForwards() {
        int count = 0;
        for (Integer port : new ArrayList<>(mTunnels.keySet())) {
            if (stopForward(port)) count++;
        }
        return count;
    }

    private void acceptLoop(@NonNull ActiveTunnel tunnel) {
        while (!tunnel.stopped && !tunnel.serverSocket.isClosed()) {
            try {
                final Socket client = tunnel.serverSocket.accept();
                tunnel.totalConnections.incrementAndGet();
                mRelayPool.execute(() -> relayConnection(tunnel, client));
            } catch (IOException e) {
                if (!tunnel.stopped) {
                    Logger.logWarn(LOG_TAG, "Tunnel accept error on :" + tunnel.localPort + ": " + e.getMessage());
                }
            }
        }
        mTunnels.remove(tunnel.localPort, tunnel);
    }

    private void relayConnection(@NonNull ActiveTunnel tunnel, @NonNull Socket client) {
        tunnel.activeConnections.incrementAndGet();
        Socket upstream = new Socket();
        try {
            client.setTcpNoDelay(true);
            upstream.setTcpNoDelay(true);
            upstream.connect(new InetSocketAddress(tunnel.targetHost, tunnel.targetPort), TARGET_CONNECT_TIMEOUT_MS);

            Thread c2u = new Thread(() -> pipeStream(client, upstream, tunnel.bytesOut), "StudioTunnel-c2u");
            c2u.setDaemon(true);
            c2u.start();

            pipeStream(upstream, client, tunnel.bytesIn);
            try { c2u.join(2_000); } catch (InterruptedException ignored) {}
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "Tunnel relay :" + tunnel.localPort + " closed: " + t.getMessage());
        } finally {
            tunnel.activeConnections.decrementAndGet();
            closeSocketQuietly(client);
            closeSocketQuietly(upstream);
        }
    }

    private static void pipeStream(@NonNull Socket src, @NonNull Socket dst, @NonNull AtomicLong counter) {
        byte[] buf = new byte[RELAY_BUFFER_SIZE];
        try {
            InputStream in = src.getInputStream();
            OutputStream out = dst.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
                counter.addAndGet(n);
            }
            try { dst.shutdownOutput(); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {
            try { dst.shutdownOutput(); } catch (Throwable ignored2) {}
        }
    }

    private static void closeSocketQuietly(@Nullable Socket s) {
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Discovers listening TCP sockets on this device by reading {@code /proc/net/tcp} and
     * {@code /proc/net/tcp6}. Deduplicates by port number (preferring LAN-exposed bindings).
     */
    @NonNull
    public static List<ListeningPort> discoverListeningPorts() {
        Map<Integer, ListeningPort> byPort = new LinkedHashMap<>();
        readProcNetFile("/proc/net/tcp", false, byPort);
        readProcNetFile("/proc/net/tcp6", true, byPort);
        List<ListeningPort> result = new ArrayList<>(byPort.values());
        Collections.sort(result, Comparator.comparingInt(p -> p.port));
        return result;
    }

    private static void readProcNetFile(@NonNull String path,
                                        boolean ipv6,
                                        @NonNull Map<Integer, ListeningPort> out) {
        File file = new File(path);
        if (!file.canRead()) return;
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = br.readLine()) != null) {
                lines.add(line);
            }
        } catch (Throwable ignored) {
            return;
        }
        for (ListeningPort lp : parseProcNetTcpLines(lines, ipv6)) {
            ListeningPort existing = out.get(lp.port);
            if (existing == null || (!existing.lanExposed && lp.lanExposed)) {
                out.put(lp.port, lp);
            }
        }
    }

    /**
     * Pure parser for {@code /proc/net/tcp} and {@code /proc/net/tcp6} lines (exposed for unit tests).
     * Filters to state {@code 0A} ({@code TCP_LISTEN}).
     */
    @NonNull
    static List<ListeningPort> parseProcNetTcpLines(@NonNull List<String> lines, boolean ipv6) {
        List<ListeningPort> ports = new ArrayList<>();
        for (String raw : lines) {
            if (raw == null) continue;
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("sl")) continue;
            String[] cols = trimmed.split("\\s+");
            if (cols.length < 4) continue;
            // Column 3 is socket state: "0A" == TCP_LISTEN
            if (!"0A".equalsIgnoreCase(cols[3])) continue;
            String localAddrHex = cols[1];
            int colon = localAddrHex.indexOf(':');
            if (colon <= 0 || colon >= localAddrHex.length() - 1) continue;
            try {
                int port = Integer.parseInt(localAddrHex.substring(colon + 1), 16);
                if (port <= 0 || port > 65535) continue;
                String ipHex = localAddrHex.substring(0, colon);
                String decodedIp = decodeProcIpHex(ipHex, ipv6);
                boolean lanExposed = "0.0.0.0".equals(decodedIp) || "::".equals(decodedIp)
                    || (!"127.0.0.1".equals(decodedIp) && !"::1".equals(decodedIp));
                ports.add(new ListeningPort(port, decodedIp, ipv6, lanExposed));
            } catch (NumberFormatException ignored) {}
        }
        return ports;
    }

    @NonNull
    static String decodeProcIpHex(@NonNull String hex, boolean ipv6) {
        if (!ipv6 && hex.length() == 8) {
            try {
                // Linux /proc/net/tcp stores IPv4 in little-endian 32-bit hex (e.g., 0100007F -> 127.0.0.1)
                int b3 = Integer.parseInt(hex.substring(0, 2), 16);
                int b2 = Integer.parseInt(hex.substring(2, 4), 16);
                int b1 = Integer.parseInt(hex.substring(4, 6), 16);
                int b0 = Integer.parseInt(hex.substring(6, 8), 16);
                return b0 + "." + b1 + "." + b2 + "." + b3;
            } catch (NumberFormatException ignored) {}
        }
        if (ipv6 && hex.length() == 32) {
            if ("00000000000000000000000000000000".equals(hex)) return "::";
            if ("00000000000000000000000001000000".equals(hex)) return "::1";
            if (hex.startsWith("0000000000000000FFFF0000") || hex.startsWith("0000000000000000ffff0000")) {
                return decodeProcIpHex(hex.substring(24), false);
            }
            return "ipv6";
        }
        return hex;
    }

    /** Parses target specs like {@code "3000"}, {@code "127.0.0.1:3000"}, or {@code "192.168.1.5:8080"}. */
    @Nullable
    static String[] parseTargetSpec(@NonNull String spec) {
        String s = spec.trim();
        if (s.isEmpty()) return null;
        int colon = s.lastIndexOf(':');
        if (colon < 0) {
            try {
                int port = Integer.parseInt(s);
                if (port < 1 || port > 65535) return null;
                return new String[]{"127.0.0.1", String.valueOf(port)};
            } catch (NumberFormatException e) {
                return null;
            }
        }
        String host = s.substring(0, colon).trim();
        String portStr = s.substring(colon + 1).trim();
        if (host.isEmpty()) host = "127.0.0.1";
        try {
            int port = Integer.parseInt(portStr);
            if (port < 1 || port > 65535) return null;
            return new String[]{host, String.valueOf(port)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @NonNull
    public CliResult handleTunnelCli(@NonNull Context context,
                                     @Nullable Activity fgActivity,
                                     @NonNull List<String> args) {
        String sub = args.isEmpty() ? "list" : args.get(0).trim().toLowerCase(Locale.ROOT);
        switch (sub) {
            case "list":
            case "ls":
            case "status": {
                boolean asJson = args.size() > 1 && "--json".equalsIgnoreCase(args.get(1));
                return buildListResponse(context, asJson);
            }

            case "ports": {
                boolean asJson = args.size() > 1 && "--json".equalsIgnoreCase(args.get(1));
                return buildPortsResponse(context, asJson);
            }

            case "add":
            case "forward":
            case "start": {
                if (args.size() < 3) {
                    return new CliResult(false, "Usage: studio-tunnel add <localPort> <targetHost:targetPort|targetPort> [--lan]");
                }
                int localPort;
                try {
                    localPort = Integer.parseInt(args.get(1).trim());
                } catch (NumberFormatException e) {
                    return new CliResult(false, "Invalid local port: " + args.get(1));
                }
                String[] target = parseTargetSpec(args.get(2));
                if (target == null) {
                    return new CliResult(false, "Invalid target spec: " + args.get(2) + " (expected port or host:port)");
                }
                boolean lan = false;
                for (int i = 3; i < args.size(); i++) {
                    if ("--lan".equalsIgnoreCase(args.get(i)) || "--public".equalsIgnoreCase(args.get(i))) {
                        lan = true;
                    }
                }
                try {
                    ActiveTunnel t = startForward(localPort, target[0], Integer.parseInt(target[1]), lan);
                    return new CliResult(true, "Forward active: " + t.bindAddress + ":" + t.localPort
                        + " -> " + t.targetHost + ":" + t.targetPort);
                } catch (Throwable t) {
                    return new CliResult(false, "Failed to start forward: " + t.getMessage());
                }
            }

            case "stop":
            case "rm":
            case "remove": {
                if (args.size() < 2) {
                    return new CliResult(false, "Usage: studio-tunnel stop <localPort|all>");
                }
                String target = args.get(1).trim();
                if ("all".equalsIgnoreCase(target)) {
                    int n = stopAllForwards();
                    return new CliResult(true, "Stopped " + n + " active tunnel(s).");
                }
                try {
                    int port = Integer.parseInt(target);
                    boolean stopped = stopForward(port);
                    return stopped
                        ? new CliResult(true, "Stopped tunnel on port " + port)
                        : new CliResult(false, "No active tunnel on port " + port);
                } catch (NumberFormatException e) {
                    return new CliResult(false, "Invalid port: " + target);
                }
            }

            case "open": {
                if (args.size() < 2) {
                    return new CliResult(false, "Usage: studio-tunnel open <port>");
                }
                try {
                    int port = Integer.parseInt(args.get(1).trim());
                    if (port < 1 || port > 65535) return new CliResult(false, "Invalid port: " + port);
                    openPortInBrowser(fgActivity != null ? fgActivity : context, port);
                    return new CliResult(true, "Opening http://127.0.0.1:" + port + " in browser");
                } catch (NumberFormatException e) {
                    return new CliResult(false, "Invalid port: " + args.get(1));
                }
            }

            case "ui": {
                if (fgActivity == null || fgActivity.isFinishing() || fgActivity.isDestroyed()) {
                    return new CliResult(false, "Foreground Termux Studio window required");
                }
                fgActivity.runOnUiThread(() -> showTunnelManagerDialog(fgActivity));
                return new CliResult(true, "Opened Local Tunnel & Port Manager");
            }

            default:
                return new CliResult(false, "Unknown subcommand '" + sub + "'. Run: studio-tunnel --help");
        }
    }

    @NonNull
    private CliResult buildListResponse(@NonNull Context context, boolean asJson) {
        List<ActiveTunnel> active = listActiveTunnels();
        List<ListeningPort> listening = discoverListeningPorts();
        Set<Integer> internalPorts = StudioNativeServices.getInternalBridgePorts(context);

        if (asJson) {
            try {
                JSONObject root = new JSONObject();
                JSONArray fwdArr = new JSONArray();
                for (ActiveTunnel t : active) {
                    JSONObject o = new JSONObject();
                    o.put("local_port", t.localPort);
                    o.put("bind", t.bindAddress);
                    o.put("target_host", t.targetHost);
                    o.put("target_port", t.targetPort);
                    o.put("active_connections", t.getActiveConnections());
                    o.put("total_connections", t.getTotalConnections());
                    o.put("bytes_in", t.getBytesIn());
                    o.put("bytes_out", t.getBytesOut());
                    fwdArr.put(o);
                }
                root.put("forwards", fwdArr);
                JSONArray portArr = new JSONArray();
                for (ListeningPort lp : listening) {
                    JSONObject o = new JSONObject();
                    o.put("port", lp.port);
                    o.put("address", lp.address);
                    o.put("lan_exposed", lp.lanExposed);
                    o.put("internal_bridge", internalPorts.contains(lp.port));
                    portArr.put(o);
                }
                root.put("listening_ports", portArr);
                return new CliResult(true, root.toString(2));
            } catch (Throwable t) {
                return new CliResult(false, "JSON formatting error: " + t.getMessage());
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("=== Active Port Forwards (").append(active.size()).append(") ===\n");
        if (active.isEmpty()) {
            sb.append("  (none) — start one with: studio-tunnel add 8080 127.0.0.1:3000 [--lan]\n");
        } else {
            for (ActiveTunnel t : active) {
                sb.append(String.format(Locale.US, "  %s:%d -> %s:%d  [conns:%d/%d, rx:%s, tx:%s]\n",
                    t.bindAddress, t.localPort, t.targetHost, t.targetPort,
                    t.getActiveConnections(), t.getTotalConnections(),
                    formatBytes(t.getBytesIn()), formatBytes(t.getBytesOut())));
            }
        }
        sb.append("\n=== Listening TCP Ports (").append(listening.size()).append(") ===\n");
        if (listening.isEmpty()) {
            sb.append("  (none detected)\n");
        } else {
            for (ListeningPort lp : listening) {
                String tag = internalPorts.contains(lp.port) ? " [Studio Bridge]" : "";
                sb.append(String.format(Locale.US, "  :%-5d  %-15s  %s%s\n",
                    lp.port, lp.address, lp.lanExposed ? "LAN" : "Local", tag));
            }
        }
        return new CliResult(true, sb.toString().trim());
    }

    @NonNull
    private CliResult buildPortsResponse(@NonNull Context context, boolean asJson) {
        List<ListeningPort> listening = discoverListeningPorts();
        Set<Integer> internalPorts = StudioNativeServices.getInternalBridgePorts(context);
        if (asJson) {
            try {
                JSONArray arr = new JSONArray();
                for (ListeningPort lp : listening) {
                    JSONObject o = new JSONObject();
                    o.put("port", lp.port);
                    o.put("address", lp.address);
                    o.put("lan_exposed", lp.lanExposed);
                    o.put("internal_bridge", internalPorts.contains(lp.port));
                    arr.put(o);
                }
                return new CliResult(true, arr.toString(2));
            } catch (Throwable t) {
                return new CliResult(false, t.getMessage());
            }
        }
        StringBuilder sb = new StringBuilder();
        for (ListeningPort lp : listening) {
            String tag = internalPorts.contains(lp.port) ? " [Studio Bridge]" : "";
            sb.append(String.format(Locale.US, ":%-5d  %-15s  %s%s\n",
                lp.port, lp.address, lp.lanExposed ? "LAN" : "Local", tag));
        }
        return new CliResult(true, sb.length() == 0 ? "(no listening ports detected)" : sb.toString().trim());
    }

    public static void openPortInBrowser(@NonNull Context context, int port) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:" + port));
            if (!(context instanceof Activity)) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            context.startActivity(i);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed opening port " + port + " in browser: " + t.getMessage());
        }
    }

    /** Opens the Material 3 Local Tunnel &amp; Listening Port Manager dialog. */
    public static void showTunnelManagerDialog(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        StudioTunnelManager mgr = getInstance();
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        int dp12 = StudioThemeEngine.dpToPx(activity, 12);
        int dp8 = StudioThemeEngine.dpToPx(activity, 8);
        int dp16 = StudioThemeEngine.dpToPx(activity, 16);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp16, dp12, dp16, dp12);
        scroll.addView(root);

        // Active forwards section
        addSectionHeader(activity, root, "Active Port Forwards", palette.primary);
        List<ActiveTunnel> active = mgr.listActiveTunnels();
        if (active.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("No active forwards. Tap '+ Add Forward' or run `studio-tunnel add 8080 3000`.");
            empty.setTextColor(0xFF9BA3AF);
            empty.setTextSize(13f);
            empty.setPadding(0, dp8 / 2, 0, dp12);
            root.addView(empty);
        } else {
            for (ActiveTunnel t : active) {
                LinearLayout card = buildCard(activity, palette);
                TextView title = new TextView(activity);
                title.setText(t.bindAddress + ":" + t.localPort + "  ->  " + t.targetHost + ":" + t.targetPort);
                title.setTextColor(0xFFF0F6FC);
                title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                title.setTextSize(13f);
                card.addView(title);

                TextView meta = new TextView(activity);
                meta.setText(String.format(Locale.US, "Active: %d  •  Total: %d  •  RX %s / TX %s",
                    t.getActiveConnections(), t.getTotalConnections(),
                    formatBytes(t.getBytesIn()), formatBytes(t.getBytesOut())));
                meta.setTextColor(0xFF9BA3AF);
                meta.setTextSize(11.5f);
                meta.setPadding(0, dp8 / 2, 0, dp8);
                card.addView(meta);

                LinearLayout actions = new LinearLayout(activity);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                actions.addView(makeChipButton(activity, "Open Browser", palette.primary, v ->
                    openPortInBrowser(activity, t.localPort)));
                actions.addView(makeChipButton(activity, "Stop", 0xFFEF5350, v -> {
                    mgr.stopForward(t.localPort);
                    Toast.makeText(activity, "Stopped tunnel :" + t.localPort, Toast.LENGTH_SHORT).show();
                    showTunnelManagerDialog(activity);
                }));
                card.addView(actions);
                root.addView(card);
            }
        }

        // Discovered local dev servers section
        addSectionHeader(activity, root, "Detected Listening Ports", palette.primary);
        Set<Integer> internalPorts = StudioNativeServices.getInternalBridgePorts(activity);
        List<ListeningPort> listening = discoverListeningPorts();
        List<ListeningPort> userPorts = new ArrayList<>();
        for (ListeningPort lp : listening) {
            if (!internalPorts.contains(lp.port) && !mgr.mTunnels.containsKey(lp.port)) {
                userPorts.add(lp);
            }
        }
        if (userPorts.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("No user dev servers listening right now (start e.g. `python3 -m http.server 8000`).");
            empty.setTextColor(0xFF9BA3AF);
            empty.setTextSize(13f);
            empty.setPadding(0, dp8 / 2, 0, dp8);
            root.addView(empty);
        } else {
            for (ListeningPort lp : userPorts) {
                LinearLayout card = buildCard(activity, palette);
                TextView row = new TextView(activity);
                row.setText(":" + lp.port + "  (" + lp.address + (lp.lanExposed ? " • LAN" : " • Local") + ")");
                row.setTextColor(0xFFF0F6FC);
                row.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                row.setTextSize(13f);
                row.setPadding(0, 0, 0, dp8);
                card.addView(row);

                LinearLayout actions = new LinearLayout(activity);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                actions.addView(makeChipButton(activity, "Open Browser", palette.primary, v ->
                    openPortInBrowser(activity, lp.port)));
                if (!lp.lanExposed) {
                    actions.addView(makeChipButton(activity, "Expose LAN", 0xFF66BB6A, v -> {
                        int lanPort = lp.port < 60000 ? lp.port + 1000 : lp.port - 100;
                        try {
                            mgr.startForward(lanPort, "127.0.0.1", lp.port, true);
                            Toast.makeText(activity, "LAN forward 0.0.0.0:" + lanPort + " -> :" + lp.port, Toast.LENGTH_SHORT).show();
                            showTunnelManagerDialog(activity);
                        } catch (Throwable e) {
                            Toast.makeText(activity, "Error: " + e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    }));
                }
                card.addView(actions);
                root.addView(card);
            }
        }

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity)
            .setTitle("Port Forwarder & Local Tunnels")
            .setView(scroll)
            .setPositiveButton("+ Add Forward", (d, w) -> showAddForwardDialog(activity))
            .setNeutralButton("Refresh", (d, w) -> showTunnelManagerDialog(activity))
            .setNegativeButton("Close", null);
        StudioDialogHelper.showThemedDialog(activity, b);
    }

    private static void showAddForwardDialog(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        int dp16 = StudioThemeEngine.dpToPx(activity, 16);
        int dp8 = StudioThemeEngine.dpToPx(activity, 8);

        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp16, dp8, dp16, dp8);

        EditText localPortEt = makeInput(activity, "Local port (1024–65535, e.g. 8080)", InputType.TYPE_CLASS_NUMBER);
        EditText targetHostEt = makeInput(activity, "Target host (default: 127.0.0.1)", InputType.TYPE_CLASS_TEXT);
        targetHostEt.setText("127.0.0.1");
        EditText targetPortEt = makeInput(activity, "Target port (e.g. 3000)", InputType.TYPE_CLASS_NUMBER);
        CheckBox lanCb = new CheckBox(activity);
        lanCb.setText("Bind to 0.0.0.0 (expose on local Wi-Fi LAN)");
        lanCb.setTextColor(0xFFD0D7DE);
        lanCb.setPadding(0, dp8, 0, 0);

        form.addView(localPortEt);
        form.addView(targetHostEt);
        form.addView(targetPortEt);
        form.addView(lanCb);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity)
            .setTitle("Add TCP Port Forward")
            .setView(form)
            .setPositiveButton("Start Forward", (d, w) -> {
                try {
                    int lp = Integer.parseInt(localPortEt.getText().toString().trim());
                    String host = targetHostEt.getText().toString().trim();
                    int tp = Integer.parseInt(targetPortEt.getText().toString().trim());
                    getInstance().startForward(lp, host.isEmpty() ? "127.0.0.1" : host, tp, lanCb.isChecked());
                    Toast.makeText(activity, "Tunnel active on :" + lp, Toast.LENGTH_SHORT).show();
                    showTunnelManagerDialog(activity);
                } catch (Throwable t) {
                    Toast.makeText(activity, "Failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(activity, b);
    }

    @NonNull
    private static EditText makeInput(@NonNull Context ctx, @NonNull String hint, int inputType) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setHintTextColor(0xFF7D8590);
        et.setTextColor(0xFFF0F6FC);
        et.setInputType(inputType);
        et.setSingleLine(true);
        return et;
    }

    private static void addSectionHeader(@NonNull Context ctx, @NonNull LinearLayout parent, @NonNull String text, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(13f);
        tv.setTypeface(null, Typeface.BOLD);
        int top = StudioThemeEngine.dpToPx(ctx, 10);
        int bot = StudioThemeEngine.dpToPx(ctx, 6);
        tv.setPadding(0, top, 0, bot);
        parent.addView(tv);
    }

    @NonNull
    private static LinearLayout buildCard(@NonNull Context ctx, @NonNull StudioThemeEngine.Palette palette) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = StudioThemeEngine.dpToPx(ctx, 12);
        card.setPadding(p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF23272E);
        bg.setCornerRadius(StudioThemeEngine.dpToPx(ctx, 14));
        bg.setStroke(StudioThemeEngine.dpToPx(ctx, 1), (palette.primary & 0x00FFFFFF) | 0x33000000);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = StudioThemeEngine.dpToPx(ctx, 8);
        card.setLayoutParams(lp);
        return card;
    }

    @NonNull
    private static TextView makeChipButton(@NonNull Context ctx,
                                           @NonNull String label,
                                           int color,
                                           @NonNull android.view.View.OnClickListener listener) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(color);
        tv.setTextSize(12f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        int ph = StudioThemeEngine.dpToPx(ctx, 12);
        int pv = StudioThemeEngine.dpToPx(ctx, 6);
        tv.setPadding(ph, pv, ph, pv);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor((color & 0x00FFFFFF) | 0x22000000);
        bg.setCornerRadius(StudioThemeEngine.dpToPx(ctx, 999));
        bg.setStroke(StudioThemeEngine.dpToPx(ctx, 1), (color & 0x00FFFFFF) | 0x66000000);
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = StudioThemeEngine.dpToPx(ctx, 8);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(listener);
        return tv;
    }

    @NonNull
    static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
    }
}
