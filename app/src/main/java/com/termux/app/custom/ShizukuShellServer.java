package com.termux.app.custom;

import android.content.pm.PackageManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import rikka.shizuku.Shizuku;

/**
 * Native loopback privilege shell bridge backing both {@code rish} and {@code adb-su}.
 * <p>
 * Spawns a privileged UID 2000 (shell) or UID 0 (root) process through Shizuku when active, with
 * seamless automatic fallback to the connected local Wireless ADB target ({@link WirelessAdbEngine})
 * when Shizuku is not running.
 * <p>
 * Protocol (LF-terminated control lines):
 * <pre>
 *   client: AUTH &lt;token&gt;
 *   client: [CWD &lt;base64 dir&gt;]
 *   client: STATUS | SHELL | EXEC &lt;base64 cmd&gt; | EXEC_STDIN &lt;stdin_len&gt; &lt;base64 cmd&gt;
 *   server: OK [status] | ERR &lt;message&gt;
 *   ... bidirectional byte stream (stdin -&gt; process, stdout + stderr -&gt; client) ...
 *   server (EXEC / EXEC_STDIN): __ADB_SU_EXIT__=&lt;exit code&gt;
 * </pre>
 */
public final class ShizukuShellServer {

    private static final String LOG_TAG = "ShizukuShellServer";

    public static final int PERMISSION_REQUEST_CODE = 2026;
    public static final String EXIT_SENTINEL = "__ADB_SU_EXIT__=";
    static final String PORT_FILE_NAME = ".shizuku_port";
    private static final long MAX_INLINE_STDIN_BYTES = 16L * 1024L * 1024L;

    private static final String[] SHELL_ENV = {
        "PATH=/system/bin:/system/xbin:/product/bin:/system_ext/bin:/vendor/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin",
        "HOME=/data/local/tmp",
        "TMPDIR=/data/local/tmp",
        "TERM=xterm-256color",
        "ANDROID_ROOT=/system",
        "ANDROID_DATA=/data",
        "RISH_APPLICATION_ID=" + TermuxConstants.TERMUX_PACKAGE_NAME,
        "USER=shell"
    };

    @Nullable private ServerSocket mServer;

