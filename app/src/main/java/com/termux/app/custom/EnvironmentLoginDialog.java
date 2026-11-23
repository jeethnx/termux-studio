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
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Environment (PRoot distro) login chooser.
 *
 * <p>The chooser is shown immediately (only cheap file checks run, off the UI thread). The selected
 * login is then started as a single, properly registered terminal session running
 * {@code studio-distro-boot DISTRO USER login|create}, which installs the distro on first use with
 * live progress in the terminal and then drops straight into the distro shell.</p>
 */
public final class EnvironmentLoginDialog {

    private static final String LOG_TAG = "EnvironmentLoginDialog";
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    @Nullable private static WeakReference<Dialog> sShowingDialog;

    private EnvironmentLoginDialog() {}

    public static void show(@NonNull Activity activity, @NonNull String distro, @NonNull Runnable onLoginSelected) {
        if (isGone(activity)) return;
        final String id = distro.trim().toLowerCase(Locale.ROOT);
        hideOverlay(activity);
        if (!StudioPrefsManager.isSupportedDistro(id)) {
            Logger.logWarn(LOG_TAG, "Unsupported environment: " + distro);
            return;
        }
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

    private static void showChooser(@NonNull Activity activity, @NonNull String distro, boolean installed,
                                    @NonNull List<String> users, @NonNull Runnable onLoginSelected) {
        String savedUser = StudioPrefsManager.getSharedPreferences(activity)
            .getString("studio_proot_user_" + distro, null);

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 24, 48, 24);

        if (!installed) {
            TextView note = new TextView(activity);
            note.setText(prettyName(distro) + " is not installed yet. It will be downloaded and set up in a new session (progress is shown in the terminal).");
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
     * Opens ONE new terminal session (registered with TermuxService) that runs the launcher script and
     * ends up inside the distro shell as {@code user}.
     */
    private static void launchUserSession(@NonNull Activity activity, @NonNull String distro, @NonNull String user,
                                          boolean createUser, @Nullable String password) {
        if (isGone(activity)) return;
        if (!(activity instanceof TermuxActivity)) return;
        final TermuxActivity ta = (TermuxActivity) activity;
        StudioPrefsManager.getSharedPreferences(activity).edit().putString("active_distro_name", distro).apply();
        final Context appContext = activity.getApplicationContext();

        EXECUTOR.execute(() -> {
            boolean scriptReady = DistroLaunchScript.write(appContext) != null;
            // OSC 133, Protective Proxy, Command Auto-Correct, and Termux:API/rish/hint shims inside the distro.
            StudioEnvironmentBridge.prepareDistroEnvironment(appContext, distro);
            if (createUser && password != null) writePasswordFile(distro, user, password);
            MAIN.post(() -> {
                if (isGone(ta)) return;
                if (!scriptReady) {
                    ta.hideTerminalStatusOverlay();
                    Toast.makeText(ta, "Termux environment is still being set up, try again shortly.", Toast.LENGTH_LONG).show();
                    return;
                }
                ta.startDistroSession(distro, user, createUser);
            });
        });
    }

    public static void launchUserSessionDirect(@NonNull Activity activity, @NonNull String distro, @NonNull String user) {
        launchUserSession(activity, distro.toLowerCase(Locale.ROOT), user, false, null);
    }

    private static void writePasswordFile(@NonNull String distro, @NonNull String user, @NonNull String password) {
        File file = new File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, DistroLaunchScript.NEW_PASSWORD_FILE_PREFIX + distro);
        try {
            File dir = file.getParentFile();
            if (dir != null && !dir.isDirectory()) //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(file, false)) {
                fos.write((user + ":" + password + "\n").getBytes(StandardCharsets.UTF_8));
            }
            try { android.system.Os.chmod(file.getAbsolutePath(), 0600); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed writing password file: " + t.getMessage());
        }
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
