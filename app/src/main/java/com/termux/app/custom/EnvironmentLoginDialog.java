package com.termux.app.custom;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.app.TermuxActivity;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Environment (PRoot distro) login chooser.
 *
 * <p>The chooser appears immediately (only cheap file checks run off the UI thread). Once the user
 * picks a login or creates a user, the themed {@link StudioLoadingOverlay} covers the terminal while
 * any needed package/distro installation and user creation run silently in the background (nothing
 * is dumped into the terminal). When setup finishes, a single {@code TermuxService}-registered
 * session opens and drops cleanly into the chosen distro environment.</p>
 */
public final class EnvironmentLoginDialog {

    private static final String LOG_TAG = "EnvironmentLoginDialog";
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean sSetupInProgress = new AtomicBoolean(false);

    @Nullable private static WeakReference<Dialog> sShowingDialog;

    private EnvironmentLoginDialog() {}

    public static void show(@NonNull Activity activity, @NonNull String distro, @NonNull Runnable onLoginSelected) {
        if (isGone(activity)) return;
        final String id = distro.trim().toLowerCase(Locale.ROOT);
        if (!StudioPrefsManager.isSupportedDistro(id)) {
            Logger.logWarn(LOG_TAG, "Unsupported environment: " + distro);
            return;
        }
        if (sSetupInProgress.get()) {
            StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_PROOT_SETUP);
            return;
        }
        hideOverlay(activity);
        Dialog existing = sShowingDialog != null ? sShowingDialog.get() : null;
        if (existing != null && existing.isShowing()) return;

