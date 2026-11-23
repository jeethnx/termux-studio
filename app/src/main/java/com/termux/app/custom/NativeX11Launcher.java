package com.termux.app.custom;

import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.termux.app.TermuxActivity;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Silent background installer &amp; launcher for the built-in Native X11 + XFCE4 Desktop environment.
 * Displays the global grayed-out {@link StudioLoadingOverlay} ({@link StudioLoadingOverlay#REASON_X11})
 * while installing any missing X11 / XFCE4 packages and starting the native X server so nothing is
 * ever dumped into the terminal session. Errors are recorded to {@link StudioErrorLogManager} and
 * surfaced via concise Toasts.
 */
public final class NativeX11Launcher {

    private static final String LOG_TAG = "NativeX11Launcher";
    private static final String PREFIX = TermuxConstants.TERMUX_PREFIX_DIR_PATH;
    private static final String HOME = TermuxConstants.TERMUX_HOME_DIR_PATH;

    private static final AtomicBoolean sLaunching = new AtomicBoolean(false);
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());

    private NativeX11Launcher() {}

    public static void launchXfceDesktop(@NonNull TermuxActivity activity) {
        if (!sLaunching.compareAndSet(false, true)) {
            StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_X11);
            return;
        }

        StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_X11);

        new Thread(() -> {
            String failureReason = null;
            try {
                StudioSuiteProvisioner.ensureAllScriptsAndHooks(activity);

                File bash = new File(PREFIX + "/bin/bash");
                if (!bash.exists()) {
                    failureReason = "Termux bootstrap is not ready yet";
                    return;
                }

                // 1. Install missing XFCE4 / X11 packages silently off-terminal.
                File xfceBin = new File(PREFIX + "/bin/xfce4-session");
                File xkbDir = new File(PREFIX + "/share/X11/xkb");
                if (!xfceBin.exists() || !xkbDir.isDirectory()) {
                    String installCmd =
                        "export DEBIAN_FRONTEND=noninteractive\n" +
                        "apt-get update -y || true\n" +
                        "apt-get install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" x11-repo\n" +
                        "apt-get update -y\n" +
                        "apt-get install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" " +
                            "xkeyboard-config xorg-xauth xfce4 xfce4-terminal dbus mesa virglrenderer-android\n";
                    ExecResult installRes = runBash(installCmd);
                    if (installRes.exitCode != 0 && (!xfceBin.exists() || !xkbDir.isDirectory())) {
                        String tail = extractErrorSummary(installRes.output);
                        StudioErrorLogManager.getInstance(activity).record(
                            StudioErrorLogManager.Severity.MAJOR,
                            "Native X11",
                            "Package install failed (exit " + installRes.exitCode + "): " + tail
                        );
                        failureReason = "X11 install failed: " + tail;
                        return;
                    }
                }

                // 2. Start virgl hardware accelerator (if present) and native termux-x11 + XFCE4 detached.
                String startCmd =
                    "export DISPLAY=:0\n" +
                    "export PULSE_SERVER=127.0.0.1\n" +
                    "export GALLIUM_DRIVER=virpipe\n" +
                    "export MESA_GL_VERSION_OVERRIDE=4.0\n" +
                    "if command -v virgl_test_server_android >/dev/null 2>&1; then\n" +
                    "  pkill -f '[v]irgl_test_server_android' >/dev/null 2>&1 || true\n" +
                    "  nohup virgl_test_server_android </dev/null >/dev/null 2>&1 &\n" +
                    "fi\n" +
                    "pkill -f '[c]om\\.termux\\.x11\\.CmdEntryPoint' >/dev/null 2>&1 || true\n" +
                    "sleep 0.2\n" +
                    "nohup \"$PREFIX/bin/termux-x11\" :0 -xstartup \"dbus-launch --exit-with-session xfce4-session\" </dev/null >/dev/null 2>&1 &\n" +
                    "sleep 1.2\n";
                ExecResult startRes = runBash(startCmd);
                if (startRes.exitCode != 0) {
                    String tail = extractErrorSummary(startRes.output);
                    StudioErrorLogManager.getInstance(activity).record(
                        StudioErrorLogManager.Severity.MEDIUM,
                        "Native X11",
                        "X11 startup warning: " + tail
                    );
                }

                // 3. Open the built-in Native X11 display activity.
                sMainHandler.post(() -> {
                    StudioLoadingOverlay.hideGlobal(activity, StudioLoadingOverlay.REASON_X11);
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        try {
                            Intent x11 = new Intent(activity, com.termux.x11.MainActivity.class);
                            x11.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            activity.startActivity(x11);
                        } catch (Throwable t) {
                            Logger.logWarn(LOG_TAG, "Failed to open X11 display: " + t.getMessage());
                            Toast.makeText(activity, "Failed to open X11 display: " + t.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    }
                });
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Native X11 launch error: " + t.getMessage());
                StudioErrorLogManager.getInstance(activity).record(
                    StudioErrorLogManager.Severity.MAJOR,
                    "Native X11",
                    t.getMessage() != null ? t.getMessage() : "Unexpected X11 launch error"
                );
                failureReason = "X11 launch failed: " + (t.getMessage() != null ? t.getMessage() : "unknown error");
            } finally {
                sLaunching.set(false);
                final String err = failureReason;
                if (err != null) {
                    sMainHandler.post(() -> {
                        StudioLoadingOverlay.hideGlobal(activity, StudioLoadingOverlay.REASON_X11);
                        Toast.makeText(activity.getApplicationContext(), err, Toast.LENGTH_LONG).show();
                    });
                }
            }
        }, "NativeX11Launcher").start();
    }

    private static final class ExecResult {
        final int exitCode;
        final String output;

        ExecResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    @NonNull
    private static ExecResult runBash(@NonNull String script) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(PREFIX + "/bin/bash", "-c", script);
        pb.directory(new File(HOME));
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("PREFIX", PREFIX);
        env.put("HOME", HOME);
        env.put("TMPDIR", PREFIX + "/tmp");
        env.put("PATH", PREFIX + "/bin:/system/bin:/system/xbin");
        env.put("LD_LIBRARY_PATH", PREFIX + "/lib");
        env.put("TERM", "xterm-256color");

        Process proc = pb.start();
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (sb.length() > 16384) {
                    sb.delete(0, sb.length() - 8192);
                }
                sb.append(line).append('\n');
            }
        }
        int code = proc.waitFor();
        return new ExecResult(code, sb.toString());
    }

    @NonNull
    private static String extractErrorSummary(@NonNull String output) {
        String[] lines = output.split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("E:") || line.contains("Err:") || line.contains("Unable to locate")
                || line.contains("not found") || line.contains("failed")) {
                return line.length() > 140 ? line.substring(0, 140) : line;
            }
        }
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].trim();
            if (!line.isEmpty()) {
                return line.length() > 140 ? line.substring(0, 140) : line;
            }
        }
        return "Check internet connection & repositories";
    }
}
