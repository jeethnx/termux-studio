package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Dialog coordinator & authentication helpers for **Termux Studio Secret Vault**:
 * <ul>
 *   <li>{@link #show(Activity)} launches the full-page {@link StudioVaultActivity}.</li>
 *   <li>Biometric + Master PIN authentication ({@link #authenticateForSafe}) and per-file Custom PIN
 *       authentication ({@link #authenticateForEntry}).</li>
 *   <li>First-time Master PIN setup ({@link #promptSetMasterPin}) and per-file PIN mode picker
 *       ({@link #promptChoosePinModeForVaultFile}) for {@code -v} vault files &amp; imports.</li>
 *   <li>Improved live detection popups:
 *       {@link #promptAutoFill} (password/PIN/passphrase/API-key prompt autofill &amp; picker),
 *       {@link #promptNameAndSave} (newly issued encryption keys, API keys &amp; finalized passwords),
 *       and {@link #promptKeyNeeded} (when an encryption key or API key is needed in terminal).</li>
 * </ul>
 */
public final class NativeSecretSafeDialog {

    public interface PinModeCallback {
        void onChosen(boolean useMasterPin, @Nullable String customPin);
    }

    public interface SecretSelectCallback {
        void onSecretChosen(@NonNull NativeSecretSafeStore.SafeEntry entry);
    }

    private NativeSecretSafeDialog() {}

    /** Opens the full-page Secret Vault activity. */
    public static void show(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        StudioVaultActivity.launch(activity);
    }

    /**
     * Authenticates a specific vault item: if the item has its own Custom PIN, prompts for that
     * custom PIN; otherwise falls back to the Vault Master PIN / Biometric gate if locked.
     */
    public static void authenticateForEntry(@NonNull Activity activity,
                                            @NonNull NativeSecretSafeStore.SafeEntry entry,
                                            @NonNull String title,
                                            @NonNull String subtitle,
                                            @NonNull Runnable onAuthenticated,
                                            @Nullable Runnable onCancelled) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (onCancelled != null) onCancelled.run();
            return;
        }
        if (entry.hasCustomPin()) {
            activity.runOnUiThread(() -> showCustomEntryPinDialog(activity, entry, title, subtitle, onAuthenticated, onCancelled));
        } else if (NativeSecretSafeStore.isAuthLockRequired(activity)) {
            authenticateForSafe(activity, title, subtitle, onAuthenticated, onCancelled);
        } else {
            activity.runOnUiThread(onAuthenticated);
        }
    }

    /**
     * Prompts the user for Biometric authentication (with instant fallback to Vault Master PIN).
     */
    public static void authenticateForSafe(@NonNull Activity activity,
                                           @NonNull String title,
                                           @NonNull String subtitle,
                                           @NonNull Runnable onAuthenticated,
                                           @Nullable Runnable onCancelled) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (onCancelled != null) onCancelled.run();
            return;
        }
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) {
                if (onCancelled != null) onCancelled.run();
                return;
            }
            if (canUseBiometrics(activity) && activity instanceof FragmentActivity) {
                launchBiometricPrompt((FragmentActivity) activity, title, subtitle, onAuthenticated, onCancelled);
            } else {
                showPinEntryDialog(activity, title, subtitle, false, onAuthenticated, onCancelled);
            }
        });
    }

    private static boolean canUseBiometrics(@NonNull Context context) {
        try {
            int authenticators = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.BIOMETRIC_WEAK
                : BiometricManager.Authenticators.BIOMETRIC_WEAK;
            return BiometricManager.from(context).canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void launchBiometricPrompt(@NonNull FragmentActivity activity,
                                              @NonNull String title,
                                              @NonNull String subtitle,
                                              @NonNull Runnable onAuthenticated,
                                              @Nullable Runnable onCancelled) {
        try {
            int authenticators = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.BIOMETRIC_WEAK
                : BiometricManager.Authenticators.BIOMETRIC_WEAK;

            BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setNegativeButtonText("Use Vault PIN")
                .setAllowedAuthenticators(authenticators)
                .build();

            BiometricPrompt prompt = new BiometricPrompt(
                activity,
                ContextCompat.getMainExecutor(activity),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                        onAuthenticated.run();
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                        if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON
                            || errorCode == BiometricPrompt.ERROR_LOCKOUT
                            || errorCode == BiometricPrompt.ERROR_LOCKOUT_PERMANENT
                            || errorCode == BiometricPrompt.ERROR_NO_BIOMETRICS
                            || errorCode == BiometricPrompt.ERROR_HW_NOT_PRESENT
                            || errorCode == BiometricPrompt.ERROR_HW_UNAVAILABLE) {
                            showPinEntryDialog(activity, title, subtitle, canUseBiometrics(activity), onAuthenticated, onCancelled);
                        } else if (onCancelled != null) {
                            onCancelled.run();
                        }
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        // Keep BiometricPrompt open for retry
                    }
                });
            prompt.authenticate(info);
        } catch (Throwable ignored) {
            showPinEntryDialog(activity, title, subtitle, false, onAuthenticated, onCancelled);
        }
    }

    private static void showPinEntryDialog(@NonNull Activity activity,
                                           @NonNull String title,
                                           @NonNull String subtitle,
                                           boolean offerBiometrics,
                                           @NonNull Runnable onAuthenticated,
                                           @Nullable Runnable onCancelled) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (onCancelled != null) onCancelled.run();
            return;
        }
        float density = activity.getResources().getDisplayMetrics().density;

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * density);
        box.setPadding(pad, (int) (10 * density), pad, (int) (4 * density));

        TextView sub = new TextView(activity);
        sub.setText(subtitle);
        sub.setTextColor(0xFF9AA4B2);
        sub.setTextSize(12.5f);
        sub.setPadding(0, 0, 0, (int) (8 * density));
        box.addView(sub);

        EditText pinInput = createInput(activity, "Enter Vault Master PIN (4-8 digits)",
            InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, density);
        pinInput.setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
        box.addView(pinInput);

        final boolean[] handled = {false};
        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
        b.setTitle(title)
            .setView(box)
            .setPositiveButton("Unlock", null)
            .setNegativeButton("Cancel", (d, w) -> {
                handled[0] = true;
                if (onCancelled != null) onCancelled.run();
            });
        if (offerBiometrics && activity instanceof FragmentActivity) {
            b.setNeutralButton("Biometrics", (d, w) -> {
                handled[0] = true;
                launchBiometricPrompt((FragmentActivity) activity, title, subtitle, onAuthenticated, onCancelled);
            });
        }

        AlertDialog dlg = b.create();
        if (dlg.getWindow() != null) dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dlg.setOnDismissListener(d -> {
            if (!handled[0] && onCancelled != null) onCancelled.run();
        });
        dlg.show();
        StudioDialogHelper.styleCreatedDialog(activity, dlg);

        Button okBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        if (okBtn != null) {
            okBtn.setOnClickListener(v -> {
                String entered = pinInput.getText().toString().trim();
                if (NativeSecretSafeStore.verifySafePin(activity, entered)) {
                    handled[0] = true;
                    dlg.dismiss();
                    onAuthenticated.run();
                } else {
                    Toast.makeText(activity, "Incorrect Vault PIN", Toast.LENGTH_SHORT).show();
                    pinInput.setText("");
                }
            });
        }
    }

    private static void showCustomEntryPinDialog(@NonNull Activity activity,
                                                 @NonNull NativeSecretSafeStore.SafeEntry entry,
                                                 @NonNull String title,
                                                 @NonNull String subtitle,
                                                 @NonNull Runnable onAuthenticated,
                                                 @Nullable Runnable onCancelled) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (onCancelled != null) onCancelled.run();
            return;
        }
        float density = activity.getResources().getDisplayMetrics().density;

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * density);
        box.setPadding(pad, (int) (10 * density), pad, (int) (4 * density));

        TextView sub = new TextView(activity);
        sub.setText(subtitle);
        sub.setTextColor(0xFF9AA4B2);
        sub.setTextSize(12.5f);
        sub.setPadding(0, 0, 0, (int) (8 * density));
        box.addView(sub);

        EditText pinInput = createInput(activity, "Enter File PIN (4-8 digits)",
            InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, density);
        pinInput.setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
        box.addView(pinInput);

        final boolean[] handled = {false};
        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
        b.setTitle(title)
            .setView(box)
            .setPositiveButton("Unlock", null)
            .setNegativeButton("Cancel", (d, w) -> {
                handled[0] = true;
                if (onCancelled != null) onCancelled.run();
            });

        AlertDialog dlg = b.create();
        if (dlg.getWindow() != null) dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dlg.setOnDismissListener(d -> {
            if (!handled[0] && onCancelled != null) onCancelled.run();
        });
        dlg.show();
        StudioDialogHelper.styleCreatedDialog(activity, dlg);

        Button okBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        if (okBtn != null) {
            okBtn.setOnClickListener(v -> {
                String entered = pinInput.getText().toString().trim();
                if (NativeSecretSafeStore.verifyEntryPin(activity, entry, entered)) {
                    handled[0] = true;
                    dlg.dismiss();
                    onAuthenticated.run();
                } else {
                    Toast.makeText(activity, "Incorrect File PIN", Toast.LENGTH_SHORT).show();
                    pinInput.setText("");
                }
            });
        }
    }

    /**
     * Prompts the user to set (or change) the Vault Master PIN.
     * On first-time vault open, offers "Set Master PIN" and "Skip for now".
     */
    public static void promptSetMasterPin(@NonNull Activity activity,
                                          boolean isFirstTime,
                                          boolean isChanging,
                                          @NonNull Runnable onPinSaved,
                                          @Nullable Runnable onSkippedOrCancelled) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (onSkippedOrCancelled != null) onSkippedOrCancelled.run();
            return;
        }
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            float density = activity.getResources().getDisplayMetrics().density;

            LinearLayout box = new LinearLayout(activity);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = (int) (20 * density);
            box.setPadding(pad, (int) (10 * density), pad, (int) (4 * density));

            TextView msg = new TextView(activity);
            if (isFirstTime) {
                msg.setText("Welcome to Secret Vault.\nSet a 4\u20138 digit Master PIN to protect your passwords, PINs, encryption keys, API keys, scripts, and locked files (Biometrics enabled automatically).");
            } else if (isChanging) {
                msg.setText("Choose a new 4\u20138 digit Vault Master PIN (PBKDF2-HMAC-SHA512 hardened).");
            } else {
                msg.setText("Set a 4\u20138 digit Vault Master PIN to gate vault access, credential auto-fill, and -v vault script execution.");
            }
            msg.setTextColor(0xFF9AA4B2);
            msg.setTextSize(12.5f);
            msg.setPadding(0, 0, 0, (int) (8 * density));
            box.addView(msg);

            EditText pin1 = createInput(activity, "Master PIN (4-8 digits)",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, density);
            pin1.setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
            EditText pin2 = createInput(activity, "Confirm Master PIN",
                InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, density);
            pin2.setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
            box.addView(pin1);
            box.addView(pin2);

            final boolean[] saved = {false};
            MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
            b.setTitle(isFirstTime ? "Set Vault Master PIN" : (isChanging ? "Change Master PIN" : "Set Master PIN"))
                .setView(box)
                .setPositiveButton("Save & Lock", null)
                .setNegativeButton(isFirstTime ? "Skip for now" : "Cancel", (d, w) -> {
                    if (onSkippedOrCancelled != null) onSkippedOrCancelled.run();
                });

            AlertDialog dlg = b.create();
            if (dlg.getWindow() != null) dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dlg.setOnDismissListener(d -> {
                if (!saved[0] && onSkippedOrCancelled != null) onSkippedOrCancelled.run();
            });
            dlg.show();
            StudioFontHelper.applyToDialog(activity, dlg);

            Button saveBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
            if (saveBtn != null) {
                saveBtn.setOnClickListener(v -> {
                    String p1 = pin1.getText().toString().trim();
                    String p2 = pin2.getText().toString().trim();
                    if (p1.length() < 4 || p1.length() > 8) {
                        Toast.makeText(activity, "PIN must be 4 to 8 digits", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!p1.equals(p2)) {
                        Toast.makeText(activity, "PINs do not match", Toast.LENGTH_SHORT).show();
                        pin2.setText("");
                        return;
                    }
                    if (NativeSecretSafeStore.setSafePin(activity, p1)) {
                        saved[0] = true;
                        NativeSecretSafeStore.setEncryptionEnabled(activity, true);
                        NativeSecretSafeStore.setPinLockEnabled(activity, true);
                        dlg.dismiss();
                        Toast.makeText(activity, "Vault Master PIN active", Toast.LENGTH_SHORT).show();
                        onPinSaved.run();
                    } else {
                        Toast.makeText(activity, "Failed saving PIN", Toast.LENGTH_SHORT).show();
                    }
                });
            }
        });
    }

    /**
     * Prompts the user when saving a {@code -v} vault file/script or locking an imported file:
     * choose either **Use Vault Master PIN** or **Set New PIN for This File**.
     */
    public static void promptChoosePinModeForVaultFile(@NonNull Activity activity,
                                                       @NonNull String fileLabel,
                                                       @NonNull PinModeCallback callback) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            callback.onChosen(true, null);
            return;
        }
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) {
                callback.onChosen(true, null);
                return;
            }
            final boolean[] decided = {false};
            MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
            b.setTitle("Protect '" + fileLabel + "'")
                .setMessage("Choose how this vault file should be PIN-protected when opened or executed from the terminal:")
                .setPositiveButton("Use Vault Master PIN", (d, w) -> {
                    decided[0] = true;
                    callback.onChosen(true, null);
                })
                .setNeutralButton("Set New File PIN", (d, w) -> {
                    decided[0] = true;
                    showSetCustomFilePinDialog(activity, fileLabel, callback);
                })
                .setNegativeButton("Cancel", (d, w) -> {
                    decided[0] = true;
                    callback.onChosen(true, null);
                });
            AlertDialog dlg = b.create();
            dlg.setOnDismissListener(d -> {
                if (!decided[0]) callback.onChosen(true, null);
            });
            dlg.show();
            StudioFontHelper.applyToDialog(activity, dlg);
        });
    }

    private static void showSetCustomFilePinDialog(@NonNull Activity activity,
                                                   @NonNull String fileLabel,
                                                   @NonNull PinModeCallback callback) {
        float density = activity.getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * density);
        box.setPadding(pad, (int) (10 * density), pad, (int) (4 * density));

        EditText p1 = createInput(activity, "New File PIN (4-8 digits)",
            InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, density);
        p1.setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
        EditText p2 = createInput(activity, "Confirm File PIN",
            InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, density);
        p2.setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
        box.addView(p1);
        box.addView(p2);

        final boolean[] decided = {false};
        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
        b.setTitle("Custom PIN for '" + fileLabel + "'")
            .setView(box)
            .setPositiveButton("Set File PIN", null)
            .setNegativeButton("Use Master PIN Instead", (d, w) -> {
                decided[0] = true;
                callback.onChosen(true, null);
            });

        AlertDialog dlg = b.create();
        if (dlg.getWindow() != null) dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dlg.setOnDismissListener(d -> {
            if (!decided[0]) callback.onChosen(true, null);
        });
        dlg.show();
        StudioDialogHelper.styleCreatedDialog(activity, dlg);

        Button ok = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        if (ok != null) {
            ok.setOnClickListener(v -> {
                String s1 = p1.getText().toString().trim();
                String s2 = p2.getText().toString().trim();
                if (s1.length() < 4 || s1.length() > 8) {
                    Toast.makeText(activity, "PIN must be 4 to 8 digits", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!s1.equals(s2)) {
                    Toast.makeText(activity, "PINs do not match", Toast.LENGTH_SHORT).show();
                    p2.setText("");
                    return;
                }
                decided[0] = true;
                dlg.dismiss();
                callback.onChosen(false, s1);
            });
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* Live Auto-Detection Popups (Autofill Password/PIN/API Key, Issued Key, Key Needed)   */
    /* ------------------------------------------------------------------------------------ */

    /**
     * Improved popup shown when terminal detects a password, PIN, passphrase, or API key prompt:
     * offers instant Auto-Fill for the matched secret, Pick from Vault, or Type Manually.
     */
    public static void promptAutoFill(@NonNull Activity activity,
                                      @NonNull String promptLabel,
                                      @Nullable NativeSecretSafeStore.SafeEntry matched,
                                      @NonNull SecretSelectCallback onInject,
                                      @Nullable Runnable onDismissed) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (onDismissed != null) onDismissed.run();
            return;
        }
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) {
                if (onDismissed != null) onDismissed.run();
                return;
            }
            final boolean[] handled = {false};
            MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
            if (matched != null) {
                b.setTitle("Secret Vault Auto-Fill")
                    .setMessage("Detected prompt: " + promptLabel + "\n\nMatched secret: " + matched.name
                        + " (" + matched.folder + ")")
                    .setPositiveButton("Auto-Fill '" + matched.name + "'", (d, w) -> {
                        handled[0] = true;
                        authenticateForEntry(activity, matched,
                            "Auto-Fill Credential",
                            "Authenticate to fill '" + matched.name + "'",
                            () -> onInject.onSecretChosen(matched),
                            onDismissed);
                    })
                    .setNeutralButton("Pick from Vault", (d, w) -> {
                        handled[0] = true;
                        showVaultSecretPicker(activity, promptLabel, false, onInject, onDismissed);
                    })
                    .setNegativeButton("Type Manually", (d, w) -> {
                        handled[0] = true;
                        if (onDismissed != null) onDismissed.run();
                    });
            } else {
                b.setTitle("Vault Secret Detected")
                    .setMessage("Prompt detected: " + promptLabel + "\nWould you like to fill a saved password, PIN, or API key from Secret Vault?")
                    .setPositiveButton("Pick from Vault", (d, w) -> {
                        handled[0] = true;
                        showVaultSecretPicker(activity, promptLabel, false, onInject, onDismissed);
                    })
                    .setNegativeButton("Type Manually", (d, w) -> {
                        handled[0] = true;
                        if (onDismissed != null) onDismissed.run();
                    });
            }
            AlertDialog dlg = b.create();
            dlg.setOnDismissListener(d -> {
                if (!handled[0] && onDismissed != null) onDismissed.run();
            });
            dlg.show();
            StudioFontHelper.applyToDialog(activity, dlg);
        });
    }

    /**
     * Shown when terminal output indicates an encryption key or API key is needed
     * (e.g. {@code Permission denied (publickey)} or missing API token env var).
     */
    public static void promptKeyNeeded(@NonNull Activity activity,
                                       @NonNull String needSummary,
                                       @NonNull SecretSelectCallback onSelected,
                                       @Nullable Runnable onDismissed) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (onDismissed != null) onDismissed.run();
            return;
        }
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            final boolean[] handled = {false};
            MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
            b.setTitle("Key / Token Needed")
                .setMessage(needSummary + "\n\nSelect a stored Encryption Key or API Key from Secret Vault to use right now:")
                .setPositiveButton("Select from Vault", (d, w) -> {
                    handled[0] = true;
                    showVaultSecretPicker(activity, needSummary, true, onSelected, onDismissed);
                })
                .setNeutralButton("Open Vault", (d, w) -> {
                    handled[0] = true;
                    StudioVaultActivity.launch(activity);
                    if (onDismissed != null) onDismissed.run();
                })
                .setNegativeButton("Dismiss", (d, w) -> {
                    handled[0] = true;
                    if (onDismissed != null) onDismissed.run();
                });
            AlertDialog dlg = b.create();
            dlg.setOnDismissListener(d -> {
                if (!handled[0] && onDismissed != null) onDismissed.run();
            });
            dlg.show();
            StudioFontHelper.applyToDialog(activity, dlg);
        });
    }

    private static void showVaultSecretPicker(@NonNull Activity activity,
                                              @NonNull String promptLabel,
                                              boolean keysAndApiOnly,
                                              @NonNull SecretSelectCallback onSelected,
                                              @Nullable Runnable onDismissed) {
        Runnable openList = () -> {
            List<NativeSecretSafeStore.SafeEntry> all = NativeSecretSafeStore.listAll(activity);
            java.util.ArrayList<NativeSecretSafeStore.SafeEntry> filtered = new java.util.ArrayList<>();
            for (NativeSecretSafeStore.SafeEntry e : all) {
                if (e.isBinary) continue;
                if (keysAndApiOnly) {
                    if (e.type == NativeSecretSafeStore.EntryType.KEY || e.type == NativeSecretSafeStore.EntryType.API_KEY) {
                        filtered.add(e);
                    }
                } else {
                    if (e.type == NativeSecretSafeStore.EntryType.PASSWORD
                        || e.type == NativeSecretSafeStore.EntryType.PIN
                        || e.type == NativeSecretSafeStore.EntryType.API_KEY
                        || e.type == NativeSecretSafeStore.EntryType.KEY) {
                        filtered.add(e);
                    }
                }
            }
            if (filtered.isEmpty()) {
                Toast.makeText(activity, "No matching secrets stored in Vault yet", Toast.LENGTH_SHORT).show();
                if (onDismissed != null) onDismissed.run();
                return;
            }
            String[] labels = new String[filtered.size()];
            for (int i = 0; i < filtered.size(); i++) {
                NativeSecretSafeStore.SafeEntry e = filtered.get(i);
                labels[i] = e.name + "  [" + e.folder + "]";
            }
            MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
            b.setTitle("Pick Secret for " + promptLabel)
                .setItems(labels, (d, which) -> {
                    NativeSecretSafeStore.SafeEntry chosen = filtered.get(which);
                    if (chosen.hasCustomPin()) {
                        authenticateForEntry(activity, chosen, "Unlock " + chosen.name,
                            "Enter custom PIN for '" + chosen.name + "'",
                            () -> onSelected.onSecretChosen(chosen), onDismissed);
                    } else {
                        onSelected.onSecretChosen(chosen);
                    }
                })
                .setNegativeButton("Cancel", (d, w) -> {
                    if (onDismissed != null) onDismissed.run();
                });
            StudioDialogHelper.showThemedDialog(b);
        };

        if (NativeSecretSafeStore.isAuthLockRequired(activity)) {
            authenticateForSafe(activity, "Unlock Secret Vault",
                "Authenticate to browse Vault secrets", openList, onDismissed);
        } else {
            openList.run();
        }
    }

    /**
     * Prompts the user to name &amp; save a newly detected encryption key, API key, PIN, or password.
     */
    public static void promptNameAndSave(@NonNull Activity activity,
                                         @NonNull NativeSecretSafeStore.EntryType type,
                                         @NonNull String defaultName,
                                         @NonNull String contextKey,
                                         @NonNull String secretValue,
                                         @NonNull String fingerprint) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            float density = activity.getResources().getDisplayMetrics().density;
            boolean encOn = NativeSecretSafeStore.isEncryptionEnabled(activity);

            LinearLayout container = new LinearLayout(activity);
            container.setOrientation(LinearLayout.VERTICAL);
            int pad = (int) (20 * density);
            container.setPadding(pad, (int) (12 * density), pad, (int) (6 * density));

            String kindLabel;
            String explanation;
            switch (type) {
                case API_KEY:
                    kindLabel = "API Key";
                    explanation = "API key detected (" + contextKey + "). Save it into Vault \u2192 API Keys:";
                    break;
                case KEY:
                    kindLabel = "Encryption Key";
                    explanation = "New encryption key issued (" + contextKey + "). Save it into Vault \u2192 Encryption Keys:";
                    break;
                case PIN:
                    kindLabel = "PIN";
                    explanation = "PIN input finalized (" + contextKey + "). Save it into Vault \u2192 PINs:";
                    break;
                default:
                    kindLabel = "Password";
                    explanation = "Password input finalized (" + contextKey + "). Save it for automatic prompt fill:";
                    break;
            }

            TextView msg = new TextView(activity);
            msg.setText(explanation);
            msg.setTextColor(0xFF9AA4B2);
            msg.setTextSize(13f);
            msg.setPadding(0, 0, 0, (int) (10 * density));
            container.addView(msg);

            EditText nameInput = createInput(activity, kindLabel + " name",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, density);
            nameInput.setText(defaultName);
            nameInput.setSelection(defaultName.length());
            container.addView(nameInput);

            MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
            b.setTitle("Save " + kindLabel + " to Secret Vault")
                .setView(container)
                .setPositiveButton(encOn ? "Encrypt & Save" : "Save", (d, w) -> {
                    String chosen = nameInput.getText().toString().trim();
                    if (chosen.isEmpty()) chosen = defaultName;
                    NativeSecretSafeStore.SafeEntry entry = new NativeSecretSafeStore.SafeEntry(
                        UUID.randomUUID().toString(), type, chosen, secretValue, contextKey, fingerprint, System.currentTimeMillis());
                    boolean updated = NativeSecretSafeStore.upsertEntry(activity, entry);
                    Toast.makeText(activity,
                        updated
                            ? kindLabel + " '" + chosen + "' updated in Secret Vault"
                            : kindLabel + " '" + chosen + (encOn ? "' encrypted & saved to Secret Vault" : "' saved to Secret Vault"),
                        Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Dismiss", null);
            StudioDialogHelper.showThemedDialog(b);
        });
    }

    @NonNull
    private static EditText createInput(@NonNull Activity activity, @NonNull String hint, int inputType, float density) {
        EditText et = new EditText(activity);
        et.setHint(hint);
        et.setHintTextColor(0xFF8B949E);
        et.setTextColor(0xFFECEFF1);
        et.setTextSize(13.5f);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setPadding((int) (14 * density), (int) (11 * density), (int) (14 * density), (int) (11 * density));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF222730);
        bg.setCornerRadius(16f * density);
        bg.setStroke((int) (1f * density), 0xFF333B45);
        et.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, (int) (4 * density), 0, (int) (6 * density));
        et.setLayoutParams(lp);
        return et;
    }
}
