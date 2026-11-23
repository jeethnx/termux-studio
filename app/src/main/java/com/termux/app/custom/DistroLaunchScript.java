package com.termux.app.custom;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public final class DistroLaunchScript {

    private static final String LOG_TAG = "DistroLaunchScript";

    public static final String SCRIPT_NAME = "studio-distro-boot";
    public static final String COMMON_SCRIPT_NAME = "studio-common.sh";
    public static final String REMOTE_SCRIPT_NAME = "studio-remote-connect.sh";

    private DistroLaunchScript() {}

    @Nullable
    public static File write(@NonNull Context context) {
        try {
            File dpkgBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg");
            if (!dpkgBin.exists()) {
                return null;
            }
            File binDir = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin");
            if (!binDir.isDirectory() && !binDir.mkdirs()) {
                Logger.logWarn(LOG_TAG, "Failed to create " + binDir.getAbsolutePath());
                return null;
            }
            File script = new File(binDir, SCRIPT_NAME);

            String bootScript =
                "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash\n" +
                "export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "\"\n" +
                "export HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\"\n" +
                "export PATH=\"$PREFIX/bin:$PATH\"\n" +
                "export LD_LIBRARY_PATH=\"$PREFIX/lib\"\n" +
                "export DEBIAN_FRONTEND=noninteractive\n" +
                "export TERM=xterm-256color\n" +
                "export PROOT_NO_SECCOMP=1\n" +
                "export PROOT_TMP_DIR=\"$PREFIX/tmp\"\n" +
                "mkdir -p \"$PROOT_TMP_DIR\"\n" +
                "\n" +
                "RAW_ARG=\"$1\"\n" +
                "case \"$RAW_ARG\" in\n" +
                "  \"\"|/*)\n" +
                "    DISTRO=$(tr -d '[:space:]' < \"$HOME/.studio_target_env\" 2>/dev/null)\n" +
                "    ;;\n" +
                "  *)\n" +
                "    DISTRO=$(printf '%s' \"$RAW_ARG\" | tr -d '[:space:]')\n" +
                "    ;;\n" +
                "esac\n" +
                "\n" +
                "case \"$DISTRO\" in\n" +
                "  debian|ubuntu|alpine)\n" +
                "    echo \"[Studio Env] Initializing $DISTRO...\"\n" +
                "    ;;\n" +
                "  *)\n" +
                "    exec \"$PREFIX/bin/login\"\n" +
                "    ;;\n" +
                "esac\n" +
                "\n" +
                "is_installed() {\n" +
                "  if [ \"$DISTRO\" = \"alpine\" ]; then\n" +
                "    { [ -x \"$PREFIX/var/lib/proot-distro/installed-rootfs/alpine/bin/busybox\" ] || [ -x \"$PREFIX/var/lib/proot-distro/installed-rootfs/alpine/bin/sh\" ]; } && [ -f \"$PREFIX/var/lib/proot-distro/installed-rootfs/alpine/lib/ld-musl-aarch64.so.1\" ]\n" +
                "  else\n" +
                "    [ -x \"$PREFIX/var/lib/proot-distro/installed-rootfs/$DISTRO/bin/bash\" ] && [ -f \"$PREFIX/var/lib/proot-distro/installed-rootfs/$DISTRO/etc/os-release\" ]\n" +
                "  fi\n" +
                "}\n" +
                "\n" +
                "LOCK_DIR=\"$PREFIX/tmp/.studio_boot_${DISTRO}.lock\"\n" +
                "if ! mkdir \"$LOCK_DIR\" 2>/dev/null; then\n" +
                "  exit 0\n" +
                "fi\n" +
                "trap 'rmdir \"$LOCK_DIR\" 2>/dev/null || true' EXIT INT TERM\n" +
                "\n" +
                "if ! is_installed; then\n" +
                "  clear\n" +
                "  echo \"==========================================\"\n" +
                "  echo \" Installing $DISTRO PRoot Environment...\"\n" +
                "  echo \"==========================================\"\n" +
                "  MISSING=\"\"\n" +
                "  for pkg_name in proot proot-distro tar libarchive xz-utils curl wget ca-certificates; do\n" +
                "    dpkg -s \"$pkg_name\" >/dev/null 2>&1 || MISSING=\"$MISSING $pkg_name\"\n" +
                "  done\n" +
                "  if [ -n \"$MISSING\" ]; then\n" +
                "    echo \"[1/2] Installing required packages:$MISSING\"\n" +
                "    DEBIAN_FRONTEND=noninteractive apt-get update -y --allow-releaseinfo-change || true\n" +
                "    DEBIAN_FRONTEND=noninteractive apt-get install -y -o Dpkg::Options::=\"--force-confdef\" -o Dpkg::Options::=\"--force-confold\" $MISSING\n" +
                "  fi\n" +
                "  echo \"[2/2] Downloading & extracting $DISTRO rootfs...\"\n" +
                "  chmod -R u+rwx \"$PREFIX/var/lib/proot-distro/installed-rootfs/$DISTRO\" 2>/dev/null || true\n" +
                "  rm -rf \"$PREFIX/var/lib/proot-distro/installed-rootfs/$DISTRO\"\n" +
                "  INSTALL_OUT=$(unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"$PREFIX/tmp\"; \"$PREFIX/bin/proot-distro\" install \"$DISTRO\" 2>&1)\n" +
                "  INSTALL_RC=$?\n" +
                "  echo \"$INSTALL_OUT\"\n" +
                "  if [ $INSTALL_RC -ne 0 ] && ! echo \"$INSTALL_OUT\" | grep -qi \"already installed\"; then\n" +
                "    echo \"\"\n" +
                "    echo \"[!] Installation failed above. Press Enter to open Termux shell...\"\n" +
                "    read -r _\n" +
                "    exec \"$PREFIX/bin/login\"\n" +
                "  fi\n" +
                "fi\n" +
                "\n" +
                "USER_CFG=\"$HOME/.studio_proot_user_$DISTRO\"\n" +
                "clear\n" +
                "echo \"==========================================\"\n" +
                "echo \" $DISTRO PRoot — Login & Setup\"\n" +
                "echo \"==========================================\"\n" +
                "if [ -f \"$USER_CFG\" ]; then\n" +
                "  SAVED_USER=$(tr -d '[:space:]' < \"$USER_CFG\")\n" +
                "  echo \"Saved user: ${SAVED_USER:-root}\"\n" +
                "  echo \"1) Login as ${SAVED_USER:-root} (default)\"\n" +
                "  echo \"2) Login as root\"\n" +
                "  echo \"3) Create / switch to a new Linux user\"\n" +
                "  printf \"Select [1/2/3] (Enter for 1): \"\n" +
                "  read -r CHOICE\n" +
                "else\n" +
                "  echo \"1) Login as root (default)\"\n" +
                "  echo \"2) Create a new Linux user account\"\n" +
                "  printf \"Select [1/2] (Enter for 1): \"\n" +
                "  read -r CHOICE\n" +
                "  [ \"$CHOICE\" = \"2\" ] && CHOICE=\"3\"\n" +
                "fi\n" +
                "\n" +
                "if [ \"$CHOICE\" = \"2\" ]; then\n" +
                "  echo \"root\" > \"$USER_CFG\"\n" +
                "elif [ \"$CHOICE\" = \"3\" ]; then\n" +
                "  printf \"Enter username (lowercase letters/numbers): \"\n" +
                "  read -r NEW_USER\n" +
                "  NEW_USER=$(printf '%s' \"$NEW_USER\" | tr -cd 'a-z0-9_-')\n" +
                "  if [ -n \"$NEW_USER\" ] && [ \"$NEW_USER\" != \"root\" ]; then\n" +
                "    if [ \"$DISTRO\" = \"alpine\" ]; then\n" +
                "      proot-distro login \"$DISTRO\" -- adduser -D \"$NEW_USER\"\n" +
                "      proot-distro login \"$DISTRO\" -- passwd \"$NEW_USER\"\n" +
                "    else\n" +
                "      proot-distro login \"$DISTRO\" -- useradd -m -s /bin/bash \"$NEW_USER\"\n" +
                "      proot-distro login \"$DISTRO\" -- passwd \"$NEW_USER\"\n" +
                "    fi\n" +
                "    echo \"$NEW_USER\" > \"$USER_CFG\"\n" +
                "  else\n" +
                "    echo \"root\" > \"$USER_CFG\"\n" +
                "  fi\n" +
                "elif [ ! -f \"$USER_CFG\" ]; then\n" +
                "  echo \"root\" > \"$USER_CFG\"\n" +
                "fi\n" +
                "\n" +
                "LOGIN_USER=$(cat \"$USER_CFG\" 2>/dev/null | tr -d '[:space:]')\n" +
                "BRIDGE_BIND=\"\"\n" +
                "if [ -d \"$PREFIX/opt/termux-studio/bin\" ]; then\n" +
                "  BRIDGE_BIND=\"--bind $PREFIX/opt/termux-studio/bin:/opt/termux-studio/bin\"\n" +
                "fi\n" +
                "clear\n" +
                "if [ -n \"$LOGIN_USER\" ] && [ \"$LOGIN_USER\" != \"root\" ]; then\n" +
                "  unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"$PREFIX/tmp\"; exec \"$PREFIX/bin/proot-distro\" login \"$DISTRO\" --shared-tmp $BRIDGE_BIND --user \"$LOGIN_USER\"\n" +
                "else\n" +
                "  unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"$PREFIX/tmp\"; exec \"$PREFIX/bin/proot-distro\" login \"$DISTRO\" --shared-tmp $BRIDGE_BIND\n" +
                "fi\n";

            bootScript = bootScript.replace("\r", "");
            try (OutputStream out = new FileOutputStream(script, false)) {
                out.write(bootScript.getBytes(StandardCharsets.UTF_8));
            }
            try { android.system.Os.chmod(script.getAbsolutePath(), 0755); } catch (Throwable ignored) {}
            script.setExecutable(true, false);
            script.setReadable(true, false);
            script.setWritable(true, false);
            return script;
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to write distro launch script", t);
            return null;
        }
    }

    @Nullable
    public static File writeRemoteConnect(@NonNull Context context) {
        try {
            File dir = getScriptDir();
            if (dir == null) return null;
            writeRawScript(context, R.raw.studio_common, new File(dir, COMMON_SCRIPT_NAME));
            File script = new File(dir, REMOTE_SCRIPT_NAME);
            writeRawScript(context, R.raw.remote_connect, script);
            return script;
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to write remote connect script", t);
            return null;
        }
    }

    @Nullable
    private static File getScriptDir() {
        File dir = new File(SystemTelemetryHelper.TERMUX_HOME_PATH, ".termux");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Logger.logWarn(LOG_TAG, "Failed to create " + dir.getAbsolutePath());
            return null;
        }
        return dir;
    }

    public static void writeRawScript(@NonNull Context context, int rawResId, @NonNull File target) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (InputStream in = context.getResources().openRawResource(rawResId)) {
            byte[] chunk = new byte[4096];
            int read;
            while ((read = in.read(chunk)) != -1) buffer.write(chunk, 0, read);
        }
        String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8).replace("\r\n", "\n").replace("\r", "\n");
        try (OutputStream out = new FileOutputStream(target, false)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        target.setExecutable(true, true);
        target.setReadable(true, true);
        target.setWritable(true, true);
    }
}
