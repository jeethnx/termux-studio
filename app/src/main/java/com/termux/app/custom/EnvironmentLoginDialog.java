package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

public final class EnvironmentLoginDialog {

    private static final String LOG_TAG = "EnvironmentLoginDialog";

    private EnvironmentLoginDialog() {}

    public static void show(@NonNull Activity activity, @NonNull String distro, @NonNull Runnable onLoginSelected) {
        try {
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            if (activity instanceof com.termux.app.TermuxActivity) {
                ((com.termux.app.TermuxActivity) activity).showTerminalStatusOverlay("Setting up environment...");
            }
            if (!isInstalled(distro)) showInstallStage(activity, distro, () -> showStage2(activity, distro, onLoginSelected));
            else showStage2(activity, distro, onLoginSelected);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "EnvironmentLoginDialog error: " + t.getMessage());
            launchUserSession(activity, distro, "root");
        }
    }

    public static boolean isInstalled(@NonNull String distro) {
        if ("alpine".equalsIgnoreCase(distro)) {
            File sh = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "var/lib/proot-distro/installed-rootfs/alpine/bin/sh");
            File musl = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "var/lib/proot-distro/installed-rootfs/alpine/lib/ld-musl-aarch64.so.1");
            return sh.exists() && musl.exists();
        }
        File bash = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "var/lib/proot-distro/installed-rootfs/" + distro + "/bin/bash");
        File osRelease = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "var/lib/proot-distro/installed-rootfs/" + distro + "/etc/os-release");
        return bash.exists() && osRelease.exists();
    }

    private static void showInstallStage(@NonNull Activity activity, @NonNull String distro, @NonNull Runnable onComplete) {
        StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_PROOT);
        java.util.concurrent.Executors.newSingleThreadExecutor().execute(() -> {
            try {
                String setupCmd = "unset LD_PRELOAD; export PREFIX=\"" + TermuxConstants.TERMUX_PREFIX_DIR_PATH + "\" HOME=\"" + TermuxConstants.TERMUX_HOME_DIR_PATH + "\" TMPDIR=\"$PREFIX/tmp\" LD_LIBRARY_PATH=\"$PREFIX/lib\" PATH=\"$PREFIX/bin:$PATH\" PROOT_NO_SECCOMP=1 PROOT_TMP_DIR=\"$PREFIX/tmp\"; " +
                    "DEBIAN_FRONTEND=noninteractive dpkg --configure -a 2>/dev/null || true; " +
                    "if [ ! -f \"$PREFIX/var/lib/proot-distro/installed-rootfs/" + distro + "/etc/os-release\" ]; then " +
                    "chmod -R u+rwx \"$PREFIX/var/lib/proot-distro/installed-rootfs/" + distro + "\" 2>/dev/null || true; " +
                    "rm -rf \"$PREFIX/var/lib/proot-distro/installed-rootfs/" + distro + "\"; " +
                    "apt-get update -y --allow-releaseinfo-change && apt-get install -y proot proot-distro tar xz-utils gzip curl ca-certificates && \"$PREFIX/bin/proot-distro\" install " + distro + "; fi";
                ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", setupCmd);
                pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
                pb.environment().put("TMPDIR", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/tmp");
                pb.environment().put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
                pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
                pb.environment().put("PROOT_NO_SECCOMP", "1");
                File logFile = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "tmp/env_setup.log");
                File logDir = logFile.getParentFile();
                if (logDir != null && !logDir.exists()) logDir.mkdirs();
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.to(logFile));
                Process p = pb.start();
                try { p.getOutputStream().close(); } catch (Throwable ignored) {}
                p.waitFor();
            } catch (Throwable ignored) {}
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                StudioLoadingOverlay.hideGlobal(activity, StudioLoadingOverlay.REASON_PROOT);
                onComplete.run();
            });
        });
    }

    private static void showStage2(@NonNull Activity activity, @NonNull String distro, @NonNull Runnable onLoginSelected) {
        StudioLoadingOverlay.hideGlobal(activity, StudioLoadingOverlay.REASON_PROOT);
        java.util.List<String> users = getExistingUsers(distro);

        String savedUser = StudioPrefsManager.getSharedPreferences(activity)
            .getString("studio_proot_user_" + distro, null);

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 24, 48, 24);

        CheckBox rememberCheck = new CheckBox(activity);
        rememberCheck.setText("Remember my selection for " + distro);
        rememberCheck.setChecked(savedUser != null);
        layout.addView(rememberCheck);

        String[] options;
        if (!users.isEmpty()) {
            options = new String[]{"Login as Root", "Login as Existing User (" + users.get(0) + ")", "Create New User & Login"};
        } else {
            options = new String[]{"Login as Root", "Create New User & Login"};
        }

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setIcon(com.termux.R.drawable.ic_distro_user);
        builder.setTitle(distro.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + distro.substring(1) + " Environment")
            .setView(layout)
            .setItems(options, (dialog, which) -> {
                boolean remember = rememberCheck.isChecked();
                if (which == 0) { // Root
                    if (remember) saveUserPref(activity, distro, "root");
                    launchUserSession(activity, distro, "root");
                } else if (!users.isEmpty() && which == 1) { // Existing user
                    String user = users.get(0);
                    if (remember) saveUserPref(activity, distro, user);
                    launchUserSession(activity, distro, user);
                } else { // Create new user
                    promptCreateUser(activity, distro, remember);
                }
            })
            .setNegativeButton("Cancel", (dialog, which) -> {
                if (activity instanceof com.termux.app.TermuxActivity) {
                    ((com.termux.app.TermuxActivity) activity).hideTerminalStatusOverlay();
                }
            })
            .setOnCancelListener(dialog -> {
                if (activity instanceof com.termux.app.TermuxActivity) {
                    ((com.termux.app.TermuxActivity) activity).hideTerminalStatusOverlay();
                }
            });

        StudioDialogHelper.showThemedDialog(builder);
    }

    private static void promptCreateUser(@NonNull Activity activity, @NonNull String distro, boolean remember) {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 24, 48, 24);

        EditText userInput = new EditText(activity);
        userInput.setHint("Username (e.g. dev)");
        userInput.setInputType(InputType.TYPE_CLASS_TEXT);

        EditText passInput = new EditText(activity);
        passInput.setHint("Password (optional)");
        passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        layout.addView(userInput);
        layout.addView(passInput);

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setTitle("Create User in " + distro)
            .setView(layout)
            .setPositiveButton("Create & Login", (dialog, which) -> {
                String newUser = userInput.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
                String pass = passInput.getText().toString();
                if (newUser.isEmpty() || !newUser.matches("^[a-z_][a-z0-9_-]{0,30}$") || "root".equals(newUser)) {
                    userInput.setError("Username must match ^[a-z_][a-z0-9_-]{0,30}$");
                    Toast.makeText(activity, "Invalid username", Toast.LENGTH_SHORT).show();
                    return;
                }

                if (remember) saveUserPref(activity, distro, newUser);
                createUserAndLoginAsync(activity, distro, newUser, pass);
            })
            .setNegativeButton("Cancel", (dialog, which) -> {
                if (activity instanceof com.termux.app.TermuxActivity) {
                    ((com.termux.app.TermuxActivity) activity).hideTerminalStatusOverlay();
                }
            })
            .setOnCancelListener(dialog -> {
                if (activity instanceof com.termux.app.TermuxActivity) {
                    ((com.termux.app.TermuxActivity) activity).hideTerminalStatusOverlay();
                }
            });

        StudioDialogHelper.showThemedDialog(builder);
    }

    private static void createUserAndLoginAsync(@NonNull Activity activity, @NonNull String distro, @NonNull String user, @NonNull String pass) {
        StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_PROOT);
        java.util.concurrent.Executors.newSingleThreadExecutor().execute(() -> {
            try {
                File adbBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/proot-distro");
                if (!adbBin.exists()) return;

                String cmd;
                if ("alpine".equals(distro)) {
                    cmd = "proot-distro login " + distro + " -- adduser -D -s /bin/sh " + user + " && proot-distro login " + distro + " -- addgroup " + user + " wheel";
                } else {
                    cmd = "proot-distro login " + distro + " -- useradd -m -s /bin/bash " + user + " && proot-distro login " + distro + " -- usermod -aG sudo " + user;
                }

                if (!pass.isEmpty()) {
                    cmd += " && echo '" + user + ":" + pass + "' | proot-distro login " + distro + " -- chpasswd";
                }

                ProcessBuilder pb = new ProcessBuilder(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", "-c", cmd);
                pb.environment().put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                pb.environment().put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
                pb.environment().put("PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin:" + System.getenv("PATH"));
                File logFile = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "tmp/env_setup.log");
                File logDir = logFile.getParentFile();
                if (logDir != null && !logDir.exists()) logDir.mkdirs();
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.to(logFile));
                Process p = pb.start();
                p.waitFor();

                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    launchUserSession(activity, distro, user);
                });
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Failed creating user: " + t.getMessage());
                StudioLoadingOverlay.hideGlobal(activity, StudioLoadingOverlay.REASON_PROOT);
            }
        });
    }

    private static void launchUserSession(@NonNull Activity activity, @NonNull String distro, @NonNull String user) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        StudioPrefsManager.getSharedPreferences(activity).edit().putString("active_distro_name", distro).apply();
        // Ensure OSC 133, Protective Proxy, Command Auto-Correct, and native Termux:API/rish/hint shims work inside this distro
        StudioEnvironmentBridge.prepareDistroEnvironment(activity, distro);
        final String bridgeBind = StudioEnvironmentBridge.getHostBridgeBinDir().getAbsolutePath()
            + ":" + StudioEnvironmentBridge.GUEST_BRIDGE_BIN_PATH;
        StudioLoadingOverlay.showGlobal(activity, StudioLoadingOverlay.REASON_PROOT);
        activity.runOnUiThread(() -> {
            try {
                if (activity instanceof com.termux.app.TermuxActivity) {
                    com.termux.app.TermuxActivity ta = (com.termux.app.TermuxActivity) activity;
                    String label = distro.toUpperCase(java.util.Locale.ROOT);
                    ta.getTermuxTerminalSessionClient().addNewSession(false, label);

                    com.termux.terminal.TerminalSession session = ta.getCurrentSession();
                    if (session != null) {
                        session.mSessionName = label;
                        String[] cmd;
                        if ("root".equals(user)) {
                            cmd = new String[]{TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/env", "-u", "LD_PRELOAD", "PREFIX=" + TermuxConstants.TERMUX_PREFIX_DIR_PATH, "HOME=" + TermuxConstants.TERMUX_HOME_DIR_PATH, "TMPDIR=" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, "PATH=" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "PROOT_NO_SECCOMP=1", "PROOT_TMP_DIR=" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/proot-distro", "login", distro, "--shared-tmp", "--bind", bridgeBind};
                        } else {
                            cmd = new String[]{TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/env", "-u", "LD_PRELOAD", "PREFIX=" + TermuxConstants.TERMUX_PREFIX_DIR_PATH, "HOME=" + TermuxConstants.TERMUX_HOME_DIR_PATH, "TMPDIR=" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, "PATH=" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "PROOT_NO_SECCOMP=1", "PROOT_TMP_DIR=" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/proot-distro", "login", distro, "--shared-tmp", "--bind", bridgeBind, "--user", user};
                        }

                        com.termux.shared.shell.command.ExecutionCommand execCmd = new com.termux.shared.shell.command.ExecutionCommand();
                        execCmd.executable = cmd[0];
                        execCmd.arguments = cmd;
                        execCmd.workingDirectory = TermuxConstants.TERMUX_HOME_DIR_PATH;
                        execCmd.isFailsafe = false;
                        com.termux.shared.termux.shell.command.runner.terminal.TermuxSession termuxSession = com.termux.shared.termux.shell.command.runner.terminal.TermuxSession.execute(
                                ta, execCmd, ta.getTermuxTerminalSessionClient(),
                                ta.getTermuxService(), new com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment(), StudioSessionEnvironment.build(ta, false), false);
                        if (termuxSession != null) {
                            if (ta.getTermuxTerminalSessionClient() != null) {
                                ta.getTermuxTerminalSessionClient().setCurrentSession(termuxSession.getTerminalSession());
                            }
                            // Auto-dismisses immediately on first proot output via NativeUpgradeController.onTerminalOutput,
                            // with a 5s safety cap so it can never hang.
                            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(ta::hideTerminalStatusOverlay, 5000L);
                        } else {
                            ta.hideTerminalStatusOverlay();
                        }
                    } else {
                        ta.hideTerminalStatusOverlay();
                    }
                    if (ta.getNativeUpgradeController() != null) {
                        ta.getNativeUpgradeController().refreshStatusIcons();
                    }
                }
            } catch (Throwable t) {
                android.util.Log.e(LOG_TAG, "Post-login launch error", t);
                StudioLoadingOverlay.hideGlobal(activity, StudioLoadingOverlay.REASON_PROOT);
            }
        });
    }

    public static void launchUserSessionDirect(@NonNull Activity activity, @NonNull String distro, @NonNull String user) {
        launchUserSession(activity, distro, user);
    }

    private static void saveUserPref(@NonNull Context context, String distro, String user) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString("studio_proot_user_" + distro, user).apply();
    }

    @NonNull
    public static java.util.List<String> getExistingUsers(@NonNull String distro) {
        java.util.List<String> users = new java.util.ArrayList<>();
        File passwd1 = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/var/lib/proot-distro/installed-rootfs/" + distro + "/etc/passwd");
        File passwd2 = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/var/lib/proot-distro/containers/" + distro + "/rootfs/etc/passwd");
        File passwd = passwd1.exists() ? passwd1 : (passwd2.exists() ? passwd2 : null);

        if (passwd == null) return users;

        try (BufferedReader br = new BufferedReader(new FileReader(passwd))) {
            String line;
            while ((line = br.readLine()) != null) {
                String[] parts = line.split(":");
                if (parts.length >= 3) {
                    try {
                        int uid = Integer.parseInt(parts[2]);
                        if (uid >= 1000 && uid < 65534) {
                            users.add(parts[0]);
                        }
                    } catch (NumberFormatException ignored) {}
                }
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Error reading /etc/passwd for " + distro + ": " + t.getMessage());
        }
        return users;
    }

    private static void deleteDirRecursive(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) { for (File child : children) deleteDirRecursive(child); }
        }
        file.delete();
    }
}
