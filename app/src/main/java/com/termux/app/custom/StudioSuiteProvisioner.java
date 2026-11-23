package com.termux.app.custom;

import android.content.Context;

import androidx.annotation.NonNull;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class StudioSuiteProvisioner {

    private static final String LOG_TAG = "StudioSuiteProvisioner";
    private static final long ASYNC_COALESCE_WINDOW_MS = 2_000L;

    private static final ExecutorService sProvisionExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "StudioSuiteProvisioner");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean sProvisionQueued = new AtomicBoolean(false);
    private static volatile long sLastProvisionCompletedMs = 0L;

    private StudioSuiteProvisioner() {}

    /**
     * Runs {@link #ensureAllScriptsAndHooks(Context)} off the UI thread, coalescing rapid bursts
     * during app/service startup so boot opens cleanly without redundant disk writes.
     */
    public static void ensureAllScriptsAndHooksAsync(@NonNull Context context) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (sLastProvisionCompletedMs > 0L && (now - sLastProvisionCompletedMs) < ASYNC_COALESCE_WINDOW_MS) {
            return;
        }
        if (!sProvisionQueued.compareAndSet(false, true)) {
            return;
        }
        final Context appContext = context.getApplicationContext();
        sProvisionExecutor.execute(() -> {
            try {
                ensureAllScriptsAndHooks(appContext);
                sLastProvisionCompletedMs = android.os.SystemClock.elapsedRealtime();
            } finally {
                sProvisionQueued.set(false);
            }
        });
    }

    public static void ensureAllScriptsAndHooks(@NonNull Context context) {
        try {
            if (!new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg").exists()) {
                return;
            }
            File binDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin");
            if (!binDir.isDirectory()) {
                return;
            }

            writeScript(new File(binDir, "studio-install-basics"), getInstallBasicsScript());
            writeScript(new File(binDir, "termux-x11"), getNativeTermuxX11Script(context));
            writeScript(new File(binDir, "termux-x11-preference"), getNativeTermuxX11PreferenceScript(context));
            writeScript(new File(binDir, "start-gui"), getStartGuiScript());
            writeScript(new File(binDir, "stop-gui"), getStopGuiScript());
            writeScript(new File(binDir, "tsu"), getTsuScript());
            writeScript(new File(binDir, "sudo"), getSudoScript());

            DistroLaunchScript.write(context);
            StudioBootstrapProvisioner.saveThemeAccentEnv(context);
            setupBashrcHook();
            StudioEnvironmentBridge.syncAllEnvironments(context);
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to provision studio scripts and hooks", t);
        }
    }

    private static void writeScript(File scriptFile, String content) throws Exception {
        byte[] desired = content.replace("\r\n", "\n").replace("\r", "\n").getBytes(StandardCharsets.UTF_8);
        if (scriptFile.isFile() && scriptFile.length() == desired.length && sameContent(scriptFile, desired)) {
            if (!scriptFile.canExecute()) {
                scriptFile.setExecutable(true, false);
            }
            return;
        }
        try (OutputStream out = new FileOutputStream(scriptFile, false)) {
            out.write(desired);
        }
        scriptFile.setExecutable(true, false);
        scriptFile.setReadable(true, false);
        scriptFile.setWritable(true, false);
    }

    private static boolean sameContent(File file, byte[] expected) {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] actual = new byte[expected.length];
            int off = 0;
            while (off < actual.length) {
                int n = in.read(actual, off, actual.length - off);
                if (n == -1) return false;
                off += n;
            }
            return Arrays.equals(actual, expected);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setupBashrcHook() {
        StudioBootstrapProvisioner.setupBashBashrc();
    }

    private static String getNativeTermuxX11Script(@NonNull Context context) {
        String apkPath = "";
        String nativeLibDir = "";
        try {
            if (context.getApplicationInfo() != null) {
                if (context.getApplicationInfo().sourceDir != null) apkPath = context.getApplicationInfo().sourceDir;
                if (context.getApplicationInfo().nativeLibraryDir != null) nativeLibDir = context.getApplicationInfo().nativeLibraryDir;
            }
        } catch (Throwable ignored) {}
        return "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
            "export PREFIX=\"${PREFIX:-" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "}\"\n" +
            "export TMPDIR=\"${TMPDIR:-$PREFIX/tmp}\"\n" +
            "mkdir -p \"$TMPDIR\"\n" +
            "if [ -z \"$XKB_CONFIG_ROOT\" ]; then\n" +
            "  if [ -d \"$PREFIX/share/X11/xkb\" ]; then\n" +
            "    export XKB_CONFIG_ROOT=\"$PREFIX/share/X11/xkb\"\n" +
            "  else\n" +
            "    for xkb_cand in \"$PREFIX\"/var/lib/proot-distro/containers/*/rootfs/usr/share/X11/xkb \"$PREFIX\"/var/lib/proot-distro/installed-rootfs/*/usr/share/X11/xkb; do\n" +
            "      if [ -d \"$xkb_cand\" ]; then export XKB_CONFIG_ROOT=\"$xkb_cand\"; break; fi\n" +
            "    done\n" +
            "  fi\n" +
            "fi\n" +
            "APK_PATH=\"" + apkPath + "\"\n" +
            "if [ ! -f \"$APK_PATH\" ]; then\n" +
            "  APK_PATH=\"$(pm path " + TermuxConstants.TERMUX_PACKAGE_NAME + " 2>/dev/null | head -n1 | cut -d: -f2)\"\n" +
            "fi\n" +
            "NATIVE_DIR=\"" + nativeLibDir + "\"\n" +
            "if [ -n \"$NATIVE_DIR\" ] && [ -f \"$NATIVE_DIR/libXlorie.so\" ]; then\n" +
            "  export TERMUX_X11_NATIVE_LIB=\"$NATIVE_DIR/libXlorie.so\"\n" +
            "fi\n" +
            "unset LD_PRELOAD\n" +
            "export CLASSPATH=\"$APK_PATH\"\n" +
            "exec /system/bin/app_process / com.termux.x11.CmdEntryPoint \"$@\"\n";
    }

    private static String getNativeTermuxX11PreferenceScript(@NonNull Context context) {
        String apkPath = "";
        try {
            if (context.getApplicationInfo() != null && context.getApplicationInfo().sourceDir != null) {
                apkPath = context.getApplicationInfo().sourceDir;
            }
        } catch (Throwable ignored) {}
        return "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
            "APK_PATH=\"" + apkPath + "\"\n" +
            "if [ ! -f \"$APK_PATH\" ]; then\n" +
            "  APK_PATH=\"$(pm path " + TermuxConstants.TERMUX_PACKAGE_NAME + " 2>/dev/null | head -n1 | cut -d: -f2)\"\n" +
            "fi\n" +
            "unset LD_PRELOAD\n" +
            "export CLASSPATH=\"$APK_PATH\"\n" +
            "exec /system/bin/app_process / com.termux.x11.LoriePreferences \"$@\"\n";
    }

    private static String getInstallBasicsScript() {
        return "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
            "export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "\"\n" +
            "export HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\"\n" +
            "export PATH=\"$PREFIX/bin:$PATH\"\n" +
            "\n" +
            "MARKER=\"$HOME/.studio_suite_installed\"\n" +
            "if [ \"$1\" != \"--force\" ] && [ -f \"$MARKER\" ]; then\n" +
            "  exit 0\n" +
            "fi\n" +
            "\n" +
            "clear\n" +
            "echo \"==========================================\"\n" +
            "echo \" === Installing Beginner's Toolbox ===\"\n" +
            "echo \"==========================================\"\n" +
            "\n" +
            "export DEBIAN_FRONTEND=noninteractive\n" +
            "echo \"[1/5] Updating base repositories...\"\n" +
            "apt-get update -y --allow-releaseinfo-change || true\n" +
            "\n" +
            "echo \"[2/5] Installing Beginner's Toolkit, Python, Node, Dev & System Tools...\"\n" +
            "apt-get install -y --fix-missing -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" \\\n" +
            "  apt bash bzip2 ca-certificates coreutils curl dash diffutils dos2unix dpkg ed findutils gawk gpgv grep gzip inetutils less libcurl libngtcp2 libnghttp3 libnghttp2 lsof nano ncurses ncurses-utils net-tools openssl patch procps psmisc readline sed tar termux-am termux-am-socket termux-exec termux-keyring termux-licenses termux-tools unbound unzip util-linux xz-utils zip zlib zstd pv moreutils tree file which man libarchive p7zip pigz pbzip2 pixz lz4 brotli cpio \\\n" +
            "  python python-pip python-setuptools python-tkinter nodejs-lts clang cmake make ninja pkg-config autoconf automake binutils git gh sqlite jq yq gdb valgrind strace ltrace golang rust cargo ruby perl php lua54 openjdk-17 kotlin m4 bison flex gettext libtool patchutils subversion mercurial doxygen ctags cscope shellcheck swig meson \\\n" +
            "  zsh fish micro vim neovim emacs tmux screen ripgrep fd fzf bat eza htop btop glances ncdu fastfetch neofetch rsync openssh wget aria2 axel curlftpfs rclone restic duf dust procs sd choose delta lazygit yazi ranger mc nnn \\\n" +
            "  tor torsocks obfs4proxy nyx privoxy dnscrypt-proxy proxychains-ng wireguard-tools iproute2 dnsutils nmap netcat-openbsd socat openssl-tool mtr traceroute whois tcpdump wireshark-cli tshark iperf3 ethtool bridge-utils mptcpd masscan nikto hydra sqlmap john hashcat aircrack-ng snmp nghttp2 httpie curlie \\\n" +
            "  termux-api proot proot-distro android-tools \\\n" +
            "  xkeyboard-config xorg-xauth xfce4 xfce4-terminal dbus mesa virglrenderer-android pulseaudio \\\n" +
            "  libffi libxml2 libxslt libyaml libzmq libev libuv libevent openjpeg libjpeg-turbo libpng webp optipng pngquant gifsicle ffmpeg sox flac opus-tools lame mpv graphviz imagemagick poppler tesseract p11-kit gnupg pinentry gpgme keychain pass samba nfs-utils cifs-utils sshfs davfs2 fuse2 fuse3 parted e2fsprogs dosfstools ntfs-3g fdisk gdisk hdparm smartmontools lm-sensors || true\n" +
            "\n" +
            "echo \"[3/5] Upgrading pip & essential build tools...\"\n" +
            "pip install --upgrade pip setuptools wheel || true\n" +
            "\n" +
            "echo \"[4/5] Enabling x11-repo & installing XFCE4 Desktop + MESA...\"\n" +
            "apt-get install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" x11-repo || true\n" +
            "apt-get update -y || true\n" +
            "apt-get install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" \\\n" +
            "  xkeyboard-config xorg-xauth xfce4 xfce4-terminal dbus mesa virglrenderer-android || true\n" +
            "\n" +
            "echo \"[5/5] Setting up Termux:Boot startup directory...\"\n" +
            "BOOT_DIR=\"$HOME/.termux/boot\"\n" +
            "mkdir -p \"$BOOT_DIR\"\n" +
            "STARTER_SCRIPT=\"$BOOT_DIR/00-studio-startup.sh\"\n" +
            "if [ ! -f \"$STARTER_SCRIPT\" ]; then\n" +
            "  cat << 'EOF' > \"$STARTER_SCRIPT\"\n" +
            "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
            "# Termux Studio Boot Script — Runs automatically when device boots\n" +
            "# Example: uncomment below to start sshd automatically\n" +
            "# sshd\n" +
            "EOF\n" +
            "  chmod +x \"$STARTER_SCRIPT\"\n" +
            "fi\n" +
            "\n" +
            "date > \"$MARKER\"\n" +
            "echo \"==========================================\"\n" +
            "echo \" === Beginner's Toolbox Ready! ===\"\n" +
            "echo \"==========================================\"\n";
    }

    private static String getStartGuiScript() {
        return "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
            "export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "\"\n" +
            "export HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\"\n" +
            "export PATH=\"$PREFIX/bin:$PATH\"\n" +
            "\n" +
            "if ! command -v xfce4-session >/dev/null 2>&1 || [ ! -d \"$PREFIX/share/X11/xkb\" ]; then\n" +
            "  echo \"[Studio GUI] Installing XFCE4 Desktop & X11 packages...\"\n" +
            "  export DEBIAN_FRONTEND=noninteractive\n" +
            "  apt-get install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" x11-repo || true\n" +
            "  apt-get update -y || true\n" +
            "  apt-get install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" \\\n" +
            "    xkeyboard-config xorg-xauth xfce4 xfce4-terminal dbus mesa virglrenderer-android || true\n" +
            "fi\n" +
            "\n" +
            "export DISPLAY=:0\n" +
            "export PULSE_SERVER=127.0.0.1\n" +
            "export GALLIUM_DRIVER=virpipe\n" +
            "export MESA_GL_VERSION_OVERRIDE=4.0\n" +
            "\n" +
            "if command -v virgl_test_server_android >/dev/null 2>&1; then\n" +
            "  pkill -f '[v]irgl_test_server_android' >/dev/null 2>&1 || true\n" +
            "  virgl_test_server_android &\n" +
            "fi\n" +
            "\n" +
            "pkill -f '[c]om\\.termux\\.x11\\.CmdEntryPoint' >/dev/null 2>&1 || true\n" +
            "termux-x11 :0 -xstartup \"dbus-launch --exit-with-session xfce4-session\" &\n" +
            "sleep 1\n" +
            "am start --user 0 -n " + TermuxConstants.TERMUX_PACKAGE_NAME + "/com.termux.x11.MainActivity >/dev/null 2>&1 || true\n" +
            "echo \"[Studio GUI] Native XFCE4 & X11 started on DISPLAY=:0\"\n";
    }

    private static String getStopGuiScript() {
        return "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
            "pkill -f '[x]fce4-session' >/dev/null 2>&1 || true\n" +
            "pkill -f '[c]om\\.termux\\.x11\\.CmdEntryPoint' >/dev/null 2>&1 || true\n" +
            "pkill -f '[t]ermux-x11' >/dev/null 2>&1 || true\n" +
            "pkill -f '[v]irgl_test_server_android' >/dev/null 2>&1 || true\n" +
            "echo \"[Studio GUI] Stopped XFCE4, Native X11 & virgl server.\"\n";
    }

    private static String getTsuScript() {
        return "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
            "export PREFIX=\"${PREFIX:-" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "}\"\n" +
            "export HOME=\"${HOME:-" + TermuxConstants.TERMUX_HOME_DIR_PATH + "}\"\n" +
            "export PATH=\"$PREFIX/bin:$PATH\"\n" +
            "\n" +
            "ADB_MODE=0\n" +
            "case \"$1\" in\n" +
            "  --adb|--shell)\n" +
            "    ADB_MODE=1\n" +
            "    shift\n" +
            "    ;;\n" +
            "esac\n" +
            "\n" +
            "if [ \"$ADB_MODE\" -eq 1 ]; then\n" +
            "  if command -v adb-su >/dev/null 2>&1; then exec adb-su \"$@\";\n" +
            "  elif command -v rish >/dev/null 2>&1; then exec rish \"$@\";\n" +
            "  else echo \"tsu: --adb requested but adb-su/rish bridge is unavailable.\" >&2; exit 1; fi\n" +
            "fi\n" +
            "\n" +
            "for cand in /system/bin/su /system/xbin/su /sbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su; do\n" +
            "  if [ -x \"$cand\" ]; then exec \"$cand\" \"$@\"; fi\n" +
            "done\n" +
            "\n" +
            "IS_INSIDE_PROOT=0\n" +
            "if [ -n \"$PROOT_TMP_DIR\" ] || { [ -f /proc/self/status ] && grep -q 'TracerPid:[[:space:]]*[1-9]' /proc/self/status 2>/dev/null; }; then\n" +
            "  IS_INSIDE_PROOT=1\n" +
            "fi\n" +
            "\n" +
            "export USER=root\n" +
            "export LOGNAME=root\n" +
            "export PS1='\\[\\e[1;31m\\]#\\[\\e[0m\\] '\n" +
            "\n" +
            "if [ \"$1\" = \"-c\" ]; then\n" +
            "  shift\n" +
            "  if [ \"$IS_INSIDE_PROOT\" -eq 1 ]; then\n" +
            "    command -v fakeroot >/dev/null 2>&1 && exec fakeroot -- \"$PREFIX/bin/bash\" -c \"$*\" || exec \"$PREFIX/bin/bash\" -c \"$*\"\n" +
            "  else\n" +
            "    command -v proot >/dev/null 2>&1 && exec proot -0 \"$PREFIX/bin/bash\" -c \"$*\" || exec fakeroot -- \"$PREFIX/bin/bash\" -c \"$*\"\n" +
            "  fi\n" +
            "elif [ $# -gt 0 ]; then\n" +
            "  if [ \"$IS_INSIDE_PROOT\" -eq 1 ]; then\n" +
            "    command -v fakeroot >/dev/null 2>&1 && exec fakeroot -- \"$@\" || exec \"$@\"\n" +
            "  else\n" +
            "    command -v proot >/dev/null 2>&1 && exec proot -0 \"$@\" || exec fakeroot -- \"$@\"\n" +
            "  fi\n" +
            "else\n" +
            "  if [ \"$IS_INSIDE_PROOT\" -eq 1 ]; then\n" +
            "    command -v fakeroot >/dev/null 2>&1 && exec fakeroot -- \"$PREFIX/bin/bash\" -l || exec \"$PREFIX/bin/bash\" -l\n" +
            "  else\n" +
            "    command -v proot >/dev/null 2>&1 && exec proot -0 \"$PREFIX/bin/bash\" -l || exec fakeroot -- \"$PREFIX/bin/bash\" -l\n" +
            "  fi\n" +
            "fi\n";
    }

    private static String getSudoScript() {
        return "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
            "export PREFIX=\"${PREFIX:-" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "}\"\n" +
            "export HOME=\"${HOME:-" + TermuxConstants.TERMUX_HOME_DIR_PATH + "}\"\n" +
            "export PATH=\"$PREFIX/bin:$PATH\"\n" +
            "\n" +
            "if [ $# -eq 0 ]; then\n" +
            "  echo \"Usage: sudo [-E] [--adb] <command> [args...]\"\n" +
            "  exit 1\n" +
            "fi\n" +
            "\n" +
            "ADB_MODE=0\n" +
            "if [ \"$1\" = \"--adb\" ] || [ \"$1\" = \"--shell\" ]; then\n" +
            "  ADB_MODE=1\n" +
            "  shift\n" +
            "fi\n" +
            "\n" +
            "case \"$1\" in\n" +
            "  pm|cmd|settings|dumpsys|am|logcat|input|svc|dmesg|getprop|setprop)\n" +
            "    ADB_MODE=1\n" +
            "    ;;\n" +
            "esac\n" +
            "\n" +
            "if [ \"$ADB_MODE\" -eq 1 ]; then\n" +
            "  if command -v adb-su >/dev/null 2>&1; then exec adb-su \"$@\";\n" +
            "  elif command -v rish >/dev/null 2>&1; then exec rish \"$@\";\n" +
            "  else echo \"sudo: --adb requested but adb-su/rish bridge is unavailable.\" >&2; exit 1; fi\n" +
            "fi\n" +
            "\n" +
            "for cand in /system/bin/su /system/xbin/su /sbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su; do\n" +
            "  if [ -x \"$cand\" ]; then exec \"$cand\" -c \"$*\"; fi\n" +
            "done\n" +
            "\n" +
            "IS_INSIDE_PROOT=0\n" +
            "if [ -n \"$PROOT_TMP_DIR\" ] || { [ -f /proc/self/status ] && grep -q 'TracerPid:[[:space:]]*[1-9]' /proc/self/status 2>/dev/null; }; then\n" +
            "  IS_INSIDE_PROOT=1\n" +
            "fi\n" +
            "\n" +
            "export USER=root\n" +
            "export LOGNAME=root\n" +
            "\n" +
            "if [ \"$IS_INSIDE_PROOT\" -eq 1 ]; then\n" +
            "  command -v fakeroot >/dev/null 2>&1 && exec fakeroot -- \"$@\" || exec \"$@\"\n" +
            "else\n" +
            "  command -v proot >/dev/null 2>&1 && exec proot -0 \"$@\" || exec fakeroot -- \"$@\"\n" +
            "fi\n";
    }
}
