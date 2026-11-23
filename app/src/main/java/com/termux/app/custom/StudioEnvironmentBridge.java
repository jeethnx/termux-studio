package com.termux.app.custom;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Ensures ALL built-in Termux Studio native features work natively and identically across every
 * environment — Native Termux AND PRoot Linux distros (Debian, Ubuntu, Alpine) launched via the
 * Environment Switcher:
 * <ul>
 *   <li>Portable native CLI shims in {@code $PREFIX/opt/termux-studio/bin} (bind-mounted at
 *       {@code /opt/termux-studio/bin} inside PRoot distros): {@code hint}, {@code rish},
 *       {@code saf-bridge}, {@code termux-api}, and all {@code termux-*} commands.</li>
 *   <li>Shared live state in {@code $PREFIX/tmp} (mounted at {@code /tmp} via {@code --shared-tmp}):
 *       {@code .studio_proxy_env} and {@code .studio_autocorrect_enabled}.</li>
 *   <li>Shell integration in each distro's {@code /etc/profile.d/studio_native_env.sh} (sourced from
 *       {@code /etc/bash.bashrc} &amp; {@code /etc/profile}): OSC 133;A/B/C/D prompt markers (for
 *       Post-Enter Bold Commands, One-Tap Copy, Native Code Render Engine &amp; AI Copilot), live
 *       Protective Proxy env, {@code /opt/termux-studio/bin} on {@code PATH}, and Command Auto-Correct.</li>
 * </ul>
 */
public final class StudioEnvironmentBridge {

    private static final String LOG_TAG = "StudioEnvironmentBridge";
    public static final String HOST_BRIDGE_BIN_REL = "opt/termux-studio/bin";
    public static final String GUEST_BRIDGE_BIN_PATH = "/opt/termux-studio/bin";
    private static final String PROXY_ENV_TMP_FILE = ".studio_proxy_env";
    private static final String AUTOCORRECT_TMP_FLAG = ".studio_autocorrect_enabled";
    private static final String PROFILE_MARKER_START = "# >>> Termux Studio Native Env >>>";
    private static final String PROFILE_MARKER_END = "# <<< Termux Studio Native Env <<<";

    private StudioEnvironmentBridge() {}

