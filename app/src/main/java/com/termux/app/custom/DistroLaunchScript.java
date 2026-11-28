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

/**
 * Writes {@code $PREFIX/bin/studio-distro-boot}, the single entrypoint used to enter a PRoot distro.
 *
 * <pre>
 *   studio-distro-boot DISTRO USER login    # non-interactive: install if needed, then log in as USER
 *   studio-distro-boot DISTRO USER create   # non-interactive: install if needed, create USER, log in
 *   studio-distro-boot [DISTRO]             # interactive menu (DISTRO defaults to ~/.studio_target_env)
 * </pre>
 *
 * Supports both the proot-distro 5.x container layout ({@code containers/NAME/rootfs}) and the legacy
 * {@code installed-rootfs/NAME} layout. Installation progress is shown live in the terminal session.
 */
public final class DistroLaunchScript {

    private static final String LOG_TAG = "DistroLaunchScript";

    public static final String SCRIPT_NAME = "studio-distro-boot";
    public static final String COMMON_SCRIPT_NAME = "studio-common.sh";
    public static final String REMOTE_SCRIPT_NAME = "studio-remote-connect.sh";

    /** File (0600, deleted after use) through which a new user's password is passed to the script. */
    public static final String NEW_PASSWORD_FILE_PREFIX = ".studio_newpass_";

    private DistroLaunchScript() {}

