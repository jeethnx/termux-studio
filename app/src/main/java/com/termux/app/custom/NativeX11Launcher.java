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

    public static boolean isLaunching() {
        return sLaunching.get();
    }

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

                // 1. Install missing X11 / XFCE4 packages silently off-terminal.
                File xfceBin = new File(PREFIX + "/bin/xfce4-session");
                File xkbDir = new File(PREFIX + "/share/X11/xkb");
                if (!xfceBin.exists() || !xkbDir.isDirectory()) {
                    String installCmd =
                        "export DEBIAN_FRONTEND=noninteractive\n" +
                        "dpkg --configure -a >/dev/null 2>&1 || true\n" +
                        "apt-get -o DPkg::Lock::Timeout=60 update -y --allow-releaseinfo-change || true\n" +
                        "apt-get -o DPkg::Lock::Timeout=60 install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" x11-repo\n" +
                        "apt-get -o DPkg::Lock::Timeout=60 update -y --allow-releaseinfo-change\n" +
                        "apt-get -o DPkg::Lock::Timeout=60 install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" " +
                            "xkeyboard-config xorg-xauth xfce4 xfce4-terminal dbus mesa virglrenderer-android\n";
                    ExecResult installRes = runBash(installCmd);
                    if (installRes.exitCode != 0 && !xkbDir.isDirectory()) {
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

                // 2. Verify whether xfce4-session can link on this kernel; on 16 KB page-size x86_64
                //    where libxfconf-0.so uses 4 KB alignment, automatically install & launch the
                //    16 KB-aligned Fluxbox + tint2 + XTerm desktop so X11 always renders cleanly.
                ExecResult xfceProbe = runBash("\"$PREFIX/bin/xfce4-session\" --version >/dev/null 2>&1");
                final boolean useFluxboxFallback = (xfceProbe.exitCode != 0);
                if (useFluxboxFallback) {
                    File fluxboxBin = new File(PREFIX + "/bin/fluxbox");
                    File xtermBin = new File(PREFIX + "/bin/xterm");
                    if (!fluxboxBin.exists() || !xtermBin.exists()) {
                        String fbInstall =
                            "export DEBIAN_FRONTEND=noninteractive\n" +
                            "apt-get -o DPkg::Lock::Timeout=60 install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" x11-repo || true\n" +
                            "apt-get -o DPkg::Lock::Timeout=60 update -y --allow-releaseinfo-change || true\n" +
                            "apt-get -o DPkg::Lock::Timeout=60 install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" " +
                                "xkeyboard-config xorg-xauth fluxbox tint2 xterm xorg-xrdb fontconfig ttf-dejavu dbus mesa virglrenderer-android\n";
                        ExecResult fbRes = runBash(fbInstall);
                        if (fbRes.exitCode != 0 && !fluxboxBin.exists()) {
                            String tail = extractErrorSummary(fbRes.output);
                            StudioErrorLogManager.getInstance(activity).record(
                                StudioErrorLogManager.Severity.MAJOR,
                                "Native X11",
                                "Desktop install failed (exit " + fbRes.exitCode + "): " + tail
                            );
                            failureReason = "Desktop install failed: " + tail;
                            return;
                        }
                    }
                }

                // 3. Start virgl hardware accelerator, native termux-x11 :0 (clean env without LD_LIBRARY_PATH),
                //    wait for $PREFIX/tmp/.X11-unix/X0 socket, then launch the desktop session.
                String desktopCmd = useFluxboxFallback
                    ? ("mkdir -p \"$HOME/.fluxbox\"\n"
                        + "cat > \"$HOME/.fluxbox/init\" << 'FBEOF'\n"
                        + "session.screen0.toolbar.visible: false\n"
                        + "session.screen0.fullMaximization: false\n"
                        + "session.screen0.workspaces: 1\n"
                        + "session.appsFile: ~/.fluxbox/apps\n"
                        + "FBEOF\n"
                        + "cat > \"$HOME/.fluxbox/apps\" << 'FBAEOF'\n"
                        + "[app] (name=studioxterm)\n"
                        + "  [Maximized] {yes}\n"
                        + "  [Deco] {NORMAL}\n"
                        + "[end]\n"
                        + "[app] (name=aterm)\n"
                        + "  [Maximized] {yes}\n"
                        + "[end]\n"
                        + "[app] (name=xterm)\n"
                        + "  [Maximized] {yes}\n"
                        + "[end]\n"
                        + "FBAEOF\n"
                        + "cat > \"$HOME/.Xresources\" << 'XEOF'\n"
                        + "XTerm*faceName: DejaVu Sans Mono\n"
                        + "XTerm*faceSize: 12\n"
                        + "XTerm*background: #121417\n"
                        + "XTerm*foreground: #ECEFF1\n"
                        + "XTerm*cursorColor: #2DD4BF\n"
                        + "XTerm*scrollBar: false\n"
                        + "XTerm*internalBorder: 8\n"
                        + "Aterm*background: #121417\n"
                        + "Aterm*foreground: #ECEFF1\n"
                        + "Aterm*cursorColor: #2DD4BF\n"
                        + "Aterm*scrollBar: false\n"
                        + "Aterm*internalBorder: 8\n"
                        + "studioxterm*background: #121417\n"
                        + "studioxterm*foreground: #ECEFF1\n"
                        + "studioxterm*cursorColor: #2DD4BF\n"
                        + "studioxterm*scrollBar: false\n"
                        + "studioxterm*internalBorder: 8\n"
                        + "XEOF\n"
                        + "cp -f \"$HOME/.Xresources\" \"$HOME/.Xdefaults\" 2>/dev/null || true\n"
                        + "if command -v xrdb >/dev/null 2>&1; then xrdb -merge \"$HOME/.Xresources\" >/dev/null 2>&1 || true; fi\n"
                        + "nohup fluxbox </dev/null >/dev/null 2>&1 &\n"
                        + "if command -v tint2 >/dev/null 2>&1; then nohup tint2 </dev/null >/dev/null 2>&1 & fi\n"
                        + "sleep 0.6\n"
                        + "nohup xterm -name studioxterm +sb -ls -bg '#121417' -fg '#ECEFF1' -cr '#2DD4BF' -title 'Termux Studio X11' </dev/null >/dev/null 2>&1 &\n")
                    : "nohup dbus-launch --exit-with-session xfce4-session </dev/null >/dev/null 2>&1 &\n";

                String startCmd =
                    "mkdir -p \"$PREFIX/tmp\"\n" +
                    "[ -r \"$PREFIX/tmp/.studio_proxy_env\" ] && . \"$PREFIX/tmp/.studio_proxy_env\"\n" +
                    "export DISPLAY=:0\n" +
                    "export PULSE_SERVER=127.0.0.1\n" +
                    "export GALLIUM_DRIVER=virpipe\n" +
                    "export MESA_GL_VERSION_OVERRIDE=4.0\n" +
                    "if command -v virgl_test_server_android >/dev/null 2>&1; then\n" +
                    "  pkill -9 -f '[v]irgl_test_server_android' >/dev/null 2>&1 || true\n" +
                    "  nohup virgl_test_server_android </dev/null >/dev/null 2>&1 &\n" +
                    "fi\n" +
                    "pkill -f '[x]fce4-session' >/dev/null 2>&1 || true\n" +
                    "pkill -f '[f]luxbox' >/dev/null 2>&1 || true\n" +
                    "pkill -f '[t]int2' >/dev/null 2>&1 || true\n" +
                    "pkill -f '[x]term' >/dev/null 2>&1 || true\n" +
                    "pkill -9 -f '[c]om\\.termux\\.x11\\.(CmdEntryPoint|Loader)' >/dev/null 2>&1 || true\n" +
                    "for _k in 1 2 3 4 5 6; do\n" +
                    "  pgrep -f '[c]om\\.termux\\.x11\\.(CmdEntryPoint|Loader)' >/dev/null 2>&1 || break\n" +
                    "  sleep 0.1\n" +
                    "done\n" +
                    "rm -f \"$PREFIX/tmp/.X0-lock\" \"$PREFIX/tmp/.X11-unix/X0\" 2>/dev/null || true\n" +
                    "sleep 0.1\n" +
                    "( unset LD_PRELOAD LD_LIBRARY_PATH; nohup \"$PREFIX/bin/termux-x11\" :0 </dev/null >\"$PREFIX/tmp/termux-x11.log\" 2>&1 & )\n" +
                    "X_READY=0\n" +
                    "for _i in $(seq 1 30); do\n" +
                    "  if [ -S \"$PREFIX/tmp/.X11-unix/X0\" ]; then X_READY=1; break; fi\n" +
                    "  sleep 0.15\n" +
                    "done\n" +
                    "if [ \"$X_READY\" -ne 1 ]; then\n" +
                    "  cat \"$PREFIX/tmp/termux-x11.log\" 2>/dev/null || echo 'X0 socket did not start'\n" +
                    "  exit 1\n" +
                    "fi\n" +
                    desktopCmd +
                    "sleep 0.5\n";
                ExecResult startRes = runBash(startCmd);
                if (startRes.exitCode != 0) {
                    String tail = extractErrorSummary(startRes.output);
                    StudioErrorLogManager.getInstance(activity).record(
                        StudioErrorLogManager.Severity.MAJOR,
                        "Native X11",
                        "X11 server startup failed: " + tail
                    );
                    failureReason = "X11 startup failed: " + tail;
                    return;
                }

                // 4. Open the built-in Native X11 display activity.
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
        // Feed script via stdin ("bash -s") so /proc/<pid>/cmdline never contains the script body
        // (preventing pkill -f patterns inside the script from matching the parent bash process).
        ProcessBuilder pb = new ProcessBuilder(PREFIX + "/bin/bash", "-s");
        pb.directory(new File(HOME));
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.remove("LD_PRELOAD");
        env.remove("LD_LIBRARY_PATH");
        env.put("PREFIX", PREFIX);
        env.put("HOME", HOME);
        env.put("TMPDIR", PREFIX + "/tmp");
        env.put("PATH", PREFIX + "/bin:/system/bin:/system/xbin");
        env.put("TERM", "xterm-256color");

        Process proc = pb.start();
        try (java.io.OutputStream os = proc.getOutputStream()) {
            os.write(script.getBytes(StandardCharsets.UTF_8));
            os.flush();
        }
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
