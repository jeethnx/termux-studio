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

            // 2. Portable termux-api, rish, saf-bridge adapted from res/raw to resolve /tmp inside PRoot
            //    and work seamlessly even in minimal POSIX/BusyBox shells (like Alpine ash without bash).
            writePortableFromRaw(context, R.raw.termux_api, new File(binDir, ".termux-api.bash"));
            writePortableFromRaw(context, R.raw.rish, new File(binDir, ".rish.bash"));
            writePortableFromRaw(context, R.raw.saf_bridge, new File(binDir, ".saf-bridge.bash"));
            writePortableFromRaw(context, R.raw.studio_vault_cli, new File(binDir, "studio-vault-cli"));
            writePortableFromRaw(context, R.raw.studio_renew, new File(binDir, "renew"));
            writePortableFromRaw(context, R.raw.bytemixer, new File(binDir, "bytemixer"));
            writePortableFromRaw(context, R.raw.bytemixer, new File(binDir, "byte-mixer"));
            writePortableFromRaw(context, R.raw.usb_bridge, new File(binDir, "usb-bridge"));
            writePortableFromRaw(context, R.raw.adb_bridge, new File(binDir, "adb-bridge"));
            //noinspection ResultOfMethodCallIgnored
            new File(binDir, "studio-doctor").delete();
            writePortableFromRaw(context, R.raw.studio_tunnel, new File(binDir, "studio-tunnel"));
            writePortableFromRaw(context, R.raw.studio_clip, new File(binDir, "studio-clip"));
            //noinspection ResultOfMethodCallIgnored
            new File(binDir, "nfc-bridge").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(binDir, "studio-nfc").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(binDir, "hw-bridge").delete();
            writePortableFromRaw(context, R.raw.studio_vault_flag, new File(binDir, ".studio_vault_flag.sh"));
            writeExec(new File(binDir, "termux-api"), buildPortableTermuxApiEntrypoint());
            writeExec(new File(binDir, "rish"), buildPortableRishEntrypoint());
            writeExec(new File(binDir, "saf-bridge"), buildPortableSafBridgeEntrypoint());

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
                {"termux-wifi-enable", "WifiEnable"},
                {"termux-notification", "Notification"},
                {"termux-notification-list", "NotificationList"},
                {"termux-notification-remove", "NotificationRemove"},
                {"termux-notification-channel", "NotificationChannel"},
                {"termux-location", "Location"},
                {"termux-sensor", "Sensor"},
                {"termux-camera-info", "CameraInfo"},
                {"termux-camera-photo", "CameraPhoto"},
                {"termux-tts-engines", "TextToSpeech --es engine LIST_AVAILABLE"},
                {"termux-tts-speak", "TextToSpeech"},
                {"termux-telephony-deviceinfo", "TelephonyDeviceInfo"},
                {"termux-telephony-cellinfo", "TelephonyCellInfo"},
                {"termux-telephony-call", "TelephonyCall"},
                {"termux-contact-list", "ContactList"},
                {"termux-sms-list", "SmsList"},
                {"termux-call-log", "CallLog"},
                {"termux-media-player", "MediaPlayer"},
                {"termux-media-scan", "MediaScanner"},
                {"termux-microphone-record", "MicRecorder"},
                {"termux-download", "Download"},
                {"termux-wallpaper", "Wallpaper"},
                {"termux-share", "Share"},
                {"termux-infrared-frequencies", "InfraredFrequencies"},
                {"termux-infrared-transmit", "InfraredTransmit"},
                {"termux-fingerprint", "Fingerprint"},
                {"termux-dialog", "Dialog"},
                {"termux-speech-to-text", "SpeechToText"},
                {"termux-storage-get", "StorageGet"},
                {"termux-keystore", "Keystore"},
                {"termux-job-scheduler", "JobScheduler"},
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

            // Set /etc/hostname to the distro environment name (e.g. debian, ubuntu, alpine) instead of localhost
            StudioBridgeSupport.writeFile(new File(etcDir, "hostname"), (distro + "\n").getBytes(StandardCharsets.UTF_8), 0644);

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
     * Returns {@code true} when the host device is {@code x86_64} with a memory page size larger
     * than 4 KB (such as Android 15/16+ 16 KB page-size emulators/devices). Standard {@code x86_64}
     * Linux distro OCI images use 4 KB ELF segment alignment and fail to map {@code libc.so.6} /
     * {@code ld-musl}, whereas {@code aarch64} OCI images use 64 KB segment alignment and run
     * cleanly under {@code proot-distro} + {@code qemu-user-aarch64}.
     */
    public static boolean needsArm64EmulationFor16kX86() {
        try {
            String primaryAbi = (android.os.Build.SUPPORTED_ABIS != null && android.os.Build.SUPPORTED_ABIS.length > 0)
                ? android.os.Build.SUPPORTED_ABIS[0] : "";
            if (!"x86_64".equalsIgnoreCase(primaryAbi)) {
                return false;
            }
            long pageSize = android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE);
            return pageSize > 4096L;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Cheap, ABI-aware check whether {@code distro} has a complete, runnable rootfs. Avoids
     * following absolute symlinks such as Alpine's {@code /bin/sh -> /bin/busybox}, and on 16 KB
     * {@code x86_64} hosts verifies the container uses {@code aarch64} + {@code qemu-aarch64} so
     * any legacy 4 KB {@code x86_64} container is transparently upgraded.
     */
    public static boolean isDistroInstalled(@Nullable String distro) {
        if (distro == null || distro.isEmpty()) return false;
        try {
            String id = distro.toLowerCase(java.util.Locale.ROOT);
            File rootfs = findDistroRootfs(id);
            if (rootfs == null) return false;
            boolean filesOk = new File(rootfs, "etc/os-release").isFile()
                && new File(rootfs, "bin").exists()
                && new File(rootfs, "usr").isDirectory();
            if (!filesOk) return false;
            if (needsArm64EmulationFor16kX86()) {
                File qemu = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "qemu-aarch64");
                if (!qemu.canExecute()) return false;
                File manifest = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH
                    + "/var/lib/proot-distro/containers/" + id + "/manifest.json");
                if (!manifest.isFile()) return false;
                String json = readTextFile(manifest);
                if (!json.contains("aarch64") && !json.contains("arm64")) {
                    return false;
                }
            }
            return true;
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
            + "export HOSTNAME='" + distro + "'\n"
            + "export TMPDIR='/tmp'\n"
            + "export DISPLAY=\"${DISPLAY:-:0}\"\n"
            + "export PULSE_SERVER=\"${PULSE_SERVER:-127.0.0.1}\"\n"
            + "if [ -d '/opt/termux-studio/bin' ]; then\n"
            + "  case \":$PATH:\" in\n"
            + "    *\":/opt/termux-studio/bin:\"*) ;;\n"
            + "    *) export PATH=\"/opt/termux-studio/bin:$PATH\" ;;\n"
            + "  esac\n"
            + "fi\n"
            + "# Live Protective Proxy env sync from shared /tmp\n"
            + "[ -r /tmp/.studio_proxy_env ] && . /tmp/.studio_proxy_env\n"
            + "# Interactive shell hooks: user@" + distro + " prompt + OSC 133 markers + Vault -v + Command Auto-Correct\n"
            + "case \"$-\" in *i*)\n"
            + "  if [ -n \"$BASH_VERSION\" ]; then\n"
            + "    [ -r /opt/termux-studio/bin/.studio_vault_flag.sh ] && . /opt/termux-studio/bin/.studio_vault_flag.sh\n"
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
            + "        PS1=\"\\[\\033]133;A\\007\\]\\u@" + distro + ":\\w\\$ \\[\\033]133;B\\007\\]\"\n"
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
            + "    # POSIX sh / Alpine ash: user@" + distro + " prompt + OSC 133;A/B wrapping\n"
            + "    _studio_u=$(id -un 2>/dev/null || echo \"${USER:-root}\")\n"
            + "    _studio_sig='$'\n"
            + "    [ \"$(id -u 2>/dev/null)\" = \"0\" ] && _studio_sig='#'\n"
            + "    PS1=$(printf '\\033]133;A\\007%s@" + distro + ":\\w%s \\033]133;B\\007' \"$_studio_u\" \"$_studio_sig\")\n"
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
        text = text.replace(
            "PORT_FILE=\"$PREFIX_DIR/tmp/.saf_port\"\nTOKEN_FILE=\"$PREFIX_DIR/tmp/.studio_bridge_token\"",
            "if [ -r /tmp/.studio_bridge_token ]; then _SAF_TMP=/tmp; else _SAF_TMP=\"${TMPDIR:-$PREFIX_DIR/tmp}\"; fi\nPORT_FILE=\"$_SAF_TMP/.saf_port\"\nTOKEN_FILE=\"$_SAF_TMP/.studio_bridge_token\""
        );
        writeExec(target, text);
    }

    @NonNull
    private static String buildPortableTermuxApiEntrypoint() {
        return "#!/bin/sh\n"
            + "if command -v bash >/dev/null 2>&1 && [ -r /opt/termux-studio/bin/.termux-api.bash ]; then\n"
            + "  exec bash /opt/termux-studio/bin/.termux-api.bash \"$@\"\n"
            + "fi\n"
            + "# POSIX / BusyBox fallback (Alpine ash without bash)\n"
            + "if [ -r /tmp/.studio_bridge_token ]; then TMP_B=/tmp; else TMP_B=\"${TMPDIR:-" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "}\"; fi\n"
            + "PORT_FILE=\"$TMP_B/.termux_api_port\"\n"
            + "TOKEN_FILE=\"$TMP_B/.studio_bridge_token\"\n"
            + "[ $# -ge 1 ] || { echo 'Usage: termux-api <ApiMethod> [args...]' >&2; exit 1; }\n"
            + "METHOD=\"$1\"; shift\n"
            + "[ -r \"$PORT_FILE\" ] && [ -r \"$TOKEN_FILE\" ] || { echo 'termux-api: built-in API server not initialized yet' >&2; exit 1; }\n"
            + "PORT=$(cat \"$PORT_FILE\" 2>/dev/null)\n"
            + "TOKEN=$(cat \"$TOKEN_FILE\" 2>/dev/null)\n"
            + "NEEDS_STDIN=0\n"
            + "case \"$METHOD\" in Toast|Notification|SmsSend|TextToSpeech|Share) NEEDS_STDIN=1 ;; Clipboard) case \" $* \" in *' --ez set true '*) NEEDS_STDIN=1 ;; esac ;; esac\n"
            + "REQ_TMP=$(mktemp \"$TMP_B/.tapi_req.XXXXXX\" 2>/dev/null || echo \"$TMP_B/.tapi_req.$$\")\n"
            + "{\n"
            + "  printf 'AUTH %s\\nMETHOD %s\\n' \"$TOKEN\" \"$METHOD\"\n"
            + "  for arg in \"$@\"; do printf 'ARG %s\\n' \"$(printf '%s' \"$arg\" | base64 | tr -d '\\n')\"; done\n"
            + "  if [ \"$NEEDS_STDIN\" -eq 1 ] && [ ! -t 0 ]; then\n"
            + "    SB=$(base64 | tr -d '\\n')\n"
            + "    [ -n \"$SB\" ] && printf 'STDIN_B64 %s\\n' \"$SB\"\n"
            + "  fi\n"
            + "  printf 'RUN\\n'\n"
            + "} > \"$REQ_TMP\"\n"
            + "RESP_TMP=$(mktemp \"$TMP_B/.tapi_resp.XXXXXX\" 2>/dev/null || echo \"$TMP_B/.tapi_resp.$$\")\n"
            + "nc 127.0.0.1 \"$PORT\" < \"$REQ_TMP\" > \"$RESP_TMP\" 2>/dev/null || { rm -f \"$REQ_TMP\" \"$RESP_TMP\"; echo \"termux-api: cannot connect to 127.0.0.1:$PORT\" >&2; exit 1; }\n"
            + "rm -f \"$REQ_TMP\"\n"
            + "EXIT_CODE=0\n"
            + "while IFS= read -r LINE || [ -n \"$LINE\" ]; do\n"
            + "  case \"$LINE\" in\n"
            + "    STDOUT_B64\\ *) P=\"${LINE#STDOUT_B64 }\"; [ -n \"$P\" ] && printf '%s' \"$P\" | base64 -d 2>/dev/null ;;\n"
            + "    STDERR_B64\\ *) P=\"${LINE#STDERR_B64 }\"; [ -n \"$P\" ] && printf '%s' \"$P\" | base64 -d >&2 2>/dev/null ;;\n"
            + "    EXIT\\ *) EXIT_CODE=\"${LINE#EXIT }\"; break ;;\n"
            + "    ERR\\ *) printf 'termux-api: %s\\n' \"${LINE#ERR }\" >&2; EXIT_CODE=1; break ;;\n"
            + "  esac\n"
            + "done < \"$RESP_TMP\"\n"
            + "rm -f \"$RESP_TMP\"\n"
            + "exit \"${EXIT_CODE:-0}\"\n";
    }

    @NonNull
    private static String buildPortableRishEntrypoint() {
        return "#!/bin/sh\n"
            + "for _td in \"$STUDIO_BRIDGE_TMP\" /tmp \"" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "\"; do\n"
            + "  if [ -n \"$_td\" ] && [ -r \"$_td/.studio_native_lib_dir\" ]; then\n"
            + "    _NLIB=$(cat \"$_td/.studio_native_lib_dir\" 2>/dev/null)\n"
            + "    if [ -n \"$_NLIB\" ] && [ -x \"$_NLIB/librish.so\" ]; then\n"
            + "      STUDIO_BRIDGE_TMP=\"$_td\" exec \"$_NLIB/librish.so\" \"$@\"\n"
            + "    fi\n"
            + "  fi\n"
            + "done\n"
            + "if command -v bash >/dev/null 2>&1 && [ -r /opt/termux-studio/bin/.rish.bash ]; then\n"
            + "  exec bash /opt/termux-studio/bin/.rish.bash \"$@\"\n"
            + "fi\n"
            + "if [ -r /tmp/.studio_bridge_token ]; then TMP_B=/tmp; else TMP_B=\"${TMPDIR:-" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH + "}\"; fi\n"
            + "PORT=$(cat \"$TMP_B/.shizuku_port\" 2>/dev/null)\n"
            + "TOKEN=$(cat \"$TMP_B/.studio_bridge_token\" 2>/dev/null)\n"
            + "[ -n \"$PORT\" ] && [ -n \"$TOKEN\" ] || { echo 'rish: bridge not initialized yet' >&2; exit 1; }\n"
            + "if [ \"$1\" = \"--status\" ]; then\n"
            + "  RESP=$(printf 'AUTH %s\\nSTATUS\\n' \"$TOKEN\" | nc 127.0.0.1 \"$PORT\" 2>/dev/null | head -n 1)\n"
            + "  case \"$RESP\" in OK*) printf '%s\\n' \"${RESP#OK }\"; exit 0 ;; ERR*) printf '%s\\n' \"${RESP#ERR }\" >&2; exit 1 ;; *) exit 1 ;; esac\n"
            + "fi\n"
            + "[ \"$1\" = \"-c\" ] && shift\n"
            + "CMD=\"$*\"\n"
            + "[ -n \"$CMD\" ] || { echo 'rish: install bash (apk add bash) for interactive shell, or pass a command (rish -c \"id\")' >&2; exit 1; }\n"
            + "CB=$(printf '%s' \"$CMD\" | base64 | tr -d '\\n')\n"
            + "RESP_TMP=$(mktemp \"$TMP_B/.rish_resp.XXXXXX\" 2>/dev/null || echo \"$TMP_B/.rish_resp.$$\")\n"
            + "printf 'AUTH %s\\nEXEC %s\\n' \"$TOKEN\" \"$CB\" | nc 127.0.0.1 \"$PORT\" > \"$RESP_TMP\" 2>/dev/null\n"
            + "FIRST=1; CODE=0\n"
            + "while IFS= read -r LINE || [ -n \"$LINE\" ]; do\n"
            + "  if [ \"$FIRST\" -eq 1 ]; then FIRST=0; case \"$LINE\" in OK) continue ;; ERR*) echo \"rish: ${LINE#ERR }\" >&2; rm -f \"$RESP_TMP\"; exit 1 ;; esac; fi\n"
            + "  case \"$LINE\" in __ADB_SU_EXIT__=*) CODE=\"${LINE#__ADB_SU_EXIT__=}\"; break ;; *) printf '%s\\n' \"$LINE\" ;; esac\n"
            + "done < \"$RESP_TMP\"\n"
            + "rm -f \"$RESP_TMP\"\n"
            + "exit \"${CODE:-0}\"\n";
    }

    @NonNull
    private static String buildPortableSafBridgeEntrypoint() {
        return "#!/bin/sh\n"
            + "if command -v bash >/dev/null 2>&1 && [ -r /opt/termux-studio/bin/.saf-bridge.bash ]; then\n"
            + "  exec bash /opt/termux-studio/bin/.saf-bridge.bash \"$@\"\n"
            + "fi\n"
            + "echo 'saf-bridge: requires bash inside Alpine (run: apk add bash)' >&2\n"
            + "exit 1\n";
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

    /**
     * Detects whether the given {@link com.termux.terminal.TerminalSession} is currently running
     * inside a Debian, Ubuntu, or Alpine PRoot environment by inspecting its live {@code /proc}
     * process tree (covering HUD switcher, Settings, boot launcher, AND manual
     * {@code proot-distro login <distro>} invocations in bash).
     *
     * @return {@code "debian"}, {@code "ubuntu"}, {@code "alpine"}, or {@code null} when in Native Termux.
     */
    @Nullable
    public static String detectActiveDistroForSession(@Nullable com.termux.terminal.TerminalSession session) {
        if (session == null || !session.isRunning()) return null;
        try {
            int rootPid = session.getPid();
            if (rootPid > 0) {
                String fromProc = detectDistroInProcessSubtree(rootPid);
                if (fromProc != null) return fromProc;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @Nullable
    private static String detectDistroInProcessSubtree(int rootPid) {
        File procDir = new File("/proc");
        String[] entries = procDir.list();
        if (entries == null || entries.length == 0) return null;

        java.util.HashMap<Integer, java.util.List<Integer>> childrenByParent = new java.util.HashMap<>();
        for (String name : entries) {
            if (name == null || name.isEmpty()) continue;
            char c0 = name.charAt(0);
            if (c0 < '0' || c0 > '9') continue;
            int pid;
            try {
                pid = Integer.parseInt(name);
            } catch (NumberFormatException ignored) {
                continue;
            }
            int ppid = readProcPpid(pid);
            if (ppid > 0) {
                java.util.List<Integer> kids = childrenByParent.get(ppid);
                if (kids == null) {
                    kids = new java.util.ArrayList<>(4);
                    childrenByParent.put(ppid, kids);
                }
                kids.add(pid);
            }
        }

        java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
        java.util.HashSet<Integer> visited = new java.util.HashSet<>();
        queue.add(rootPid);
        visited.add(rootPid);

        String matched = null;
        while (!queue.isEmpty()) {
            int pid = queue.poll();
            String cmd = readProcCmdline(pid);
            if (cmd != null && !cmd.isEmpty()) {
                String d = matchDistroFromCmdline(cmd);
                if (d != null) {
                    matched = d;
                }
            }
            java.util.List<Integer> kids = childrenByParent.get(pid);
            if (kids != null) {
                for (int child : kids) {
                    if (visited.add(child)) {
                        queue.add(child);
                    }
                }
            }
        }
        return matched;
    }

    private static int readProcPpid(int pid) {
        File statFile = new File("/proc/" + pid + "/stat");
        byte[] buf = new byte[256];
        int len;
        try (FileInputStream fis = new FileInputStream(statFile)) {
            len = fis.read(buf);
        } catch (Throwable t) {
            return -1;
        }
        if (len <= 0) return -1;
        String s = new String(buf, 0, len, StandardCharsets.US_ASCII);
        int closeParen = s.lastIndexOf(')');
        if (closeParen < 0 || closeParen + 4 >= s.length()) return -1;
        // Format after ')': " <state> <ppid> ..."
        int stateSpace = closeParen + 2;
        int ppidStart = s.indexOf(' ', stateSpace);
        if (ppidStart < 0) return -1;
        ppidStart++;
        int ppidEnd = s.indexOf(' ', ppidStart);
        if (ppidEnd < 0) ppidEnd = s.length();
        try {
            return Integer.parseInt(s.substring(ppidStart, ppidEnd).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @Nullable
    private static String readProcCmdline(int pid) {
        File cmdFile = new File("/proc/" + pid + "/cmdline");
        byte[] buf = new byte[1536];
        int len;
        try (FileInputStream fis = new FileInputStream(cmdFile)) {
            len = fis.read(buf);
        } catch (Throwable t) {
            return null;
        }
        if (len <= 0) return null;
        for (int i = 0; i < len; i++) {
            if (buf[i] == 0) buf[i] = (byte) ' ';
        }
        return new String(buf, 0, len, StandardCharsets.UTF_8).toLowerCase( java.util.Locale.ROOT);
    }

    @Nullable
    private static String matchDistroFromCmdline(@NonNull String lowerCmd) {
        for (String distro : StudioPrefsManager.SUPPORTED_DISTROS) {
            if (lowerCmd.contains("/containers/" + distro + "/")
                || lowerCmd.contains("/installed-rootfs/" + distro)
                || lowerCmd.contains("studio_active_distro=" + distro)
                || lowerCmd.contains("studio_env=" + distro)) {
                return distro;
            }
        }
        if (lowerCmd.contains("proot-distro") || lowerCmd.contains("studio-distro-boot")) {
            String[] tokens = lowerCmd.split("\\s+");
            for (String tok : tokens) {
                for (String distro : StudioPrefsManager.SUPPORTED_DISTROS) {
                    if (distro.equals(tok)) return distro;
                }
            }
        }
        return null;
    }
}