    @NonNull
    public static File getScriptFile() {
        return new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, SCRIPT_NAME);
    }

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

            String bootScript = buildBootScript();
            try (OutputStream out = new FileOutputStream(script, false)) {
                out.write(bootScript.getBytes(StandardCharsets.UTF_8));
            }
            try { android.system.Os.chmod(script.getAbsolutePath(), 0700); } catch (Throwable ignored) {}
            //noinspection ResultOfMethodCallIgnored
            script.setExecutable(true, true);
            return script;
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to write distro launch script", t);
            return null;
        }
    }

    @NonNull
    private static String buildBootScript() {
        String[] lines = {
            "#!" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash",
            "# Termux Studio PRoot environment launcher (auto-generated, do not edit)",
            "export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "\"",
            "export HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\"",
            "export PATH=\"$PREFIX/bin:$PATH\"",
            "export TMPDIR=\"$PREFIX/tmp\"",
            "export TERM=\"${TERM:-xterm-256color}\"",
            "export DEBIAN_FRONTEND=noninteractive",
            "export PROOT_NO_SECCOMP=1",
            "export PROOT_TMP_DIR=\"$PREFIX/tmp\"",
            "mkdir -p \"$PROOT_TMP_DIR\"",
            "PD=\"$PREFIX/bin/proot-distro\"",
            "PD_DIR=\"$PREFIX/var/lib/proot-distro\"",
            "",
            "RAW_ARG=\"$1\"",
            "REQ_USER=\"$2\"",
            "REQ_ACTION=\"$3\"",
            "case \"$RAW_ARG\" in",
            "  \"\"|/*) DISTRO=$(tr -d '[:space:]' < \"$HOME/.studio_target_env\" 2>/dev/null) ;;",
            "  *) DISTRO=$(printf '%s' \"$RAW_ARG\" | tr -d '[:space:]' | tr 'A-Z' 'a-z') ;;",
            "esac",
            "case \"$DISTRO\" in",
            "  debian|ubuntu|alpine) ;;",
            "  *) exec \"$PREFIX/bin/login\" ;;",
            "esac",
            "",
            "pd() { ( unset LD_PRELOAD; \"$PD\" \"$@\" ); }",
            "pd_login() {",
            "  ( unset LD_PRELOAD; \"$PD\" login --env PROOT_NO_SECCOMP=1 --env PROOT_TMP_DIR=\"$PREFIX/tmp\" --env HOSTNAME=\"$DISTRO\" --env STUDIO_ENV=\"$DISTRO\" --env STUDIO_ACTIVE_DISTRO=\"$DISTRO\" --shared-tmp \"$@\" )",
            "}",
            "needs_arm64_emu() {",
            "  PAGE_SZ=$(getconf PAGESIZE 2>/dev/null || /system/bin/getconf PAGESIZE 2>/dev/null)",
            "  [ \"$(uname -m)\" = \"x86_64\" ] && [ \"${PAGE_SZ:-4096}\" -gt 4096 ]",
            "}",
            "rootfs_dir() {",
            "  if [ -d \"$PD_DIR/containers/$DISTRO/rootfs\" ]; then echo \"$PD_DIR/containers/$DISTRO/rootfs\"",
            "  else echo \"$PD_DIR/installed-rootfs/$DISTRO\"; fi",
            "}",
            "is_installed() {",
            "  R=$(rootfs_dir)",
            "  [ -f \"$R/etc/os-release\" ] && [ -e \"$R/bin\" ] && [ -d \"$R/usr\" ] || return 1",
            "  if needs_arm64_emu; then",
            "    [ -x \"$PREFIX/bin/qemu-aarch64\" ] || return 1",
            "    grep -Eq 'aarch64|arm64' \"$PD_DIR/containers/$DISTRO/manifest.json\" 2>/dev/null || return 1",
            "  fi",
            "  return 0",
            "}",
            "user_exists() { grep -q \"^$1:\" \"$(rootfs_dir)/etc/passwd\" 2>/dev/null; }",
            "fail() {",
            "  echo \"\"",
            "  echo \"[!] $1\"",
            "  echo \"    Press Enter to return to the Termux shell...\"",
            "  read -r _",
            "  [ \"$(cat \"$LOCK_DIR/pid\" 2>/dev/null)\" = \"$$\" ] && rm -rf \"$LOCK_DIR\"",
            "  exec \"$PREFIX/bin/login\"",
            "}",
            "",
            "LOCK_DIR=\"$PREFIX/tmp/.studio_boot_${DISTRO}.lock\"",
            "acquire_lock() {",
            "  if mkdir \"$LOCK_DIR\" 2>/dev/null; then echo $$ > \"$LOCK_DIR/pid\"; return 0; fi",
            "  OTHER=$(cat \"$LOCK_DIR/pid\" 2>/dev/null)",
            "  if [ -z \"$OTHER\" ] || ! kill -0 \"$OTHER\" 2>/dev/null; then",
            "    rm -rf \"$LOCK_DIR\"",
            "    mkdir \"$LOCK_DIR\" 2>/dev/null && echo $$ > \"$LOCK_DIR/pid\" && return 0",
            "  fi",
            "  return 1",
            "}",
            "",
            "if ! is_installed; then",
            "  if ! acquire_lock; then",
            "    echo \"[Studio Env] Another $DISTRO setup is running, waiting for it to finish...\"",
            "    while ! acquire_lock; do is_installed && break; sleep 1; done",
            "  fi",
            "  trap 'rm -rf \"$LOCK_DIR\" 2>/dev/null' EXIT",
            "  trap 'exit 130' INT TERM HUP",
            "  if ! is_installed; then",
            "    clear",
            "    echo \"==========================================\"",
            "    echo \" Installing $DISTRO PRoot environment\"",
            "    echo \"==========================================\"",
            "    REQ_PKGS=\"proot proot-distro\"",
            "    NEED_EMU=0",
            "    if needs_arm64_emu; then REQ_PKGS=\"proot proot-distro qemu-user-aarch64\"; NEED_EMU=1; fi",
            "    if [ ! -x \"$PD\" ] || [ ! -x \"$PREFIX/bin/proot\" ] || { [ \"$NEED_EMU\" -eq 1 ] && [ ! -x \"$PREFIX/bin/qemu-aarch64\" ]; }; then",
            "      echo \"[1/2] Installing $REQ_PKGS...\"",
            "      apt-get -o DPkg::Lock::Timeout=60 update -y --allow-releaseinfo-change || true",
            "      apt-get -o DPkg::Lock::Timeout=60 install -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold $REQ_PKGS \\",
            "        || fail \"Could not install proot-distro. Check your internet connection and try again.\"",
            "    fi",
            "    if [ -d \"$PD_DIR/containers/$DISTRO\" ] || [ -d \"$PD_DIR/installed-rootfs/$DISTRO\" ]; then",
            "      echo \"Removing incomplete or incompatible $DISTRO installation...\"",
            "      pd remove \"$DISTRO\" >/dev/null 2>&1",
            "      chmod -R u+rwx \"$PD_DIR/containers/$DISTRO\" \"$PD_DIR/installed-rootfs/$DISTRO\" 2>/dev/null",
            "      rm -rf \"$PD_DIR/containers/$DISTRO\" \"$PD_DIR/installed-rootfs/$DISTRO\"",
            "    fi",
            "    echo \"[2/2] Downloading & extracting $DISTRO...\"",
            "    if [ \"$NEED_EMU\" -eq 1 ]; then pd install -a aarch64 \"$DISTRO\"; else pd install \"$DISTRO\"; fi",
            "    is_installed || fail \"Installing $DISTRO failed (see the output above).\"",
            "  fi",
            "  rm -rf \"$LOCK_DIR\" 2>/dev/null",
            "  trap - EXIT INT TERM HUP",
            "fi",
            "",
            "USER_CFG=\"$HOME/.studio_proot_user_$DISTRO\"",
            "PASS_FILE=\"$PREFIX/tmp/" + NEW_PASSWORD_FILE_PREFIX + "$DISTRO\"",
            "create_user() {",
            "  NEW_USER=\"$1\"",
            "  if user_exists \"$NEW_USER\"; then",
            "    echo \"[Studio Env] User '$NEW_USER' already exists.\"",
            "  else",
            "    echo \"[Studio Env] Creating user '$NEW_USER'...\"",
            "    if [ \"$DISTRO\" = \"alpine\" ]; then",
            "      pd_login \"$DISTRO\" -- adduser -D -s /bin/sh \"$NEW_USER\" || { rm -f \"$PASS_FILE\"; fail \"Could not create user '$NEW_USER'.\"; }",
            "      pd_login \"$DISTRO\" -- addgroup \"$NEW_USER\" wheel >/dev/null 2>&1",
            "    else",
            "      pd_login \"$DISTRO\" -- useradd -m -s /bin/bash \"$NEW_USER\" || { rm -f \"$PASS_FILE\"; fail \"Could not create user '$NEW_USER'.\"; }",
            "      pd_login \"$DISTRO\" -- usermod -aG sudo \"$NEW_USER\" >/dev/null 2>&1",
            "    fi",
            "  fi",
            "  if [ -s \"$PASS_FILE\" ]; then",
            "    pd_login \"$DISTRO\" -- chpasswd < \"$PASS_FILE\" || echo \"[!] Could not set the password for '$NEW_USER'.\"",
            "  fi",
            "  rm -f \"$PASS_FILE\"",
            "}",
            "",
            "if [ -n \"$REQ_USER\" ]; then",
            "  LOGIN_USER=$(printf '%s' \"$REQ_USER\" | tr -cd 'a-z0-9_-')",
            "  [ -z \"$LOGIN_USER\" ] && LOGIN_USER=root",
            "  if [ \"$REQ_ACTION\" = \"create\" ] && [ \"$LOGIN_USER\" != \"root\" ]; then create_user \"$LOGIN_USER\"; fi",
            "else",
            "  SAVED_USER=$(tr -d '[:space:]' < \"$USER_CFG\" 2>/dev/null)",
            "  SAVED_USER=${SAVED_USER:-root}",
            "  echo \"==========================================\"",
            "  echo \" $DISTRO PRoot - Login\"",
            "  echo \"==========================================\"",
            "  echo \"1) Login as $SAVED_USER (default)\"",
            "  echo \"2) Login as root\"",
            "  echo \"3) Create a new Linux user and login\"",
            "  printf \"Select [1/2/3] (Enter for 1): \"",
            "  read -r CHOICE",
            "  case \"$CHOICE\" in",
            "    2) LOGIN_USER=root ;;",
            "    3)",
            "      printf \"Username (lowercase letters/numbers): \"",
            "      read -r NEW_USER",
            "      NEW_USER=$(printf '%s' \"$NEW_USER\" | tr -cd 'a-z0-9_-')",
            "      if [ -n \"$NEW_USER\" ] && [ \"$NEW_USER\" != \"root\" ]; then",
            "        create_user \"$NEW_USER\"",
            "        user_exists \"$NEW_USER\" && pd_login \"$DISTRO\" -- passwd \"$NEW_USER\"",
            "        LOGIN_USER=\"$NEW_USER\"",
            "      else",
            "        LOGIN_USER=root",
            "      fi",
            "      ;;",
            "    *) LOGIN_USER=\"$SAVED_USER\" ;;",
            "  esac",
            "  echo \"$LOGIN_USER\" > \"$USER_CFG\"",
            "fi",
            "",
            "if [ \"$LOGIN_USER\" != \"root\" ] && ! user_exists \"$LOGIN_USER\"; then",
            "  echo \"[!] User '$LOGIN_USER' does not exist in $DISTRO, logging in as root.\"",
            "  LOGIN_USER=root",
            "  sleep 1",
            "fi",
            "",
            "set -- --env PROOT_NO_SECCOMP=1 --env PROOT_TMP_DIR=\"$PREFIX/tmp\" --env HOSTNAME=\"$DISTRO\" --env STUDIO_ENV=\"$DISTRO\" --env STUDIO_ACTIVE_DISTRO=\"$DISTRO\" --shared-tmp",
            "[ -d \"$PREFIX/opt/termux-studio/bin\" ] && set -- \"$@\" --bind \"$PREFIX/opt/termux-studio/bin:/opt/termux-studio/bin\"",
            "[ \"$LOGIN_USER\" != \"root\" ] && set -- \"$@\" --user \"$LOGIN_USER\"",
            "[ -z \"$REQ_USER\" ] && clear",
            "unset LD_PRELOAD",
            "START_TS=$(date +%s)",
            "\"$PD\" login \"$@\" \"$DISTRO\"",
            "RC=$?",
            "if [ $RC -ne 0 ] && [ $(( $(date +%s) - START_TS )) -lt 5 ]; then",
            "  fail \"Could not start $DISTRO (exit code $RC).\"",
            "fi",
            "exit $RC",
            ""
        };
        return String.join("\n", lines);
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
