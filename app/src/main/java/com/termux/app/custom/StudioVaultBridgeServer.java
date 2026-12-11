package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Loopback IPC bridge powering:
 * <ul>
 *   <li>Terminal {@code -v} Vault flag editing &amp; PIN-protected execution ({@code nano file.txt -v},
 *       {@code vim deploy.sh -v}, executing vault-locked scripts).</li>
 *   <li>Renew Protocol CLI ({@code renew session|debian|ubuntu|alpine|termux|ai|filesystem|settings|TERMUX}).</li>
 *   <li>Diagnostics ({@code studio-doctor}), Local Tunnel ({@code studio-tunnel}), and Clipboard History ({@code studio-clip}).</li>
 * </ul>
 */
public final class StudioVaultBridgeServer {

    private static final String LOG_TAG = "StudioVaultBridgeServer";
    static final String PORT_FILE_NAME = ".vault_port";
    public static final String VAULT_STUB_PREFIX = "# TERMUX-STUDIO-VAULT-LOCKED:";
    private static final int MAX_WORK_BYTES = 2 * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Context mContext;
    @Nullable private ServerSocket mServer;
    @Nullable private ExecutorService mWorkers;

    public StudioVaultBridgeServer(@NonNull Context context) {
        mContext = context.getApplicationContext();
    }