    @NonNull
    public static File getHostBridgeBinDir() {
        File dir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, HOST_BRIDGE_BIN_REL);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    /** Provisions portable cross-environment shims, syncs shared live flags, and patches all installed distros. */
    public static void syncAllEnvironments(@NonNull Context context) {
        try {
            provisionPortableBridgeBinaries(context);
            syncProxyEnvFile(context);
            syncAutoCorrectFlagFile(context);
            for (String distro : StudioPrefsManager.SUPPORTED_DISTROS) {
                prepareDistroEnvironment(context, distro);
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed syncing cross-environment bridge: " + t.getMessage());
        }
    }

    /** Writes {@code $PREFIX/tmp/.studio_proxy_env} so both Termux and all PRoot distros inherit live proxy state. */
    public static void syncProxyEnvFile(@NonNull Context context) {
        try {
            File tmp = StudioBridgeSupport.tmpDir();
            if (!tmp.isDirectory()) return;
            boolean enabled = StudioPrefsManager.isProxyTunnelEnabled(context);
            String endpoint = StudioProtectiveProxyServer.resolveEffectiveEndpoint(context);
            boolean active = enabled && StudioSessionEnvironment.isValidProxyEndpoint(endpoint);

            StringBuilder sh = new StringBuilder();
            sh.append("# Managed by Termux Studio Native Bridge\n");
            if (active) {
                sh.append("export HTTP_PROXY='").append(endpoint).append("'\n");
                sh.append("export http_proxy='").append(endpoint).append("'\n");
                sh.append("export HTTPS_PROXY='").append(endpoint).append("'\n");
                sh.append("export https_proxy='").append(endpoint).append("'\n");
                sh.append("export ALL_PROXY='").append(endpoint).append("'\n");
                sh.append("export all_proxy='").append(endpoint).append("'\n");
                sh.append("export NO_PROXY='").append(StudioSessionEnvironment.NO_PROXY_VALUE).append("'\n");
                sh.append("export no_proxy='").append(StudioSessionEnvironment.NO_PROXY_VALUE).append("'\n");
            } else {
                sh.append("unset HTTP_PROXY http_proxy HTTPS_PROXY https_proxy ALL_PROXY all_proxy\n");
            }
            StudioBridgeSupport.writeFile(
                new File(tmp, PROXY_ENV_TMP_FILE),
                sh.toString().getBytes(StandardCharsets.UTF_8),
                0644);
        } catch (Throwable ignored) {}
    }

    /** Syncs {@code $PREFIX/tmp/.studio_autocorrect_enabled} so PRoot distros mirror Command Auto-Correct live. */
    public static void syncAutoCorrectFlagFile(@NonNull Context context) {
        try {
            File tmp = StudioBridgeSupport.tmpDir();
            if (!tmp.isDirectory()) return;
            File flag = new File(tmp, AUTOCORRECT_TMP_FLAG);
            if (StudioCommandAutoCorrect.isEnabled(context)) {
                StudioBridgeSupport.writeFile(flag, "1\n".getBytes(StandardCharsets.UTF_8), 0644);
            } else if (flag.exists()) {
                //noinspection ResultOfMethodCallIgnored
                flag.delete();
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Provisions portable wrappers in {@code $PREFIX/opt/termux-studio/bin} that work inside Debian,
     * Ubuntu, Alpine, AND Termux (using {@code /bin/sh} / {@code /usr/bin/env bash} and reading
     * bridge ports/tokens from {@code /tmp} via {@code --shared-tmp}).
     */
    public static void provisionPortableBridgeBinaries(@NonNull Context context) {
        try {
            File binDir = getHostBridgeBinDir();
            if (!binDir.isDirectory()) return;

            // 1. hint (pure POSIX sh — works identically in Debian, Ubuntu, Alpine, Termux)
            String hintScript = "#!/bin/sh\n"
                + "# Termux Studio Native Hint Mode Trigger (cross-environment)\n"
                + "ARG=\"${1:-toggle}\"\n"
                + "printf '\\033]7777;HINT:%s\\007' \"$ARG\"\n";
            writeExec(new File(binDir, "hint"), hintScript);

            // 2. Portable termux-api, rish, saf-bridge adapted from res/raw to resolve /tmp when inside PRoot
            writePortableFromRaw(context, R.raw.termux_api, new File(binDir, "termux-api"));
            writePortableFromRaw(context, R.raw.rish, new File(binDir, "rish"));
            writePortableFromRaw(context, R.raw.saf_bridge, new File(binDir, "saf-bridge"));

            // 3. Portable core termux-* CLI entrypoints (POSIX sh -> /opt/termux-studio/bin/termux-api)
            String[][] shims = {
                {"termux-battery-status", "BatteryStatus"},
                {"termux-clipboard-get", "Clipboard"},
                {"termux-clipboard-set", "Clipboard --ez set true"},
                {"termux-toast", "Toast"},
                {"termux-vibrate", "Vibrate"},
                {"termux-torch", "Torch"},
                {"termux-volume", "Volume"},
                {"termux-brightness", "Brightness"},
                {"termux-audio-info", "AudioInfo"},
                {"termux-wifi-connectioninfo", "WifiConnectionInfo"},
                {"termux-wifi-scaninfo", "WifiScanInfo"},
                {"termux-notification", "Notification"},
                {"termux-notification-list", "NotificationList"},
                {"termux-notification-remove", "NotificationRemove"},
                {"termux-location", "Location"},
                {"termux-sensor", "Sensor"},
                {"termux-camera-info", "CameraInfo"},
                {"termux-tts-speak", "TextToSpeech"},
                {"termux-telephony-deviceinfo", "TelephonyDeviceInfo"},
                {"termux-usb", "Usb"}
            };
            for (String[] entry : shims) {
                String script = "#!/bin/sh\n"
                    + "if [ -x /opt/termux-studio/bin/termux-api ]; then\n"
                    + "  exec /opt/termux-studio/bin/termux-api " + entry[1] + " \"$@\"\n"
                    + "elif [ -x \"" + TermuxConstants.TERMUX_LIBEXEC_PREFIX_DIR_PATH + "/termux-api\" ]; then\n"
                    + "  exec \"" + TermuxConstants.TERMUX_LIBEXEC_PREFIX_DIR_PATH + "/termux-api\" " + entry[1] + " \"$@\"\n"
                    + "fi\n"
                    + "echo 'termux-api bridge unavailable' >&2; exit 1\n";
                writeExec(new File(binDir, entry[0]), script);
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed provisioning portable bridge binaries: " + t.getMessage());
        }
    }

    /**
     * Injects Termux Studio's native shell integration into an installed PRoot distro rootfs so
     * OSC 133 (Post-Enter Bold, One-Tap Copy, Native Code Render Engine, AI Copilot), Protective Proxy,
     * Command Auto-Correct, and {@code /opt/termux-studio/bin} work automatically upon login.
     */
    public static void prepareDistroEnvironment(@NonNull Context context, @NonNull String distro) {
        if (!StudioPrefsManager.isSupportedDistro(distro)) return;
        try {
            provisionPortableBridgeBinaries(context);
            syncProxyEnvFile(context);
            syncAutoCorrectFlagFile(context);

            File rootfs = findDistroRootfs(distro);
            if (rootfs == null || !rootfs.isDirectory()) return;

            File etcDir = new File(rootfs, "etc");
            if (!etcDir.isDirectory()) return;

            File profileD = new File(etcDir, "profile.d");
            if (!profileD.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                profileD.mkdirs();
            }

            File envScript = new File(profileD, "studio_native_env.sh");
            String script = buildDistroNativeEnvScript(distro);
            StudioBridgeSupport.writeFile(envScript, script.getBytes(StandardCharsets.UTF_8), 0644);

            // Ensure interactive non-login bash shells (Debian/Ubuntu) and POSIX login shells (Alpine) load it
            ensureSourced(new File(etcDir, "bash.bashrc"), "/etc/profile.d/studio_native_env.sh");
            ensureSourced(new File(etcDir, "profile"), "/etc/profile.d/studio_native_env.sh");
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed preparing distro environment for " + distro + ": " + t.getMessage());
        }
    }

    /**
     * Returns the rootfs directory of an installed distro. proot-distro 5.x stores containers in
     * {@code var/lib/proot-distro/containers/<name>/rootfs}; older releases used
     * {@code var/lib/proot-distro/installed-rootfs/<name>}. Both layouts are supported.
     */
    @Nullable
    public static File findDistroRootfs(@NonNull String distro) {
        File r1 = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH
            + "/var/lib/proot-distro/containers/" + distro + "/rootfs");
        if (r1.isDirectory()) return r1;
        File r2 = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH
            + "/var/lib/proot-distro/installed-rootfs/" + distro);
        if (r2.isDirectory()) return r2;
        return null;
    }

    /**
     * Cheap, ABI-independent check whether {@code distro} has a complete rootfs. Avoids following
     * absolute symlinks such as Alpine's {@code /bin/sh -> /bin/busybox}, which resolve against the
     * host filesystem from the app process.
     */
    public static boolean isDistroInstalled(@Nullable String distro) {
        if (distro == null || distro.isEmpty()) return false;
        try {
            File rootfs = findDistroRootfs(distro.toLowerCase(java.util.Locale.ROOT));
            if (rootfs == null) return false;
            return new File(rootfs, "etc/os-release").isFile()
                && new File(rootfs, "bin").exists()
                && new File(rootfs, "usr").isDirectory();
        } catch (Throwable t) {
            return false;
        }
    }

    private static void ensureSourced(@NonNull File rcFile, @NonNull String targetScript) {
        if (!rcFile.isFile()) return;
        try {
            String existing = readTextFile(rcFile);
            if (existing.contains(PROFILE_MARKER_START)) return;
            String block = "\n" + PROFILE_MARKER_START + "\n"
                + "[ -r \"" + targetScript + "\" ] && . \"" + targetScript + "\"\n"
                + PROFILE_MARKER_END + "\n";
            try (FileOutputStream fos = new FileOutputStream(rcFile, true)) {
                fos.write(block.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    @NonNull
    private static String buildDistroNativeEnvScript(@NonNull String distro) {
        return "# Termux Studio Native Cross-Environment Integration (" + distro + ")\n"
            + "# Auto-managed by " + TermuxConstants.TERMUX_PACKAGE_NAME + " StudioEnvironmentBridge\n"
            + "export STUDIO_ENV='" + distro + "'\n"
            + "export TMPDIR='/tmp'\n"
            + "if [ -d '/opt/termux-studio/bin' ]; then\n"
            + "  case \":$PATH:\" in\n"
            + "    *\":/opt/termux-studio/bin:\"*) ;;\n"
            + "    *) export PATH=\"/opt/termux-studio/bin:$PATH\" ;;\n"
            + "  esac\n"
            + "fi\n"
            + "# Live Protective Proxy env sync from shared /tmp\n"
            + "[ -r /tmp/.studio_proxy_env ] && . /tmp/.studio_proxy_env\n"
            + "# Interactive shell hooks: OSC 133 markers + Command Auto-Correct\n"
            + "case \"$-\" in *i*)\n"
            + "  if [ -n \"$BASH_VERSION\" ]; then\n"
            + "    if [ -z \"$_STUDIO_DISTRO_OSC_INIT\" ]; then\n"
            + "      _STUDIO_DISTRO_OSC_INIT=1\n"
            + "      _studio_in_cmd=0\n"
            + "      _studio_preexec() {\n"
            + "        [ \"$_studio_in_cmd\" = \"0\" ] || return\n"
            + "        case \"$BASH_COMMAND\" in _studio_precmd*|*PROMPT_COMMAND*) return ;; esac\n"
            + "        _studio_in_cmd=1\n"
            + "        printf '\\033]133;C\\007'\n"
            + "      }\n"
            + "      _studio_precmd() {\n"
            + "        local rc=$?\n"
            + "        [ -r /tmp/.studio_proxy_env ] && . /tmp/.studio_proxy_env\n"
            + "        if [ \"$_studio_in_cmd\" = \"1\" ]; then\n"
            + "          printf '\\033]133;D;%d\\007' \"$rc\"\n"
            + "          _studio_in_cmd=0\n"
            + "        fi\n"
            + "        case \"$PS1\" in\n"
            + "          *'133;B'*) ;;\n"
            + "          *) PS1=\"\\[\\033]133;A\\007\\]${PS1}\\[\\033]133;B\\007\\]\" ;;\n"
            + "        esac\n"
            + "      }\n"
            + "      trap '_studio_preexec' DEBUG\n"
            + "      case \"$PROMPT_COMMAND\" in\n"
            + "        *_studio_precmd*) ;;\n"
            + "        '') PROMPT_COMMAND='_studio_precmd' ;;\n"
            + "        *) PROMPT_COMMAND=\"_studio_precmd; $PROMPT_COMMAND\" ;;\n"
            + "      esac\n"
            + "      # Command Auto-Correct mirror (controlled live by /tmp/.studio_autocorrect_enabled)\n"
            + "      [ -f /tmp/.studio_autocorrect_enabled ] && shopt -s cdspell 2>/dev/null\n"
            + "      command_not_found_handle() {\n"
            + "        local cmd=\"$1\"; shift\n"
            + "        if [ ! -f /tmp/.studio_autocorrect_enabled ] || [ ${#cmd} -lt 2 ] || [ ${#cmd} -gt 24 ]; then\n"
            + "          printf 'bash: %s: command not found\\n' \"$cmd\" >&2; return 127\n"
            + "        fi\n"
            + "        local best=\"\"\n"
            + "        if command -v python3 >/dev/null 2>&1; then\n"
            + "          best=$(python3 -c 'import sys,difflib; c=sys.argv[1]; m=difflib.get_close_matches(c, set(sys.stdin.read().split()), n=1, cutoff=0.72); print(m[0] if m else \"\")' \"$cmd\" <<EOF\n"
            + "$(compgen -c 2>/dev/null)\n"
            + "EOF\n"
            + "          )\n"
            + "        fi\n"
            + "        if [ -n \"$best\" ] && [ \"$best\" != \"$cmd\" ]; then\n"
            + "          printf '\\033[2m[auto-correct] %s -> %s\\033[0m\\n' \"$cmd\" \"$best\" >&2\n"
            + "          \"$best\" \"$@\"\n"
            + "          return $?\n"
            + "        fi\n"
            + "        printf 'bash: %s: command not found\\n' \"$cmd\" >&2\n"
            + "        return 127\n"
            + "      }\n"
            + "    fi\n"
            + "  else\n"
            + "    # POSIX sh / Alpine ash OSC 133;A/B prompt wrapping\n"
            + "    case \"$PS1\" in\n"
            + "      *'133;B'*) ;;\n"
            + "      *) PS1=$(printf '\\033]133;A\\007%s\\033]133;B\\007' \"${PS1:-$ }\") ;;\n"
            + "    esac\n"
            + "  fi\n"
            + ";; esac\n";
    }

    private static void writePortableFromRaw(@NonNull Context context, int rawResId, @NonNull File target) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (InputStream in = context.getResources().openRawResource(rawResId)) {
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) != -1) buffer.write(chunk, 0, n);
        }
        String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8)
            .replace("\r\n", "\n")
            .replace("\r", "\n");
        // Make shebang and TMPDIR portable across Termux, Debian, Ubuntu, and Alpine
        String bashShebang = "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash";
        String shShebang = "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/sh";
        if (text.startsWith(bashShebang)) {
            text = "#!/usr/bin/env bash" + text.substring(bashShebang.length());
        } else if (text.startsWith("#!/data/data/com.termux/files/usr/bin/bash")) {
            text = "#!/usr/bin/env bash" + text.substring("#!/data/data/com.termux/files/usr/bin/bash".length());
        } else if (text.startsWith(shShebang)) {
            text = "#!/bin/sh" + text.substring(shShebang.length());
        } else if (text.startsWith("#!/data/data/com.termux/files/usr/bin/sh")) {
            text = "#!/bin/sh" + text.substring("#!/data/data/com.termux/files/usr/bin/sh".length());
        }
        text = text.replace(
            "export TMPDIR=\"${TMPDIR:-$PREFIX/tmp}\"",
            "if [ -r /tmp/.studio_bridge_token ]; then export TMPDIR=/tmp; else export TMPDIR=\"${TMPDIR:-$PREFIX/tmp}\"; fi"
        );
        writeExec(target, text);
    }

    private static void writeExec(@NonNull File target, @NonNull String content) {
        StudioBridgeSupport.writeFile(target, content.getBytes(StandardCharsets.UTF_8), 0755);
    }

    @NonNull
    private static String readTextFile(@NonNull File file) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
