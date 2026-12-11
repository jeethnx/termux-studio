package com.termux.app.custom;

import android.content.Context;
import android.os.Build;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;

/**
 * Builds the extra, in-memory-only environment for every NEW terminal session:
 * <ul>
 *   <li>Decrypted {@link HardwareSecretVault} entries ({@code KEY=VALUE}).</li>
 *   <li>The proxy tunnel variables when {@code studio_proxy_tunnel_enabled} is on.</li>
 * </ul>
 * The result is passed as {@code additionalEnvironment} to {@code TermuxSession.execute()}, so none of it
 * is written to disk, {@code .bashrc} or {@code termux.env}.
 */
public final class StudioSessionEnvironment {

    public static final String NO_PROXY_VALUE = "localhost,127.0.0.1,::1";

    private static final Set<String> ALLOWED_SCHEMES = new java.util.HashSet<>(java.util.Arrays.asList(
        "socks5", "socks5h", "socks4", "socks4a", "http", "https"));

    private StudioSessionEnvironment() {}

    /**
     * One-shot, in-memory-only variables for the NEXT session created (for example a server password for
     * the SFTP / FTP connector). Consumed by {@link #build}; never persisted.
     */
    private static final HashMap<String, String> sPendingEnvironment = new HashMap<>();

    public static synchronized void queueNextSessionEnvironment(@NonNull java.util.Map<String, String> variables) {
        sPendingEnvironment.clear();
        sPendingEnvironment.putAll(variables);
    }

    public static synchronized void clearPendingEnvironment() {
        sPendingEnvironment.clear();
    }

    private static synchronized void drainPendingEnvironment(@NonNull HashMap<String, String> into) {
        into.putAll(sPendingEnvironment);
        sPendingEnvironment.clear();
    }

    /**
     * Maps a kernel / ABI string to the architecture name proot-distro uses:
     * aarch64 / arm64-v8a -> aarch64, armv7l / armv8l / armeabi-v7a -> arm, x86_64 -> x86_64, i686 / x86 -> i686.
     */
    @Nullable
    public static String mapDistroArch(@Nullable String raw) {
        if (raw == null) return null;
        switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "aarch64":
            case "arm64":
            case "arm64-v8a":
                return "aarch64";
            case "armv7l":
            case "armv8l":
            case "arm":
            case "armeabi-v7a":
            case "armeabi":
                return "arm";
            case "x86_64":
            case "amd64":
                return "x86_64";
            case "i686":
            case "i386":
            case "x86":
                return "i686";
            default:
                return null;
        }
    }

    /** Primary device ABI ({@code Build.SUPPORTED_ABIS[0]}), or an empty string. */
    @NonNull
    public static String getPrimaryAbi() {
        return Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "";
    }

    /** DISTRO_ARCH for this device: primary ABI first, then the JVM's os.arch (the kernel's machine name). */
    @Nullable
    public static String getDistroArch() {
        String arch = mapDistroArch(getPrimaryAbi());
        return arch != null ? arch : mapDistroArch(System.getProperty("os.arch"));
    }

    @NonNull
    public static HashMap<String, String> build(@NonNull Context context, boolean isFailSafe) {
        HashMap<String, String> env = new HashMap<>();

        // proot on newer ARMv9 64-bit-only SoCs (Galaxy S26 Ultra, Android 15/16 kernels) aborts child
        // processes with SIGSYS under the strict seccomp filters unless seccomp is disabled.
        env.put("PROOT_NO_SECCOMP", "1");
        env.put("PROOT_TMP_DIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
        env.put("STUDIO_DEVICE_ABI", getPrimaryAbi());
        String distroArch = getDistroArch();
        if (distroArch != null) env.put("STUDIO_DISTRO_ARCH", distroArch);

        try {
            if (StudioPrefsManager.getSharedPreferences(context).getBoolean("studio_incognito_hardened_mode", false)) {
                env.put("HISTFILE", "/dev/null");
                env.put("LESSHISTFILE", "-");
            }
        } catch (Throwable ignored) {}

        if (isFailSafe) return env;

        try {
            if (StudioPrefsManager.isProxyTunnelEnabled(context)) {
                StudioProtectiveProxyServer.ensureRunningIfEnabledAsync(context);
                String endpoint = StudioProtectiveProxyServer.resolveEffectiveEndpointFast(context);
                if (isValidProxyEndpoint(endpoint)) {
                    env.put("ALL_PROXY", endpoint);
                    env.put("all_proxy", endpoint);
                    env.put("HTTP_PROXY", endpoint);
                    env.put("http_proxy", endpoint);
                    env.put("HTTPS_PROXY", endpoint);
                    env.put("https_proxy", endpoint);
                    env.put("NO_PROXY", NO_PROXY_VALUE);
                    env.put("no_proxy", NO_PROXY_VALUE);
                }
            }
        } catch (Throwable ignored) {}

        try {
            if (!NativeSecretSafeStore.isAuthLockRequired(context)) {
                env.putAll(HardwareSecretVault.decryptAll(context));
                // Also inject non-PIN-locked API_KEY entries from Secret Vault whose name is a valid POSIX env var
                for (NativeSecretSafeStore.SafeEntry entry : NativeSecretSafeStore.listByType(
                    context, NativeSecretSafeStore.EntryType.API_KEY)) {
                    if (entry != null && !entry.hasCustomPin()
                        && HardwareSecretVault.isValidName(entry.name)
                        && !entry.secretValue.isEmpty()) {
                        env.put(entry.name, entry.secretValue);
                    }
                }
            }
        } catch (Throwable ignored) {}

        drainPendingEnvironment(env);
        return env;
    }

    /** {@code scheme://host:port} with scheme in socks5(h)/socks4(a)/http(s), a host and a 1-65535 port. */
    public static boolean isValidProxyEndpoint(@Nullable String endpoint) {
        return parseEndpoint(endpoint) != null;
    }

    /** Returns {host, port} of a valid endpoint, or {@code null}. */
    @Nullable
    public static Object[] parseEndpoint(@Nullable String endpoint) {
        if (endpoint == null) return null;
        String trimmed = endpoint.trim();
        if (trimmed.isEmpty() || trimmed.length() > 255) return null;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= ' ' || c == '\'' || c == '"' || c == '`' || c == '$' || c == '\\' || c == ';' || c == '&' || c == '|')
                return null;
        }
        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            int port = uri.getPort();
            if (scheme == null || !ALLOWED_SCHEMES.contains(scheme.toLowerCase(Locale.ROOT))) return null;
            if (host == null || host.isEmpty() || port < 1 || port > 65535) return null;
            return new Object[]{host, port};
        } catch (Exception e) {
            return null;
        }
    }

    /** Blocking TCP connect probe (call from a background thread). */
    public static boolean isProxyReachable(@NonNull Context context, int timeoutMs) {
        Object[] hostPort = parseEndpoint(StudioProtectiveProxyServer.resolveEffectiveEndpoint(context));
        if (hostPort == null) return false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress((String) hostPort[0], (Integer) hostPort[1]), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
