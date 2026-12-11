package com.termux.app.custom;

import android.content.pm.PackageManager;
import android.os.Build;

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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * Native loopback privilege shell bridge backing both {@code rish} (native NDK {@code librish.so} V2
 * framed protocol + V1 fallback) and {@code adb-su}.
 * <p>
 * Spawns a privileged UID 2000 (shell) or UID 0 (root) process through Shizuku when active, with
 * seamless automatic fallback to the connected local Wireless ADB target ({@link WirelessAdbEngine})
 * when Shizuku is not running.
 */
public final class ShizukuShellServer {

    private static final String LOG_TAG = "ShizukuShellServer";

    public static final int PERMISSION_REQUEST_CODE = 2026;
    public static final String EXIT_SENTINEL = "__ADB_SU_EXIT__=";
    static final String PORT_FILE_NAME = ".shizuku_port";
    private static final long MAX_INLINE_STDIN_BYTES = 16L * 1024L * 1024L;

    // V2 binary frame opcodes (matching studio-rish.c)
    private static final int FRAME_STDIN = 0x01;
    private static final int FRAME_STDIN_EOF = 0x02;
    private static final int FRAME_WINCH = 0x03;
    private static final int FRAME_SIGNAL = 0x04;
    private static final int FRAME_STDOUT = 0x10;
    private static final int FRAME_STDERR = 0x11;
    private static final int FRAME_EXIT = 0x12;

    private static final String[] BASE_SHELL_ENV = {
        "PATH=/system/bin:/system/xbin:/product/bin:/system_ext/bin:/vendor/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin",
        "HOME=/data/local/tmp",
        "TMPDIR=/data/local/tmp",
        "ANDROID_ROOT=/system",
        "ANDROID_DATA=/data",
        "RISH_APPLICATION_ID=" + TermuxConstants.TERMUX_PACKAGE_NAME,
        "USER=shell"
    };

    @Nullable private ServerSocket mServer;
    @Nullable private ExecutorService mWorkers;