    /** Start listening on 127.0.0.1 with an ephemeral port. Idempotent. Returns the port. */
    public synchronized int start() throws IOException {
        if (mServer != null && !mServer.isClosed()) return mServer.getLocalPort();

        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        mServer = server;

        Thread acceptThread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    final Socket socket = server.accept();
                    Thread worker = new Thread(() -> handle(socket), "ShizukuShellServer-conn");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException e) {
                    if (!server.isClosed()) Logger.logWarn(LOG_TAG, "accept failed: " + e.getMessage());
                }
            }
        }, "ShizukuShellServer-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return server.getLocalPort();
    }

    public synchronized int getPort() {
        return mServer != null && !mServer.isClosed() ? mServer.getLocalPort() : -1;
    }

    public synchronized void stop() {
        if (mServer == null) return;
        try {
            mServer.close();
        } catch (IOException ignored) {}
        mServer = null;
    }

    private void handle(@NonNull Socket socket) {
        Process process = null;
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(15_000);
            final InputStream in = socket.getInputStream();
            final OutputStream out = socket.getOutputStream();

            String auth = StudioBridgeSupport.readLine(in, 4096);
            if (auth == null || !auth.startsWith("AUTH ") || !StudioBridgeSupport.tokenMatches(auth.substring(5))) {
                StudioBridgeSupport.writeLine(out, "ERR authentication failed");
                return;
            }

            String request = StudioBridgeSupport.readLine(in, 262_144);
            if (request == null) return;

            String workDir = "/data/local/tmp";
            if (request.startsWith("CWD ")) {
                try {
                    String cand = StudioBridgeSupport.decodeBase64(request.substring(4).trim());
                    if (!cand.isEmpty() && new File(cand).isDirectory()) {
                        workDir = cand;
                    }
                } catch (Throwable ignored) {}
                request = StudioBridgeSupport.readLine(in, 262_144);
                if (request == null) return;
            }

            if ("STATUS".equals(request)) {
                StudioBridgeSupport.writeLine(out, buildStatusLine());
                return;
            }

            final boolean exec;
            final long stdinLen;
            final String shellCommand;
            if ("SHELL".equals(request)) {
                exec = false;
                stdinLen = -1;
                shellCommand = null;
            } else if (request.startsWith("EXEC ")) {
                exec = true;
                stdinLen = 0;
                try {
                    shellCommand = StudioBridgeSupport.decodeBase64(request.substring(5).trim());
                } catch (IllegalArgumentException e) {
                    StudioBridgeSupport.writeLine(out, "ERR malformed command");
                    return;
                }
            } else if (request.startsWith("EXEC_STDIN ")) {
                exec = true;
                String rest = request.substring("EXEC_STDIN ".length()).trim();
                int sp = rest.indexOf(' ');
                if (sp <= 0) {
                    StudioBridgeSupport.writeLine(out, "ERR malformed EXEC_STDIN");
                    return;
                }
                long parsedLen;
                try {
                    parsedLen = Long.parseLong(rest.substring(0, sp));
                    shellCommand = StudioBridgeSupport.decodeBase64(rest.substring(sp + 1).trim());
                } catch (IllegalArgumentException e) {
                    StudioBridgeSupport.writeLine(out, "ERR malformed EXEC_STDIN payload");
                    return;
                }
                if (parsedLen < 0 || parsedLen > MAX_INLINE_STDIN_BYTES) {
                    StudioBridgeSupport.writeLine(out, "ERR stdin length out of bounds");
                    return;
                }
                stdinLen = parsedLen;
            } else {
                StudioBridgeSupport.writeLine(out, "ERR unknown request");
                return;
            }

            // Read inline stdin bytes BEFORE writing OK / launching if EXEC_STDIN had payload
            byte[] inlineStdin = null;
            if (exec && stdinLen > 0) {
                inlineStdin = readExactBytes(in, (int) stdinLen);
                if (inlineStdin == null) {
                    StudioBridgeSupport.writeLine(out, "ERR truncated stdin stream");
                    return;
                }
            }

            // 1. Prefer native Shizuku binder
            String shizukuProblem = checkShizuku();
            if (shizukuProblem == null) {
                String[] cmd = exec
                    ? new String[]{"/system/bin/sh", "-c", shellCommand}
                    : new String[]{"/system/bin/sh"};
                process = newShizukuProcess(cmd, workDir);
            }

            // 2. Automatic fallback to connected local Wireless ADB target (UID 2000)
            if (process == null) {
                String adbTarget = WirelessAdbEngine.getConnectedTarget();
                if (adbTarget != null && !adbTarget.isEmpty()) {
                    process = newWirelessAdbProcess(adbTarget, exec ? shellCommand : null);
                }
            }

            if (process == null) {
                String reason = shizukuProblem != null
                    ? shizukuProblem
                    : "Shizuku is not running and Wireless ADB is not connected.";
                StudioBridgeSupport.writeLine(out, "ERR " + reason);
                return;
            }

            StudioBridgeSupport.writeLine(out, "OK");
            socket.setSoTimeout(0);
            pipe(socket, in, out, process, exec, inlineStdin);
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "connection ended: " + t.getMessage());
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {}
            }
            try {
                socket.close();
            } catch (IOException ignored) {}
        }
    }

    @NonNull
    private static String buildStatusLine() {
        try {
            if (Shizuku.pingBinder() && !Shizuku.isPreV11()) {
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    int uid = -1;
                    try { uid = Shizuku.getUid(); } catch (Throwable ignored) {}
                    String role = uid == 0 ? "root (UID 0)" : "shell (UID " + (uid >= 0 ? uid : 2000) + ")";
                    return "OK Active · Backend: Native Shizuku (" + role + ")";
                }
                return "ERR Shizuku running, permission not granted yet (tap Shizuku icon in header)";
            }
        } catch (Throwable ignored) {}
        String adbTarget = WirelessAdbEngine.getConnectedTarget();
        if (adbTarget != null && !adbTarget.isEmpty()) {
            return "OK Active · Backend: Wireless ADB Fallback (" + adbTarget + ", UID 2000)";
        }
        return "ERR Inactive · Start Shizuku or connect Wireless ADB from the header";
    }

    @Nullable
    private static byte[] readExactBytes(@NonNull InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(buf, offset, length - offset);
            if (n == -1) return null;
            offset += n;
        }
        return buf;
    }

    private static void pipe(@NonNull Socket socket, @NonNull InputStream socketIn, @NonNull OutputStream socketOut,
                             @NonNull Process process, boolean exec, @Nullable byte[] inlineStdin) throws Exception {
        final Object writeLock = new Object();
        final long[] lastByte = {-1};
        final OutputStream processIn = process.getOutputStream();

        Thread stdinPump = new Thread(() -> {
            if (exec) {
                try {
                    if (inlineStdin != null && inlineStdin.length > 0) {
                        processIn.write(inlineStdin);
                        processIn.flush();
                    }
                } catch (IOException ignored) {
                } finally {
                    try { processIn.close(); } catch (IOException ignored) {}
                }
                return;
            }
            byte[] buf = new byte[4096];
            try {
                int n;
                while ((n = socketIn.read(buf)) != -1) {
                    processIn.write(buf, 0, n);
                    processIn.flush();
                }
            } catch (IOException ignored) {}
            try { process.destroy(); } catch (Throwable ignored) {}
        }, "ShizukuShellServer-stdin");
        stdinPump.setDaemon(true);
        stdinPump.start();

        Thread stdoutPump = outputPump(process.getInputStream(), socketOut, writeLock, lastByte);
        Thread stderrPump = outputPump(process.getErrorStream(), socketOut, writeLock, lastByte);

        int exitCode = process.waitFor();
        stdoutPump.join(2000);
        stderrPump.join(2000);

        if (exec) {
            synchronized (writeLock) {
                if (lastByte[0] != -1 && lastByte[0] != '\n') socketOut.write('\n');
                socketOut.write((EXIT_SENTINEL + exitCode + "\n").getBytes(StandardCharsets.UTF_8));
                socketOut.flush();
            }
        }
        try {
            socket.shutdownOutput();
        } catch (IOException ignored) {}
    }

    @NonNull
    private static Thread outputPump(@NonNull InputStream source, @NonNull OutputStream socketOut,
                                     @NonNull Object writeLock, @NonNull long[] lastByte) {
        Thread thread = new Thread(() -> {
            byte[] buf = new byte[4096];
            try {
                int n;
                while ((n = source.read(buf)) != -1) {
                    synchronized (writeLock) {
                        socketOut.write(buf, 0, n);
                        socketOut.flush();
                        lastByte[0] = buf[n - 1] & 0xFF;
                    }
                }
            } catch (IOException ignored) {}
        }, "ShizukuShellServer-out");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** @return {@code null} when Shizuku is ready, otherwise a human readable problem for the client. */
    @Nullable
    private static String checkShizuku() {
        try {
            if (!Shizuku.pingBinder())
                return "Shizuku is not running. Start Shizuku (wireless debugging or root) or connect Wireless ADB.";
            if (Shizuku.isPreV11())
                return "The installed Shizuku is too old (pre-v11). Please update it.";
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(PERMISSION_REQUEST_CODE);
                return "Shizuku permission requested. Approve the dialog, then run the command again.";
            }
            return null;
        } catch (Throwable t) {
            return "Shizuku is unavailable: " + t.getMessage();
        }
    }

    /** Invokes {@code Shizuku.newProcess(String[], String[], String)} reflectively. */
    @Nullable
    private static Process newShizukuProcess(@NonNull String[] command, @NonNull String dir) {
        try {
            Method method = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            method.setAccessible(true);
            Object result = method.invoke(null, command, SHELL_ENV, dir);
            return (Process) result;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Shizuku.newProcess reflection failed: " + t);
            return null;
        }
    }

    /** Fallback UID 2000 process via connected local Wireless ADB target when Shizuku is off. */
    @Nullable
    private static Process newWirelessAdbProcess(@NonNull String target, @Nullable String shellCommand) {
        File adbBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/adb");
        if (!adbBin.isFile()) return null;
        try {
            ProcessBuilder pb = shellCommand != null
                ? new ProcessBuilder(adbBin.getAbsolutePath(), "-s", target, "shell", shellCommand)
                : new ProcessBuilder(adbBin.getAbsolutePath(), "-s", target, "shell");
            pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
            pb.environment().remove("LD_PRELOAD");
            return pb.start();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Wireless ADB fallback launch failed: " + t.getMessage());
            return null;
        }
    }
}