    public synchronized int start() throws IOException {
        if (mServer != null && !mServer.isClosed()) return mServer.getLocalPort();
        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        mServer = server;
        final ExecutorService pool = new ThreadPoolExecutor(
            0, 16, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
            r -> {
                Thread t = new Thread(r, "StudioVaultBridge-conn");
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
        }, "StudioVaultBridge-accept");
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
            try { mServer.close(); } catch (IOException ignored) {}
            mServer = null;
        }
        if (mWorkers != null) {
            mWorkers.shutdownNow();
            mWorkers = null;
        }
    }

    private void handle(@NonNull Socket socket) {
        try {
            socket.setSoTimeout(120_000); // allow up to 2 minutes for user PIN / Biometric prompt
            InputStream in = socket.getInputStream();
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 8192);

            String auth = StudioBridgeSupport.readLine(in, 4096);
            if (auth == null || !auth.startsWith("AUTH ") || !StudioBridgeSupport.tokenMatches(auth.substring(5))) {
                StudioBridgeSupport.writeLine(out, "ERR authentication failed");
                out.flush();
                return;
            }

            String request = StudioBridgeSupport.readLine(in, 65_536);
            if (request == null) return;
            String[] parts = request.split(" ");
            String cmd = parts[0].toUpperCase(Locale.ROOT);

            switch (cmd) {
                case "VAULT_PREPARE":
                    if (parts.length < 3) {
                        StudioBridgeSupport.writeLine(out, "ERR missing args");
                    } else {
                        String path = StudioBridgeSupport.decodeBase64(parts[1]);
                        String mode = StudioBridgeSupport.decodeBase64(parts[2]);
                        handleVaultPrepare(out, path, mode);
                    }
                    break;

                case "VAULT_COMMIT":
                    if (parts.length < 5) {
                        StudioBridgeSupport.writeLine(out, "ERR missing args");
                    } else {
                        String origPath = StudioBridgeSupport.decodeBase64(parts[1]);
                        String tempPath = StudioBridgeSupport.decodeBase64(parts[2]);
                        String editorCmd = StudioBridgeSupport.decodeBase64(parts[3]);
                        boolean isNew = "1".equals(parts[4]);
                        handleVaultCommit(out, origPath, tempPath, editorCmd, isNew);
                    }
                    break;

                case "VAULT_CLEANUP":
                    if (parts.length >= 2) {
                        String tempPath = StudioBridgeSupport.decodeBase64(parts[1]);
                        shredWorkFile(tempPath);
                    }
                    StudioBridgeSupport.writeLine(out, "OK");
                    break;

                case "RENEW": {
                    String target = parts.length >= 2 ? StudioBridgeSupport.decodeBase64(parts[1]) : "";
                    Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
                    StudioRenewProtocol.Result res = StudioRenewProtocol.execute(mContext, fg, target);
                    String encodedMsg = Base64.encodeToString(res.message.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                    StudioBridgeSupport.writeLine(out, (res.ok ? "OK " : "ERR ") + encodedMsg);
                    break;
                }

                case "BYTEMIXER": {
                    String arg = parts.length >= 2 ? StudioBridgeSupport.decodeBase64(parts[1]) : "";
                    String cwd = parts.length >= 3 ? StudioBridgeSupport.decodeBase64(parts[2]) : "";
                    Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
                    String resp = StudioCodePreviewEngine.openDirectFromBridge(fg, arg, cwd);
                    boolean ok = resp.startsWith("OK ");
                    String msg = resp.length() > 3 ? resp.substring(ok ? 3 : 4) : resp;
                    String encoded = Base64.encodeToString(msg.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                    StudioBridgeSupport.writeLine(out, (ok ? "OK " : "ERR ") + encoded);
                    break;
                }

                case "USB_BRIDGE":
                case "ADB_BRIDGE": {
                    java.util.List<String> cliArgs = new java.util.ArrayList<>();
                    for (int i = 1; i < parts.length; i++) {
                        cliArgs.add(StudioBridgeSupport.decodeBase64(parts[i]));
                    }
                    Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
                    StudioUsbOtgBridge bridge = StudioUsbOtgBridge.getInstance(mContext);
                    StudioUsbOtgBridge.CommandResult res = "USB_BRIDGE".equals(cmd)
                        ? bridge.handleUsbBridgeCli(cliArgs, fg)
                        : bridge.handleAdbBridgeCli(cliArgs, fg);
                    String encoded = Base64.encodeToString(res.output.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                    StudioBridgeSupport.writeLine(out, (res.ok ? "OK " : "ERR ") + encoded);
                    break;
                }

                case "ADMIN_BRIDGE": {
                    String sub = parts.length >= 2 ? StudioBridgeSupport.decodeBase64(parts[1]).toLowerCase(Locale.ROOT) : "status";
                    Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
                    boolean ok = true;
                    String msg;
                    if ("revoke".equals(sub)) {
                        ok = StudioAdminPrivilegeController.revokeAdminPrivileges(mContext);
                        msg = ok ? "Device Admin privileges revoked" : "Failed to revoke Device Admin";
                    } else if ("grant".equals(sub) || "ui".equals(sub)) {
                        if (fg == null || fg.isFinishing()) {
                            ok = false;
                            msg = "Foreground Termux Studio window required";
                        } else {
                            fg.runOnUiThread(() -> StudioAdminPrivilegeController.onBlankAdminButtonClicked(fg, null));
                            msg = "Opened One-Tap Admin Privileges flow";
                        }
                    } else {
                        msg = "{\"admin_active\":" + StudioAdminPrivilegeController.isAdminActive(mContext) + "}";
                    }
                    String encoded = Base64.encodeToString(msg.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                    StudioBridgeSupport.writeLine(out, (ok ? "OK " : "ERR ") + encoded);
                    break;
                }

                case "DOCTOR": {
                    java.util.List<String> cliArgs = new java.util.ArrayList<>();
                    for (int i = 1; i < parts.length; i++) {
                        cliArgs.add(StudioBridgeSupport.decodeBase64(parts[i]));
                    }
                    Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
                    StudioDiagnosticsDoctor.CliResult res = StudioDiagnosticsDoctor.handleDoctorCli(mContext, fg, cliArgs);
                    String encoded = Base64.encodeToString(res.output.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                    StudioBridgeSupport.writeLine(out, (res.ok ? "OK " : "ERR ") + encoded);
                    break;
                }

                case "TUNNEL": {
                    java.util.List<String> cliArgs = new java.util.ArrayList<>();
                    for (int i = 1; i < parts.length; i++) {
                        cliArgs.add(StudioBridgeSupport.decodeBase64(parts[i]));
                    }
                    Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
                    StudioTunnelManager.CliResult res = StudioTunnelManager.getInstance()
                        .handleTunnelCli(mContext, fg, cliArgs);
                    String encoded = Base64.encodeToString(res.output.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                    StudioBridgeSupport.writeLine(out, (res.ok ? "OK " : "ERR ") + encoded);
                    break;
                }

                case "CLIPBOARD": {
                    String stdinText = null;
                    if (parts.length >= 2 && !"-".equals(parts[1])) {
                        stdinText = StudioBridgeSupport.decodeBase64(parts[1]);
                    }
                    java.util.List<String> cliArgs = new java.util.ArrayList<>();
                    for (int i = 2; i < parts.length; i++) {
                        cliArgs.add(StudioBridgeSupport.decodeBase64(parts[i]));
                    }
                    Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
                    StudioClipboardManager.CliResult res = StudioClipboardManager.getInstance(mContext)
                        .handleClipCli(fg, cliArgs, stdinText, true);
                    String encoded = Base64.encodeToString(res.output.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                    StudioBridgeSupport.writeLine(out, (res.ok ? "OK " : "ERR ") + encoded);
                    break;
                }

                default:
                    StudioBridgeSupport.writeLine(out, "ERR unknown command");
                    break;
            }
            out.flush();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Bridge connection error: " + t.getMessage());
        } finally {
            try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    private void handleVaultPrepare(@NonNull OutputStream out,
                                    @NonNull String rawPath,
                                    @NonNull String mode) throws IOException {
        boolean isExec = "exec".equalsIgnoreCase(mode);
        File origFile = resolvePath(rawPath);
        String absPath = origFile.getAbsolutePath();

        // 1. Check if origFile is a vault stub pointing to a specific entry ID
        NativeSecretSafeStore.SafeEntry entry = null;
        String stubId = readStubEntryId(origFile);
        if (stubId != null) {
            entry = NativeSecretSafeStore.findById(mContext, stubId);
        }
        if (entry == null) {
            entry = NativeSecretSafeStore.findByFilePath(mContext, rawPath);
        }
        if (entry == null) {
            entry = NativeSecretSafeStore.findByFilePath(mContext, absPath);
        }

        // 2. Authenticate when locked or custom-PIN protected
        Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
        if (entry != null) {
            if (entry.hasCustomPin() || NativeSecretSafeStore.isAuthLockRequired(mContext)) {
                if (fg == null || fg.isFinishing() || fg.isDestroyed()) {
                    StudioBridgeSupport.writeLine(out, "ERR Vault authentication requires Termux Studio in foreground");
                    return;
                }
                boolean authed = authenticateEntryBlocking(fg, entry,
                    isExec ? "Execute Vault Script" : "Open Vault File",
                    (isExec ? "Authenticate to execute '" : "Authenticate to edit '") + entry.name + "'");
                if (!authed) {
                    StudioBridgeSupport.writeLine(out, "ERR Authentication cancelled or failed");
                    return;
                }
            }
            File work = createWorkFile(entry.name, isExec);
            StudioBridgeSupport.writeFile(work, NativeSecretSafeStore.decodeEntryBytes(entry), isExec ? 0700 : 0600);
            String workB64 = Base64.encodeToString(work.getAbsolutePath().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            StudioBridgeSupport.writeLine(out, "OK " + workB64 + " " + entry.id);
            return;
        }

        // Brand-new vault file (edit mode with -v flag)
        if (isExec) {
            StudioBridgeSupport.writeLine(out, "ERR File is not stored in Secret Vault");
            return;
        }

        if (NativeSecretSafeStore.isAuthLockRequired(mContext)) {
            if (fg == null || fg.isFinishing() || fg.isDestroyed()) {
                StudioBridgeSupport.writeLine(out, "ERR Vault authentication requires Termux Studio in foreground");
                return;
            }
            boolean authed = authenticateSafeBlocking(fg, "Save File to Secret Vault",
                "Authenticate with Biometrics or Vault Master PIN to create '" + origFile.getName() + "'");
            if (!authed) {
                StudioBridgeSupport.writeLine(out, "ERR Authentication cancelled or failed");
                return;
            }
        }

        File work = createWorkFile(origFile.getName(), false);
        byte[] initialBytes = new byte[0];
        if (origFile.isFile() && stubId == null && origFile.length() <= MAX_WORK_BYTES) {
            initialBytes = readFileBytes(origFile);
        }
        StudioBridgeSupport.writeFile(work, initialBytes, 0600);
        String workB64 = Base64.encodeToString(work.getAbsolutePath().getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        StudioBridgeSupport.writeLine(out, "NEW " + workB64);
    }

    private void handleVaultCommit(@NonNull OutputStream out,
                                   @NonNull String rawOrigPath,
                                   @NonNull String tempPath,
                                   @NonNull String editorCmd,
                                   boolean isNew) throws IOException {
        File work = new File(tempPath);
        if (!work.isFile()) {
            StudioBridgeSupport.writeLine(out, "ERR temp file missing");
            return;
        }
        byte[] bytes = readFileBytes(work);
        shredWorkFile(tempPath);

        File origFile = resolvePath(rawOrigPath);
        String fileName = origFile.getName();
        String absPath = origFile.getAbsolutePath();

        String textContent = new String(bytes, StandardCharsets.UTF_8);
        boolean isScript = fileName.endsWith(".sh") || fileName.endsWith(".py")
            || fileName.endsWith(".bash") || fileName.endsWith(".zsh")
            || textContent.startsWith("#!")
            || "sh".equals(editorCmd) || "bash".equals(editorCmd) || "python3".equals(editorCmd);

        NativeSecretSafeStore.SafeEntry existing = null;
        String stubId = readStubEntryId(origFile);
        if (stubId != null) existing = NativeSecretSafeStore.findById(mContext, stubId);
        if (existing == null) existing = NativeSecretSafeStore.findByFilePath(mContext, absPath);
        if (existing == null) existing = NativeSecretSafeStore.findByFilePath(mContext, rawOrigPath);

        String entryId = existing != null ? existing.id : UUID.randomUUID().toString();
        NativeSecretSafeStore.EntryType type = existing != null
            ? existing.type
            : (isScript ? NativeSecretSafeStore.EntryType.SCRIPT : NativeSecretSafeStore.EntryType.FILE);
        String folder = existing != null ? existing.folder : type.defaultFolder();

        boolean useMasterPin = existing == null || existing.useMasterPin;
        String cHash = existing != null ? existing.customPinHash : "";
        String cSalt = existing != null ? existing.customPinSalt : "";
        String cAlgo = existing != null ? existing.customPinAlgo : "";
        String newCustomPin = null;

        // First-time -v save: ask user whether to set a new per-file PIN or use Vault Master PIN
        if (isNew || existing == null) {
            Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
            if (fg != null && !fg.isFinishing() && !fg.isDestroyed()) {
                PinChoice choice = promptPinModeBlocking(fg, fileName);
                useMasterPin = choice.useMaster;
                newCustomPin = choice.customPin;
            }
        }

        NativeSecretSafeStore.SafeEntry saved = new NativeSecretSafeStore.SafeEntry(
            entryId, type, fileName, textContent, absPath,
            NativeSecretSafeStore.sha256Short(textContent), System.currentTimeMillis(),
            folder, absPath, isScript ? "text/x-shellscript" : "text/plain",
            false, useMasterPin, cHash, cSalt, cAlgo);
        NativeSecretSafeStore.upsertEntry(mContext, saved);

        if (!useMasterPin && newCustomPin != null) {
            NativeSecretSafeStore.setEntryCustomPin(mContext, entryId, newCustomPin);
        }

        // Write vault stub marker at origFile so future runs/edits automatically trigger Vault PIN/Biometrics
        writeVaultStubFile(origFile, entryId, isScript);
        NativeSecretSafeStore.syncVaultCliStateToPrefix(mContext);

        StudioBridgeSupport.writeLine(out, "OK " + entryId);
    }

    private static void writeVaultStubFile(@NonNull File origFile, @NonNull String entryId, boolean isScript) {
        try {
            File parent = origFile.getParentFile();
            if (parent != null && !parent.exists()) //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            String stub = isScript
                ? "#!/bin/sh\n" + VAULT_STUB_PREFIX + entryId + "\n"
                  + "exec studio-vault-cli exec \"$0\" \"$@\"\n"
                : VAULT_STUB_PREFIX + entryId + "\n"
                  + "# Locked inside Termux Studio Secret Vault.\n"
                  + "# Open with your configured editor (e.g. nano/vim) to unlock via PIN or Biometrics.\n";
            StudioBridgeSupport.writeFile(origFile, stub.getBytes(StandardCharsets.UTF_8), isScript ? 0700 : 0600);
        } catch (Throwable ignored) {}
    }

    @Nullable
    private static String readStubEntryId(@NonNull File file) {
        if (!file.isFile() || file.length() > 1024) return null;
        try {
            String s = new String(readFileBytes(file), StandardCharsets.UTF_8);
            int idx = s.indexOf(VAULT_STUB_PREFIX);
            if (idx < 0) return null;
            int start = idx + VAULT_STUB_PREFIX.length();
            int end = s.indexOf('\n', start);
            String id = (end > start ? s.substring(start, end) : s.substring(start)).trim();
            return id.isEmpty() ? null : id;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean authenticateEntryBlocking(@NonNull Activity activity,
                                              @NonNull NativeSecretSafeStore.SafeEntry entry,
                                              @NonNull String title,
                                              @NonNull String subtitle) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        NativeSecretSafeDialog.authenticateForEntry(activity, entry, title, subtitle,
            () -> { ok.set(true); latch.countDown(); },
            latch::countDown);
        try { latch.await(90, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return ok.get();
    }

    private boolean authenticateSafeBlocking(@NonNull Activity activity,
                                             @NonNull String title,
                                             @NonNull String subtitle) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        NativeSecretSafeDialog.authenticateForSafe(activity, title, subtitle,
            () -> { ok.set(true); latch.countDown(); },
            latch::countDown);
        try { latch.await(90, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return ok.get();
    }

    private static final class PinChoice {
        final boolean useMaster;
        @Nullable final String customPin;
        PinChoice(boolean useMaster, @Nullable String customPin) {
            this.useMaster = useMaster;
            this.customPin = customPin;
        }
    }

    @NonNull
    private PinChoice promptPinModeBlocking(@NonNull Activity activity, @NonNull String fileName) {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<PinChoice> ref = new AtomicReference<>(new PinChoice(true, null));
        NativeSecretSafeDialog.promptChoosePinModeForVaultFile(activity, fileName, (useMaster, customPin) -> {
            ref.set(new PinChoice(useMaster, customPin));
            latch.countDown();
        });
        try { latch.await(90, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return ref.get();
    }

    @NonNull
    private static File resolvePath(@NonNull String rawPath) {
        String p = rawPath.trim();
        if (p.startsWith("~/")) {
            p = TermuxConstants.TERMUX_HOME_DIR_PATH + p.substring(1);
        }
        File f = new File(p);
        if (!f.isAbsolute()) {
            f = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, p);
        }
        return f;
    }

    @NonNull
    private static File createWorkFile(@NonNull String origName, boolean executable) {
        File tmp = StudioBridgeSupport.tmpDir();
        String safeName = origName.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(tmp, ".vault_work_" + UUID.randomUUID().toString().substring(0, 8) + "_" + safeName);
    }

    private static void shredWorkFile(@NonNull String path) {
        try {
            File f = new File(path);
            File tmp = StudioBridgeSupport.tmpDir();
            if (!f.getCanonicalPath().startsWith(tmp.getCanonicalPath())) return;
            if (f.isFile()) {
                int len = (int) Math.min(f.length(), MAX_WORK_BYTES);
                if (len > 0) {
                    byte[] junk = new byte[len];
                    RANDOM.nextBytes(junk);
                    try (FileOutputStream fos = new FileOutputStream(f, false)) {
                        fos.write(junk);
                        fos.getFD().sync();
                    }
                }
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Throwable ignored) {}
    }

    @NonNull
    private static byte[] readFileBytes(@NonNull File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
                total += n;
                if (total >= MAX_WORK_BYTES) break;
            }
            return bos.toByteArray();
        }
    }
}