    /** Start listening on 127.0.0.1 with an ephemeral port. Idempotent. Returns the port. */
    public synchronized int start() throws IOException {
        if (mServer != null && !mServer.isClosed()) return mServer.getLocalPort();

        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        mServer = server;
        final ExecutorService pool = new ThreadPoolExecutor(
            0, 24, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
            r -> {
                Thread t = new Thread(r, "ShizukuShellServer-conn");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());
        mWorkers = pool;

        Thread acceptThread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    final Socket socket = server.accept();
                    pool.execute(() -> handle(socket));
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

    public synchronized boolean isRunning() {
        return mServer != null && !mServer.isClosed();
    }

    public synchronized void stop() {
        if (mServer != null) {
            try {
                mServer.close();
            } catch (IOException ignored) {}
            mServer = null;
        }
        if (mWorkers != null) {
            mWorkers.shutdownNow();
            mWorkers = null;
        }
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

            // V2 native NDK framed protocol (studio-rish.c)
            if ("V2".equals(request)) {
                handleV2(socket, in, out);
                return;
            }

            // V1 legacy protocol (rish.sh / adb-su fallback)
            String workDir = "/data/local/tmp";
            if (request.startsWith("CWD ")) {
                workDir = sanitizeWorkDir(StudioBridgeSupport.decodeBase64(request.substring(4).trim()));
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

            byte[] inlineStdin = null;
            if (exec && stdinLen > 0) {
                inlineStdin = readExactBytes(in, (int) stdinLen);
                if (inlineStdin == null) {
                    StudioBridgeSupport.writeLine(out, "ERR truncated stdin stream");
                    return;
                }
            }

            LaunchResult launched = launchPrivilegedProcess(exec, shellCommand, workDir, false, 24, 80, "xterm-256color");
            if (launched.process == null) {
                StudioBridgeSupport.writeLine(out, "ERR " + launched.error);
                return;
            }
            process = launched.process;

            StudioBridgeSupport.writeLine(out, "OK");
            socket.setSoTimeout(0);
            pipeV1(socket, in, out, process, exec, inlineStdin);
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "connection ended: " + t.getMessage());
        } finally {
            destroyQuietly(process);
            try {
                socket.close();
            } catch (IOException ignored) {}
        }
    }

    /** Handles V2 binary framed sessions from native {@code librish.so}. */
    private void handleV2(@NonNull Socket socket, @NonNull InputStream in, @NonNull OutputStream out) throws Exception {
        String mode = "SHELL";
        boolean useTty = false;
        int rows = 24;
        int cols = 80;
        String term = "xterm-256color";
        String workDir = "/data/local/tmp";
        String shellCommand = null;

        String line;
        while ((line = StudioBridgeSupport.readLine(in, 262_144)) != null) {
            if ("STATUS".equals(line)) {
                StudioBridgeSupport.writeLine(out, buildStatusLine());
                return;
            } else if ("GO".equals(line)) {
                break;
            } else if (line.startsWith("MODE ")) {
                mode = line.substring(5).trim();
            } else if (line.startsWith("TTY ")) {
                String[] parts = line.substring(4).trim().split("\\s+");
                if (parts.length >= 1) useTty = "1".equals(parts[0]);
                if (parts.length >= 2) rows = clampInt(parseIntSafe(parts[1], 24), 5, 500);
                if (parts.length >= 3) cols = clampInt(parseIntSafe(parts[2], 80), 10, 500);
            } else if (line.startsWith("TERM ")) {
                String t = line.substring(5).trim();
                if (!t.isEmpty() && t.length() <= 64) term = t;
            } else if (line.startsWith("CWD ")) {
                try {
                    workDir = sanitizeWorkDir(StudioBridgeSupport.decodeBase64(line.substring(4).trim()));
                } catch (Throwable ignored) {}
            } else if (line.startsWith("CMD ")) {
                try {
                    shellCommand = StudioBridgeSupport.decodeBase64(line.substring(4).trim());
                } catch (IllegalArgumentException e) {
                    StudioBridgeSupport.writeLine(out, "ERR malformed CMD");
                    return;
                }
            }
        }

        boolean exec = "EXEC".equalsIgnoreCase(mode);
        if (exec && shellCommand == null) {
            StudioBridgeSupport.writeLine(out, "ERR missing CMD for EXEC mode");
            return;
        }

        LaunchResult launched = launchPrivilegedProcess(exec, shellCommand, workDir, useTty, rows, cols, term);
        if (launched.process == null) {
            StudioBridgeSupport.writeLine(out, "ERR " + launched.error);
            return;
        }

        final Process process = launched.process;
        final boolean isAdbPty = launched.usesRealPty;
        final boolean ttyEnabled = useTty;
        try {
            StudioBridgeSupport.writeLine(out, "OK");
            socket.setSoTimeout(0);

            final Object writeLock = new Object();
            final OutputStream procIn = process.getOutputStream();

            Thread stdoutPump = framedOutputPump(process.getInputStream(), out, writeLock, FRAME_STDOUT, ttyEnabled && !isAdbPty);
            Thread stderrPump = framedOutputPump(process.getErrorStream(), out, writeLock, FRAME_STDERR, ttyEnabled && !isAdbPty);

            Thread frameReader = new Thread(() -> {
                byte[] hdr = new byte[5];
                byte[] buf = new byte[8192];
                try {
                    while (readExactInto(in, hdr, 5)) {
                        int type = hdr[0] & 0xFF;
                        int len = ((hdr[1] & 0xFF) << 24)
                            | ((hdr[2] & 0xFF) << 16)
                            | ((hdr[3] & 0xFF) << 8)
                            | (hdr[4] & 0xFF);
                        if (len < 0 || len > 4 * 1024 * 1024) break;

                        if (type == FRAME_STDIN) {
                            int rem = len;
                            while (rem > 0) {
                                int chunk = Math.min(rem, buf.length);
                                if (!readExactInto(in, buf, chunk)) return;
                                if (ttyEnabled && !isAdbPty) {
                                    // Translate raw TTY CR -> LF and handle Ctrl+C / Ctrl+D for non-PTY Shizuku pipe
                                    for (int i = 0; i < chunk; i++) {
                                        byte b = buf[i];
                                        if (b == 0x03) { // Ctrl+C
                                            destroyQuietly(process);
                                            return;
                                        } else if (b == 0x04) { // Ctrl+D
                                            try { procIn.close(); } catch (IOException ignored) {}
                                            return;
                                        } else if (b == '\r') {
                                            procIn.write('\n');
                                            synchronized (writeLock) {
                                                writeFrame(out, FRAME_STDOUT, new byte[]{'\r', '\n'}, 2);
                                            }
                                        } else {
                                            procIn.write(b);
                                            // Local echo for raw pipe interactive shell
                                            if (b == 0x7F || b == 0x08) {
                                                synchronized (writeLock) {
                                                    writeFrame(out, FRAME_STDOUT, new byte[]{'\b', ' ', '\b'}, 3);
                                                }
                                            } else if (b >= 0x20 && b < 0x7F) {
                                                synchronized (writeLock) {
                                                    writeFrame(out, FRAME_STDOUT, new byte[]{b}, 1);
                                                }
                                            }
                                        }
                                    }
                                    procIn.flush();
                                } else {
                                    procIn.write(buf, 0, chunk);
                                    procIn.flush();
                                }
                                rem -= chunk;
                            }
                        } else if (type == FRAME_STDIN_EOF) {
                            try { procIn.close(); } catch (IOException ignored) {}
                        } else if (type == FRAME_WINCH) {
                            if (len == 4 && readExactInto(in, buf, 4)) {
                                int nr = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
                                int nc = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
                                if (nr > 0 && nc > 0 && !exec && !isAdbPty) {
                                    // Best-effort env resize hint without disrupting active commands
                                    Logger.logDebug(LOG_TAG, "WINCH " + nr + "x" + nc);
                                }
                            } else {
                                skipExact(in, len);
                            }
                        } else if (type == FRAME_SIGNAL) {
                            skipExact(in, len);
                            destroyQuietly(process);
                            return;
                        } else {
                            skipExact(in, len);
                        }
                    }
                } catch (IOException ignored) {
                } finally {
                    try { procIn.close(); } catch (IOException ignored) {}
                }
            }, "ShizukuShellServer-v2in");
            frameReader.setDaemon(true);
            frameReader.start();

            int exitCode = process.waitFor();
            stdoutPump.join(2000);
            stderrPump.join(2000);

            byte[] exitPayload = new byte[] {
                (byte) ((exitCode >>> 24) & 0xFF),
                (byte) ((exitCode >>> 16) & 0xFF),
                (byte) ((exitCode >>> 8) & 0xFF),
                (byte) (exitCode & 0xFF)
            };
            synchronized (writeLock) {
                writeFrame(out, FRAME_EXIT, exitPayload, 4);
                out.flush();
            }
            try { socket.shutdownOutput(); } catch (IOException ignored) {}
        } finally {
            destroyQuietly(process);
        }
    }

    private static final class LaunchResult {
        @Nullable final Process process;
        final boolean usesRealPty;
        @NonNull final String error;

        LaunchResult(@Nullable Process process, boolean usesRealPty, @NonNull String error) {
            this.process = process;
            this.usesRealPty = usesRealPty;
            this.error = error;
        }
    }

    @NonNull
    private static LaunchResult launchPrivilegedProcess(boolean exec,
                                                        @Nullable String shellCommand,
                                                        @NonNull String workDir,
                                                        boolean useTty,
                                                        int rows,
                                                        int cols,
                                                        @NonNull String term) {
        String[] env = buildShellEnv(term, rows, cols);

        // 1. Prefer native Shizuku binder
        String shizukuProblem = checkShizuku();
        if (shizukuProblem == null) {
            String[] cmd;
            if (exec) {
                String wrapped = "cd " + shSingleQuote(workDir) + " 2>/dev/null || true; " + shellCommand;
                cmd = new String[]{"/system/bin/sh", "-c", wrapped};
            } else {
                // Interactive shell with clear prompt and initial working directory
                cmd = new String[]{"/system/bin/sh", "-i"};
            }
            Process p = newShizukuProcess(cmd, env, workDir);
            if (p != null) {
                return new LaunchResult(p, false, "");
            }
        }

        // 2. Automatic fallback to connected local Wireless ADB target (UID 2000) with real PTY when TTY requested
        String adbTarget = WirelessAdbEngine.getConnectedTarget();
        if (adbTarget != null && !adbTarget.isEmpty()) {
            Process p = newWirelessAdbProcess(adbTarget, exec ? shellCommand : null, workDir, useTty, rows, cols, term);
            if (p != null) {
                return new LaunchResult(p, useTty, "");
            }
        }

        String reason = shizukuProblem != null
            ? shizukuProblem
            : "Shizuku is not running and Wireless ADB is not connected.";
        return new LaunchResult(null, false, reason);
    }

    @NonNull
    private static String[] buildShellEnv(@NonNull String term, int rows, int cols) {
        List<String> list = new ArrayList<>(Arrays.asList(BASE_SHELL_ENV));
        list.add("TERM=" + term);
        list.add("LINES=" + rows);
        list.add("COLUMNS=" + cols);
        list.add("PS1=rish:$PWD # ");
        return list.toArray(new String[0]);
    }

    @NonNull
    private static String sanitizeWorkDir(@Nullable String candidate) {
        if (candidate != null && !candidate.isEmpty()) {
            File f = new File(candidate);
            if (f.isDirectory()) return f.getAbsolutePath();
        }
        return "/data/local/tmp";
    }

    @NonNull
    private static String shSingleQuote(@NonNull String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    @NonNull
    public static String buildStatusLine() {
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

    private static void writeFrame(@NonNull OutputStream out, int type, @NonNull byte[] data, int len) throws IOException {
        byte[] hdr = new byte[] {
            (byte) (type & 0xFF),
            (byte) ((len >>> 24) & 0xFF),
            (byte) ((len >>> 16) & 0xFF),
            (byte) ((len >>> 8) & 0xFF),
            (byte) (len & 0xFF)
        };
        out.write(hdr);
        if (len > 0) {
            out.write(data, 0, len);
        }
        out.flush();
    }

    @NonNull
    private static Thread framedOutputPump(@NonNull InputStream source,
                                           @NonNull OutputStream socketOut,
                                           @NonNull Object writeLock,
                                           int frameType,
                                           boolean translateLfToCrlf) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4096];
            byte[] crlf = translateLfToCrlf ? new byte[8192] : null;
            try {
                int n;
                while ((n = source.read(buf)) != -1) {
                    if (translateLfToCrlf && crlf != null) {
                        int outLen = 0;
                        for (int i = 0; i < n; i++) {
                            if (buf[i] == '\n' && (i == 0 || buf[i - 1] != '\r')) {
                                crlf[outLen++] = '\r';
                            }
                            crlf[outLen++] = buf[i];
                        }
                        synchronized (writeLock) {
                            writeFrame(socketOut, frameType, crlf, outLen);
                        }
                    } else {
                        synchronized (writeLock) {
                            writeFrame(socketOut, frameType, buf, n);
                        }
                    }
                }
            } catch (IOException ignored) {}
        }, "ShizukuShellServer-v2out");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static boolean readExactInto(@NonNull InputStream in, @NonNull byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n == -1) return false;
            off += n;
        }
        return true;
    }

    private static void skipExact(@NonNull InputStream in, int len) throws IOException {
        byte[] tmp = new byte[Math.min(Math.max(len, 1), 4096)];
        int rem = len;
        while (rem > 0) {
            int n = in.read(tmp, 0, Math.min(rem, tmp.length));
            if (n == -1) break;
            rem -= n;
        }
    }

    @Nullable
    private static byte[] readExactBytes(@NonNull InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        return readExactInto(in, buf, length) ? buf : null;
    }

    private static void pipeV1(@NonNull Socket socket, @NonNull InputStream socketIn, @NonNull OutputStream socketOut,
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
            destroyQuietly(process);
        }, "ShizukuShellServer-stdin");
        stdinPump.setDaemon(true);
        stdinPump.start();

        Thread stdoutPump = outputPumpV1(process.getInputStream(), socketOut, writeLock, lastByte);
        Thread stderrPump = outputPumpV1(process.getErrorStream(), socketOut, writeLock, lastByte);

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
    private static Thread outputPumpV1(@NonNull InputStream source, @NonNull OutputStream socketOut,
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
    private static Process newShizukuProcess(@NonNull String[] command, @NonNull String[] env, @NonNull String dir) {
        try {
            Method method = Shizuku.class.getDeclaredMethod("newProcess", String[].class, String[].class, String.class);
            method.setAccessible(true);
            Object result = method.invoke(null, command, env, dir);
            return (Process) result;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Shizuku.newProcess reflection failed: " + t);
            return null;
        }
    }

    /** Fallback UID 2000 process via connected local Wireless ADB target when Shizuku is off. */
    @Nullable
    private static Process newWirelessAdbProcess(@NonNull String target,
                                                 @Nullable String shellCommand,
                                                 @NonNull String workDir,
                                                 boolean useTty,
                                                 int rows,
                                                 int cols,
                                                 @NonNull String term) {
        File adbBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/adb");
        if (!adbBin.isFile()) return null;
        try {
            List<String> args = new ArrayList<>();
            args.add(adbBin.getAbsolutePath());
            args.add("-s");
            args.add(target);
            args.add("shell");
            if (useTty) {
                args.add("-tt");
            }
            String prefixEnv = "export TERM=" + shSingleQuote(term) + " LINES=" + rows + " COLUMNS=" + cols
                + "; cd " + shSingleQuote(workDir) + " 2>/dev/null || true; ";
            if (shellCommand != null) {
                args.add(prefixEnv + shellCommand);
            } else {
                args.add(prefixEnv + "exec /system/bin/sh -i");
            }
            ProcessBuilder pb = new ProcessBuilder(args);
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

    private static void destroyQuietly(@Nullable Process process) {
        if (process == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.destroyForcibly();
            } else {
                process.destroy();
            }
        } catch (Throwable ignored) {}
    }

    private static int parseIntSafe(@NonNull String s, int def) {
        try { return Integer.parseInt(s); } catch (Throwable ignored) { return def; }
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
