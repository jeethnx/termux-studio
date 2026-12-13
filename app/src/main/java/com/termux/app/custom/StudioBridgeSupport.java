package com.termux.app.custom;

import android.system.Os;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Shared plumbing for the loopback bridges ({@link ShizukuShellServer}, {@link SafBridgeServer}).
 * <p>
 * Any app can connect to a loopback socket, so every connection must present the per-process random
 * token that is stored (0600) in {@code $PREFIX/tmp/.studio_bridge_token}, which only Termux can read.
 */
final class StudioBridgeSupport {

    private static final String LOG_TAG = "StudioBridgeSupport";

    static final String PREFIX_PATH = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
    static final String TOKEN_FILE_NAME = ".studio_bridge_token";

    private static String sToken;

    private StudioBridgeSupport() {}

    @NonNull
    static synchronized String getToken() {
        if (sToken == null) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : random) sb.append(String.format("%02x", b));
            sToken = sb.toString();
        }
        return sToken;
    }

    /** Constant-time token comparison. */
    static boolean tokenMatches(@Nullable String candidate) {
        if (candidate == null) return false;
        return MessageDigest.isEqual(candidate.trim().getBytes(StandardCharsets.UTF_8),
            getToken().getBytes(StandardCharsets.UTF_8));
    }

    @NonNull
    static File tmpDir() {
        return new File(PREFIX_PATH, "tmp");
    }

    @NonNull
    static File binDir() {
        return new File(PREFIX_PATH, "bin");
    }

    /** Atomically writes {@code content} to {@code file} via a sibling temp file and applies {@code chmod mode}. */
    static boolean writeFile(@NonNull File file, @NonNull byte[] content, int mode) {
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            File tmp = new File(parent, "." + file.getName() + ".tmp." + Thread.currentThread().getId() + "." + System.nanoTime());
            try (OutputStream out = new FileOutputStream(tmp, false)) {
                out.write(content);
            }
            try {
                Os.chmod(tmp.getAbsolutePath(), mode);
            } catch (Throwable ignored) {}
            if (!tmp.renameTo(file)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                try (OutputStream out = new FileOutputStream(file, false)) {
                    out.write(content);
                }
                Os.chmod(file.getAbsolutePath(), mode);
            }
            return true;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to write " + file.getAbsolutePath() + ": " + t.getMessage());
            return false;
        }
    }

    /** Reads one LF-terminated line byte-by-byte so no payload bytes after it are consumed. */
    @Nullable
    static String readLine(@NonNull InputStream in, int maxLength) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') return buffer.toString("UTF-8").replace("\r", "");
            if (buffer.size() >= maxLength) throw new IOException("Line too long");
            buffer.write(b);
        }
        return buffer.size() == 0 ? null : buffer.toString("UTF-8");
    }

    static void writeLine(@NonNull OutputStream out, @NonNull String line) throws IOException {
        synchronized (out) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    @NonNull
    static String decodeBase64(@NonNull String value) {
        return new String(android.util.Base64.decode(value, android.util.Base64.NO_WRAP), StandardCharsets.UTF_8);
    }
}