        EXECUTOR.execute(() -> {
            final boolean installed = isInstalled(id);
            final List<String> users = installed ? getExistingUsers(id) : new ArrayList<>();
            MAIN.post(() -> {
                if (isGone(activity)) return;
                try {
                    showChooser(activity, id, installed, users, onLoginSelected);
                } catch (Throwable t) {
                    Logger.logWarn(LOG_TAG, "EnvironmentLoginDialog error: " + t.getMessage());
                    launchUserSession(activity, id, "root", false, null);
                }
            });
        });
    }

    public static boolean isInstalled(@NonNull String distro) {
        return StudioEnvironmentBridge.isDistroInstalled(distro);
    }

    public static boolean isSetupInProgress() {
        return sSetupInProgress.get();
    }

    private static void showChooser(@NonNull Activity activity, @NonNull String distro, boolean installed,
                                    @NonNull List<String> users, @NonNull Runnable onLoginSelected) {
        String savedUser = StudioPrefsManager.getSharedPreferences(activity)
            .getString("studio_proot_user_" + distro, null);

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 24, 48, 24);

        if (!installed) {
            TextView note = new TextView(activity);
            note.setText(prettyName(distro) + " is not installed yet. It will be downloaded and set up in the background before opening your session.");
            note.setPadding(0, 0, 0, 16);
            layout.addView(note);
        }

        CheckBox rememberCheck = new CheckBox(activity);
        rememberCheck.setText("Remember my selection for " + distro);
        rememberCheck.setChecked(savedUser != null);
        layout.addView(rememberCheck);

        final String existingUser = !users.isEmpty()
            ? (savedUser != null && users.contains(savedUser) ? savedUser : users.get(0))
            : null;
        String[] options = existingUser != null
            ? new String[]{"Login as Root", "Login as " + existingUser, "Create New User & Login"}
            : new String[]{"Login as Root", "Create New User & Login"};

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setIcon(com.termux.R.drawable.ic_distro_user);
        builder.setTitle(prettyName(distro) + " Environment")
            .setView(layout)
            .setItems(options, (dialog, which) -> {
                boolean remember = rememberCheck.isChecked();
                if (which == 0) {
                    if (remember) saveUserPref(activity, distro, "root");
                    onLoginSelected.run();
                    launchUserSession(activity, distro, "root", false, null);
                } else if (existingUser != null && which == 1) {
                    if (remember) saveUserPref(activity, distro, existingUser);
                    onLoginSelected.run();
                    launchUserSession(activity, distro, existingUser, false, null);
                } else {
                    promptCreateUser(activity, distro, remember, onLoginSelected);
                }
            })
            .setNegativeButton("Cancel", (dialog, which) -> hideOverlay(activity))
            .setOnCancelListener(dialog -> hideOverlay(activity));

        Dialog dialog = StudioDialogHelper.showThemedDialog(builder);
        sShowingDialog = new WeakReference<>(dialog);
    }

    private static void promptCreateUser(@NonNull Activity activity, @NonNull String distro, boolean remember,
                                         @NonNull Runnable onLoginSelected) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 24, 48, 24);

        EditText userInput = new EditText(activity);
        userInput.setHint("Username (e.g. dev)");
        userInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        EditText passInput = new EditText(activity);
        passInput.setHint("Password (optional)");
        passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        layout.addView(userInput);
        layout.addView(passInput);

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setTitle("Create User in " + prettyName(distro))
            .setView(layout)
            .setPositiveButton("Create & Login", null)
            .setNegativeButton("Cancel", (dialog, which) -> hideOverlay(activity))
            .setOnCancelListener(dialog -> hideOverlay(activity));

        androidx.appcompat.app.AlertDialog dialog = StudioDialogHelper.showThemedDialog(builder);
        sShowingDialog = new WeakReference<>(dialog);
        // Validate without dismissing the dialog on invalid input.
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            String newUser = userInput.getText().toString().trim().toLowerCase(Locale.ROOT);
            String pass = passInput.getText().toString();
            if (!newUser.matches("^[a-z_][a-z0-9_-]{0,30}$") || "root".equals(newUser)) {
                userInput.setError("Use lowercase letters, digits, '_' or '-' (not root)");
                Toast.makeText(activity, "Invalid username", Toast.LENGTH_SHORT).show();
                return;
            }
            if (pass.indexOf('\n') >= 0 || pass.indexOf(':') >= 0) {
                passInput.setError("Password must not contain ':' or line breaks");
                return;
            }
            dialog.dismiss();
            if (remember) saveUserPref(activity, distro, newUser);
            onLoginSelected.run();
            launchUserSession(activity, distro, newUser, true, pass.isEmpty() ? null : pass);
        });
    }

    /**
     * Runs any required distro download/install and user creation silently behind the global loading
     * overlay (never dumping output to the terminal), then opens ONE TermuxService-registered session
     * that drops directly into the chosen distro shell.
     */
    private static void launchUserSession(@NonNull Activity activity, @NonNull String distro, @NonNull String user,
                                          boolean createUser, @Nullable String password) {
        if (isGone(activity)) return;
        if (!(activity instanceof TermuxActivity)) return;
        final TermuxActivity ta = (TermuxActivity) activity;
        if (!sSetupInProgress.compareAndSet(false, true)) {
            StudioLoadingOverlay.showGlobal(ta, StudioLoadingOverlay.REASON_PROOT_SETUP);
            return;
        }

        StudioPrefsManager.getSharedPreferences(ta).edit().putString("active_distro_name", distro).apply();
        StudioLoadingOverlay.showGlobal(ta, StudioLoadingOverlay.REASON_PROOT_SETUP);
        final Context appContext = ta.getApplicationContext();

        EXECUTOR.execute(() -> {
            String errorMsg = null;
            try {
                File dpkgBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/dpkg");
                if (!dpkgBin.exists()) {
                    errorMsg = "Termux environment is still being set up. Try again shortly.";
                } else {
                    if (!isInstalled(distro)) {
                        errorMsg = installDistroSilently(distro);
                    }
                    if (errorMsg == null) {
                        // Prepare OSC 133, Protective Proxy, Auto-Correct, and bridge shims now that rootfs exists.
                        StudioEnvironmentBridge.prepareDistroEnvironment(appContext, distro);
                    }
                    if (errorMsg == null && createUser && !"root".equals(user)) {
                        errorMsg = createUserSilently(distro, user, password);
                    }
                    if (errorMsg == null && DistroLaunchScript.write(appContext) == null) {
                        errorMsg = "Failed to prepare distro launch script.";
                    }
                }
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Background distro setup error: " + t.getMessage());
                errorMsg = "Setup failed: " + t.getMessage();
            } finally {
                sSetupInProgress.set(false);
            }

            final String finalError = errorMsg;
            MAIN.post(() -> {
                if (isGone(ta)) return;
                if (finalError != null) {
                    StudioLoadingOverlay.hideGlobal(ta, StudioLoadingOverlay.REASON_PROOT_SETUP);
                    StudioLoadingOverlay.hideGlobal(ta, StudioLoadingOverlay.REASON_PROOT);
                    showSetupErrorDialog(ta, distro, finalError);
                    return;
                }
                // Hand off cleanly from REASON_PROOT_SETUP to REASON_PROOT with zero flicker so the
                // loading overlay stays up until the new distro shell renders its prompt.
                StudioLoadingOverlay.showGlobal(ta, StudioLoadingOverlay.REASON_PROOT);
                StudioLoadingOverlay.hideGlobal(ta, StudioLoadingOverlay.REASON_PROOT_SETUP);
                if (!ta.startDistroSession(distro, user, false)) {
                    StudioLoadingOverlay.hideGlobal(ta, StudioLoadingOverlay.REASON_PROOT);
                }
            });
        });
    }

    public static void launchUserSessionDirect(@NonNull Activity activity, @NonNull String distro, @NonNull String user) {
        launchUserSession(activity, distro.toLowerCase(Locale.ROOT), user, false, null);
    }

    @Nullable
    private static String installDistroSilently(@NonNull String distro) {
        File logFile = getSetupLogFile();
        final boolean arm64Emu = StudioEnvironmentBridge.needsArm64EmulationFor16kX86();
        final String reqPkgs = arm64Emu ? "proot proot-distro qemu-user-aarch64" : "proot proot-distro";
        final String binCheck = arm64Emu
            ? "[ ! -x \"$PD\" ] || [ ! -x \"$PREFIX/bin/proot\" ] || [ ! -x \"$PREFIX/bin/qemu-aarch64\" ]"
            : "[ ! -x \"$PD\" ] || [ ! -x \"$PREFIX/bin/proot\" ]";
        final String installArg = arm64Emu ? ("-a aarch64 \"" + distro + "\"") : ("\"" + distro + "\"");

        String setupCmd =
            "unset LD_PRELOAD; "
            + "export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "\" "
            + "HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\" "
            + "TMPDIR=\"$PREFIX/tmp\" "
            + "PATH=\"$PREFIX/bin:/system/bin:$PATH\" "
            + "DEBIAN_FRONTEND=noninteractive "
            + "PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"$PREFIX/tmp\"; "
            + "mkdir -p \"$PROOT_TMP_DIR\"; "
            + "PD=\"$PREFIX/bin/proot-distro\"; "
            + "PD_DIR=\"$PREFIX/var/lib/proot-distro\"; "
            + "dpkg --configure -a >/dev/null 2>&1 || true; "
            + "if " + binCheck + "; then "
            + "  apt-get -o DPkg::Lock::Timeout=60 update -y --allow-releaseinfo-change || true; "
            + "  apt-get -o DPkg::Lock::Timeout=60 install -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold " + reqPkgs + " || exit 1; "
            + "fi; "
            + "if [ -d \"$PD_DIR/containers/" + distro + "\" ] || [ -d \"$PD_DIR/installed-rootfs/" + distro + "\" ]; then "
            + "  \"$PD\" remove \"" + distro + "\" >/dev/null 2>&1 || true; "
            + "  chmod -R u+rwx \"$PD_DIR/containers/" + distro + "\" \"$PD_DIR/installed-rootfs/" + distro + "\" 2>/dev/null || true; "
            + "  rm -rf \"$PD_DIR/containers/" + distro + "\" \"$PD_DIR/installed-rootfs/" + distro + "\"; "
            + "fi; "
            + "\"$PD\" install " + installArg;

        int rc = runBashCommand(setupCmd, logFile, null);
        if (isInstalled(distro)) return null;
        String tail = readLogTail(logFile, 8);
        return "Could not install " + prettyName(distro) + " (exit code " + rc + ")."
            + (tail.isEmpty() ? "" : "\n\n" + tail);
    }

    @Nullable
    private static String createUserSilently(@NonNull String distro, @NonNull String user, @Nullable String password) {
        File logFile = getSetupLogFile();
        String pdLogin = "\"$PREFIX/bin/proot-distro\" login --env PROOT_NO_SECCOMP=1 --env PROOT_TMP_DIR=\"$PREFIX/tmp\" --shared-tmp " + distro;
        if (!userExistsInRootfs(distro, user)) {
            String createCmd;
            if ("alpine".equals(distro)) {
                createCmd = "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"$PREFIX/tmp\"; "
                    + pdLogin + " -- adduser -D -s /bin/sh " + user
                    + " && (" + pdLogin + " -- addgroup " + user + " wheel || true)";
            } else {
                createCmd = "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"$PREFIX/tmp\"; "
                    + pdLogin + " -- useradd -m -s /bin/bash " + user
                    + " && (" + pdLogin + " -- usermod -aG sudo " + user + " || true)";
            }
            int rc = runBashCommand(createCmd, logFile, null);
            if (rc != 0 && !userExistsInRootfs(distro, user)) {
                String tail = readLogTail(logFile, 8);
                return "Could not create user '" + user + "' in " + prettyName(distro) + " (exit code " + rc + ")."
                    + (tail.isEmpty() ? "" : "\n\n" + tail);
            }
        }
        if (password != null && !password.isEmpty()) {
            String passCmd = "unset LD_PRELOAD; export PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"$PREFIX/tmp\"; "
                + pdLogin + " -- chpasswd";
            runBashCommand(passCmd, logFile, user + ":" + password + "\n");
        }
        return null;
    }

    private static int runBashCommand(@NonNull String script, @NonNull File logFile, @Nullable String stdinText) {
        try {
            File logDir = logFile.getParentFile();
            if (logDir != null && !logDir.exists()) //noinspection ResultOfMethodCallIgnored
                logDir.mkdirs();

            ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", script);
            pb.environment().remove("LD_PRELOAD");
            pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            pb.environment().put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            pb.environment().put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":/system/bin:/system/xbin");
            pb.environment().put("PROOT_NO_SECCOMP", "1");
            pb.environment().put("PROOT_TMP_DIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            pb.redirectErrorStream(true);

            Process p = pb.start();
            try (OutputStream os = p.getOutputStream()) {
                if (stdinText != null) {
                    os.write(stdinText.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            } catch (Throwable ignored) {}
            try (java.io.InputStream is = p.getInputStream();
                 FileOutputStream fos = new FileOutputStream(logFile, false)) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                }
            } catch (Throwable ignored) {}
            return p.waitFor();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "runBashCommand failed: " + t.getMessage());
            return -1;
        }
    }

    private static boolean userExistsInRootfs(@NonNull String distro, @NonNull String user) {
        File rootfs = StudioEnvironmentBridge.findDistroRootfs(distro);
        if (rootfs == null) return false;
        File passwd = new File(rootfs, "etc/passwd");
        if (!passwd.isFile()) return false;
        String prefix = user + ":";
        try (BufferedReader br = new BufferedReader(new FileReader(passwd))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith(prefix)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    @NonNull
    private static File getSetupLogFile() {
        return new File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, "env_setup.log");
    }

    @NonNull
    private static String readLogTail(@NonNull File file, int maxLines) {
        if (!file.isFile()) return "";
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) lines.add(trimmed);
            }
        } catch (Throwable ignored) {}
        int start = Math.max(0, lines.size() - maxLines);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.size(); i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    private static void showSetupErrorDialog(@NonNull Activity activity, @NonNull String distro, @NonNull String message) {
        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setTitle(prettyName(distro) + " Setup Failed")
            .setMessage(message)
            .setPositiveButton("OK", null);
        StudioDialogHelper.showThemedDialog(builder);
    }

    private static void saveUserPref(@NonNull Context context, String distro, String user) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString("studio_proot_user_" + distro, user).apply();
        // Mirror for the interactive launcher script.
        try (FileOutputStream fos = new FileOutputStream(new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".studio_proot_user_" + distro), false)) {
            fos.write((user + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    /** Regular (non-system, non-Android-mapped) login accounts in the distro's /etc/passwd. */
    @NonNull
    public static List<String> getExistingUsers(@NonNull String distro) {
        List<String> users = new ArrayList<>();
        File rootfs = StudioEnvironmentBridge.findDistroRootfs(distro);
        if (rootfs == null) return users;
        File passwd = new File(rootfs, "etc/passwd");
        if (!passwd.isFile()) return users;

        try (BufferedReader br = new BufferedReader(new FileReader(passwd))) {
            String line;
            while ((line = br.readLine()) != null) {
                String[] parts = line.split(":");
                if (parts.length < 3) continue;
                String name = parts[0];
                // proot-distro registers Android UIDs/GIDs as aid_* accounts; those are not real users.
                if (name.startsWith("aid_") || "nobody".equals(name)) continue;
                try {
                    int uid = Integer.parseInt(parts[2]);
                    if (uid >= 1000 && uid < 60000) users.add(name);
                } catch (NumberFormatException ignored) {}
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Error reading /etc/passwd for " + distro + ": " + t.getMessage());
        }
        return users;
    }

    @NonNull
    private static String prettyName(@NonNull String distro) {
        if (distro.isEmpty()) return distro;
        return distro.substring(0, 1).toUpperCase(Locale.ROOT) + distro.substring(1);
    }

    private static void hideOverlay(@NonNull Activity activity) {
        if (activity instanceof TermuxActivity) ((TermuxActivity) activity).hideTerminalStatusOverlay();
    }

    private static boolean isGone(@Nullable Activity activity) {
        return activity == null || activity.isFinishing() || activity.isDestroyed();
    }
}
