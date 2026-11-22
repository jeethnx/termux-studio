package com.termux.app.custom;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.SwitchCompat;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;
import androidx.fragment.app.FragmentActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Material 3 Charcoal UI for **Native Secret Safe**:
 * <ul>
 *   <li>Displays the active cryptographic encryption grade (StrongBox HSM / Hardware TEE
 *       AES-256-GCM + HKDF-SHA512 + PBKDF2-HMAC-SHA512).</li>
 *   <li>Includes an **Encrypt Safe** switch and a **Set PIN &amp; Biometric Lock** switch directly on
 *       the popup so users can choose whether the safe is encrypted and whether PIN/Biometrics are
 *       required to open the safe and automatically use saved passwords &amp; keys.</li>
 *   <li>Opens directly to the **Keys** tab, with two theme-accented icon tabs: **Keys** and **Passwords**
 *       (cursor + 3 asterisks).</li>
 *   <li>Swipe any row left to reveal a red trashcan button; tapping it shows a confirmation dialog
 *       before deleting.</li>
 * </ul>
 */
public final class NativeSecretSafeDialog {

    private static final String MASK = "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022";
    private static final int COLOR_INACTIVE_TAB = 0xFF8B949E;
    private static final int COLOR_DELETE_RED = 0xFFFF3B30;

    private NativeSecretSafeDialog() {}

    /**
     * Opens Native Secret Safe. When PIN &amp; Biometric Lock is enabled, requires biometric or
     * Safe PIN authentication before displaying any stored keys or passwords.
     */
    public static void show(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (NativeSecretSafeStore.isAuthLockRequired(activity)) {
                authenticateForSafe(
                    activity,
                    "Unlock Native Secret Safe",
                    "Authenticate with Biometrics or Safe PIN to access keys & passwords",
                    () -> showInternal(activity),
                    null
                );
            } else {
                showInternal(activity);
            }
        });
    }

    /**
     * Prompts the user for Biometric authentication (with instant fallback to their Safe PIN).
     * Used to gate opening the Safe, disabling encryption/lock, and automatic password/key usage.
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
                .setNegativeButtonText("Use Safe PIN")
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
                        // BiometricPrompt stays open for retry or "Use Safe PIN"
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

        EditText pinInput = createInput(activity, "Enter Safe PIN (4-8 digits)",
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
        if (dlg.getWindow() != null) {
            dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        dlg.setOnDismissListener(d -> {
            if (!handled[0] && onCancelled != null) {
                onCancelled.run();
            }
        });
        dlg.show();
        StudioFontHelper.applyToDialog(activity, dlg);

        Button okBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        if (okBtn != null) {
            okBtn.setOnClickListener(v -> {
                String entered = pinInput.getText().toString().trim();
                if (NativeSecretSafeStore.verifySafePin(activity, entered)) {
                    handled[0] = true;
                    dlg.dismiss();
                    onAuthenticated.run();
                } else {
                    Toast.makeText(activity, "Incorrect Safe PIN", Toast.LENGTH_SHORT).show();
                    pinInput.setText("");
                }
            });
        }
    }

    private static void showSetPinDialog(@NonNull Activity activity,
                                         boolean isChanging,
                                         @NonNull Runnable onPinSaved,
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

        TextView msg = new TextView(activity);
        msg.setText(isChanging
            ? "Choose a new 4-8 digit Safe PIN (PBKDF2-HMAC-SHA512 hardened). Biometrics will also work automatically."
            : "Set a 4-8 digit Safe PIN to protect keys & passwords. When enabled, Biometrics or this PIN is required to open the safe and auto-fill credentials.");
        msg.setTextColor(0xFF9AA4B2);
        msg.setTextSize(12.5f);
        msg.setPadding(0, 0, 0, (int) (8 * density));
        box.addView(msg);

        EditText pin1 = createInput(activity, "New Safe PIN (4-8 digits)",
            InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, density);
        pin1.setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
        EditText pin2 = createInput(activity, "Confirm Safe PIN",
            InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD, density);
        pin2.setFilters(new InputFilter[] { new InputFilter.LengthFilter(8) });
        box.addView(pin1);
        box.addView(pin2);

        final boolean[] saved = {false};
        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
        b.setTitle(isChanging ? "Change Safe PIN" : "Set Native Secret Safe PIN")
            .setView(box)
            .setPositiveButton("Save & Lock", null)
            .setNegativeButton("Cancel", (d, w) -> {
                if (onCancelled != null) onCancelled.run();
            });

        AlertDialog dlg = b.create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
        dlg.setOnDismissListener(d -> {
            if (!saved[0] && onCancelled != null) {
                onCancelled.run();
            }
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
                    Toast.makeText(activity,
                        "Safe PIN set · MAX GRADE encryption & Biometric/PIN lock active",
                        Toast.LENGTH_LONG).show();
                    onPinSaved.run();
                } else {
                    Toast.makeText(activity, "Failed saving Safe PIN", Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    private static void showInternal(@NonNull Activity activity) {
        final float density = activity.getResources().getDisplayMetrics().density;
        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding((int) (18 * density), (int) (16 * density), (int) (18 * density), (int) (14 * density));

        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF161B22);
        cardBg.setCornerRadius(24f * density);
        cardBg.setStroke((int) (1.5f * density), palette.primary);
        root.setBackground(cardBg);

        // Header Row: Title + Encryption Grade Badge + Re-Key button
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(activity);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(activity);
        title.setText("Native Secret Safe");
        title.setTextSize(17.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(palette.primary);
        titleCol.addView(title);

        final TextView cryptoGradeBadge = new TextView(activity);
        cryptoGradeBadge.setTextSize(10.5f);
        cryptoGradeBadge.setTypeface(Typeface.DEFAULT_BOLD);
        cryptoGradeBadge.setPadding(0, (int) (2 * density), 0, 0);
        titleCol.addView(cryptoGradeBadge);

        headerRow.addView(titleCol);

        final Button rekeyBtn = createPillButton(activity, "Re-Key", 0xFF252A30, palette.primary, density);
        LinearLayout.LayoutParams rekeyLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, (int) (30 * density));
        rekeyLp.setMargins((int) (8 * density), 0, 0, 0);
        headerRow.addView(rekeyBtn, rekeyLp);
        root.addView(headerRow);

        // Security Controls Card: Encrypt Safe switch + Set PIN & Biometric Lock switch
        LinearLayout securityCard = new LinearLayout(activity);
        securityCard.setOrientation(LinearLayout.VERTICAL);
        securityCard.setPadding((int) (12 * density), (int) (9 * density), (int) (12 * density), (int) (9 * density));
        GradientDrawable secBg = new GradientDrawable();
        secBg.setColor(0xFF1D232A);
        secBg.setCornerRadius(14f * density);
        secBg.setStroke((int) (1f * density), 0xFF2D333B);
        securityCard.setBackground(secBg);
        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        secLp.setMargins(0, (int) (10 * density), 0, (int) (6 * density));
        securityCard.setLayoutParams(secLp);

        // Row 1: Encrypt Safe switch
        LinearLayout encRow = new LinearLayout(activity);
        encRow.setOrientation(LinearLayout.HORIZONTAL);
        encRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout encLabels = new LinearLayout(activity);
        encLabels.setOrientation(LinearLayout.VERTICAL);
        encLabels.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView encTitle = new TextView(activity);
        encTitle.setText("Encrypt Safe");
        encTitle.setTextColor(0xFFECEFF1);
        encTitle.setTextSize(13f);
        encTitle.setTypeface(Typeface.DEFAULT_BOLD);
        encLabels.addView(encTitle);

        final TextView encSub = new TextView(activity);
        encSub.setTextColor(0xFF8B949E);
        encSub.setTextSize(10.5f);
        encLabels.addView(encSub);

        final SwitchCompat encryptSwitch = createThemedSwitch(activity, palette.primary);
        encRow.addView(encLabels);
        encRow.addView(encryptSwitch);
        securityCard.addView(encRow);

        // Subtle divider between switches
        View secDivider = new View(activity);
        secDivider.setBackgroundColor(0xFF2D333B);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, (int) (0.75f * density)));
        divLp.setMargins(0, (int) (7 * density), 0, (int) (7 * density));
        securityCard.addView(secDivider, divLp);

        // Row 2: Set PIN & Biometric Lock switch + Change PIN pill
        LinearLayout pinRow = new LinearLayout(activity);
        pinRow.setOrientation(LinearLayout.HORIZONTAL);
        pinRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout pinLabels = new LinearLayout(activity);
        pinLabels.setOrientation(LinearLayout.VERTICAL);
        pinLabels.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView pinTitle = new TextView(activity);
        pinTitle.setText("Set PIN & Biometric Lock");
        pinTitle.setTextColor(0xFFECEFF1);
        pinTitle.setTextSize(13f);
        pinTitle.setTypeface(Typeface.DEFAULT_BOLD);
        pinLabels.addView(pinTitle);

        final TextView pinSub = new TextView(activity);
        pinSub.setTextColor(0xFF8B949E);
        pinSub.setTextSize(10.5f);
        pinLabels.addView(pinSub);

        final Button changePinBtn = createPillButton(activity, "Change PIN", 0xFF252A30, palette.primary, density);
        changePinBtn.setTextSize(10.5f);
        LinearLayout.LayoutParams cpLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, (int) (26 * density));
        cpLp.setMargins((int) (4 * density), 0, (int) (6 * density), 0);

        final SwitchCompat pinSwitch = createThemedSwitch(activity, palette.primary);
        pinRow.addView(pinLabels);
        pinRow.addView(changePinBtn, cpLp);
        pinRow.addView(pinSwitch);
        securityCard.addView(pinRow);

        root.addView(securityCard);

        // Two-Tab Bar: Keys (key icon) | Passwords (cursor + 3 asterisks icon)
        LinearLayout tabBar = new LinearLayout(activity);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tabBarLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabBarLp.setMargins(0, (int) (8 * density), 0, (int) (8 * density));
        tabBar.setLayoutParams(tabBarLp);

        final TabViews keysTab = createTabButton(activity, R.drawable.ic_safe_key, "Keys", density);
        final TabViews passTab = createTabButton(activity, R.drawable.ic_safe_password, "Passwords", density);
        tabBar.addView(keysTab.container, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabBar.addView(passTab.container, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(tabBar);

        TextView swipeHint = new TextView(activity);
        swipeHint.setText("Tap to reveal/copy  \u00b7  Swipe left to delete");
        swipeHint.setTextSize(11f);
        swipeHint.setTextColor(0xFF7D8590);
        swipeHint.setPadding(0, 0, 0, (int) (6 * density));
        root.addView(swipeHint);

        // Dynamic bounded scroll area
        final int maxListHeight = (int) (310 * density);
        ScrollView scrollView = new ScrollView(activity) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxListHeight, View.MeasureSpec.AT_MOST));
            }
        };
        scrollView.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        final LinearLayout listContainer = new LinearLayout(activity);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        scrollView.addView(listContainer);
        root.addView(scrollView);

        // Footer Buttons: + Add | Close
        LinearLayout footerRow = new LinearLayout(activity);
        footerRow.setOrientation(LinearLayout.HORIZONTAL);
        footerRow.setGravity(Gravity.END);
        footerRow.setPadding(0, (int) (12 * density), 0, 0);

        final Button addBtn = createPillButton(activity, "+ Add Key", palette.primary, 0xFF121417, density);
        Button closeBtn = createPillButton(activity, "Close", 0xFF252A30, 0xFFECEFF1, density);
        LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, (int) (38 * density));
        footLp.setMargins((int) (8 * density), 0, 0, 0);
        footerRow.addView(addBtn, footLp);
        footerRow.addView(closeBtn, footLp);
        root.addView(footerRow);

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setView(root);
        final AlertDialog dialog = builder.create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        final boolean[] syncingSwitches = {false};
        final Runnable refreshSecurityUi = () -> {
            syncingSwitches[0] = true;
            try {
                boolean encOn = NativeSecretSafeStore.isEncryptionEnabled(activity);
                boolean pinOn = NativeSecretSafeStore.isAuthLockRequired(activity);
                boolean hasPin = NativeSecretSafeStore.hasSafePin(activity);

                cryptoGradeBadge.setText(NativeSecretSafeStore.getEncryptionTierLabel(activity));
                cryptoGradeBadge.setTextColor(encOn ? palette.primaryLight : 0xFFFFB74D);

                rekeyBtn.setVisibility(encOn ? View.VISIBLE : View.GONE);
                encryptSwitch.setChecked(encOn);
                encSub.setText(encOn
                    ? NativeSecretSafeStore.getHardwareBackendName(activity) + " · AES-256-GCM + HKDF-SHA512"
                    : "Off · Stored unencrypted (tap switch to encrypt)");

                pinSwitch.setChecked(pinOn);
                pinSub.setText(pinOn
                    ? "Active · PIN or Biometrics required for auto-fill & keys"
                    : (hasPin ? "Paused · Auto-fill works without prompt"
                        : "Off · Set PIN to require PIN/Biometrics for auto-fill & keys"));
                changePinBtn.setVisibility(hasPin ? View.VISIBLE : View.GONE);

                if (dialog.getWindow() != null) {
                    if (encOn || pinOn) {
                        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                    } else {
                        dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
                    }
                }
            } finally {
                syncingSwitches[0] = false;
            }
        };

        rekeyBtn.setOnClickListener(v -> {
            Runnable doRekey = () -> {
                boolean ok = NativeSecretSafeStore.reEncryptAllNow(activity);
                refreshSecurityUi.run();
                Toast.makeText(activity, ok
                    ? "Rotated 256-bit StrongBox/TEE DEK & HKDF-SHA512 subkeys"
                    : "Key rotation failed", Toast.LENGTH_SHORT).show();
            };
            if (NativeSecretSafeStore.isAuthLockRequired(activity)) {
                authenticateForSafe(activity, "Rotate Safe Keys", "Authenticate to rotate 256-bit encryption key", doRekey, null);
            } else {
                doRekey.run();
            }
        });

        encryptSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (syncingSwitches[0]) return;
            if (isChecked) {
                boolean ok = NativeSecretSafeStore.setEncryptionEnabled(activity, true);
                refreshSecurityUi.run();
                Toast.makeText(activity, ok
                    ? "Encrypted safe with " + NativeSecretSafeStore.getHardwareBackendName(activity) + " AES-256-GCM + HKDF-SHA512"
                    : "Encryption failed", Toast.LENGTH_SHORT).show();
            } else {
                Runnable disableEnc = () -> {
                    NativeSecretSafeStore.setEncryptionEnabled(activity, false);
                    refreshSecurityUi.run();
                    Toast.makeText(activity, "Safe encryption turned OFF (standard local storage)", Toast.LENGTH_SHORT).show();
                };
                if (NativeSecretSafeStore.isAuthLockRequired(activity)) {
                    authenticateForSafe(
                        activity,
                        "Disable Safe Encryption",
                        "Authenticate to disable encryption & PIN lock",
                        disableEnc,
                        refreshSecurityUi
                    );
                } else {
                    disableEnc.run();
                }
            }
        });

        pinSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (syncingSwitches[0]) return;
            if (isChecked) {
                if (!NativeSecretSafeStore.hasSafePin(activity)) {
                    showSetPinDialog(activity, false, refreshSecurityUi, refreshSecurityUi);
                } else {
                    NativeSecretSafeStore.setEncryptionEnabled(activity, true);
                    NativeSecretSafeStore.setPinLockEnabled(activity, true);
                    refreshSecurityUi.run();
                    Toast.makeText(activity,
                        "PIN & Biometric Lock ON · Required for safe access & automatic keys/passwords",
                        Toast.LENGTH_LONG).show();
                }
            } else {
                authenticateForSafe(
                    activity,
                    "Disable PIN & Biometric Lock",
                    "Authenticate to allow automatic key/password use without prompts",
                    () -> {
                        NativeSecretSafeStore.setPinLockEnabled(activity, false);
                        refreshSecurityUi.run();
                        Toast.makeText(activity, "PIN & Biometric Lock turned OFF", Toast.LENGTH_SHORT).show();
                    },
                    refreshSecurityUi
                );
            }
        });

        changePinBtn.setOnClickListener(v -> authenticateForSafe(
            activity,
            "Change Safe PIN",
            "Verify current Biometrics or Safe PIN first",
            () -> showSetPinDialog(activity, true, refreshSecurityUi, null),
            null
        ));

        final NativeSecretSafeStore.EntryType[] activeTab = {NativeSecretSafeStore.EntryType.KEY};
        final Runnable[] renderList = new Runnable[1];

        Runnable updateTabVisuals = () -> {
            boolean isKeys = activeTab[0] == NativeSecretSafeStore.EntryType.KEY;
            styleTab(keysTab, isKeys, palette.primary);
            styleTab(passTab, !isKeys, palette.primary);
            addBtn.setText(isKeys ? "+ Add Key" : "+ Add Password");
        };

        renderList[0] = () -> {
            updateTabVisuals.run();
            listContainer.removeAllViews();
            List<NativeSecretSafeStore.SafeEntry> entries = NativeSecretSafeStore.listByType(activity, activeTab[0]);
            if (entries.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText(activeTab[0] == NativeSecretSafeStore.EntryType.KEY
                    ? "No keys stored yet.\nGenerated SSH/GPG keys are detected automatically, or tap + Add Key."
                    : "No passwords stored yet.\nEntered terminal passwords are saved automatically and auto-pasted on matching prompts.");
                empty.setTextColor(0xFF9AA4B2);
                empty.setTextSize(12.5f);
                empty.setPadding((int) (6 * density), (int) (14 * density), (int) (6 * density), (int) (14 * density));
                listContainer.addView(empty);
            } else {
                for (NativeSecretSafeStore.SafeEntry entry : entries) {
                    listContainer.addView(createSwipeableRow(activity, entry, palette, density, renderList[0]));
                }
            }
            StudioFontHelper.applyGlobalFont(activity, listContainer);
            root.requestLayout();
        };

        keysTab.container.setOnClickListener(v -> {
            activeTab[0] = NativeSecretSafeStore.EntryType.KEY;
            renderList[0].run();
        });
        passTab.container.setOnClickListener(v -> {
            activeTab[0] = NativeSecretSafeStore.EntryType.PASSWORD;
            renderList[0].run();
        });

        addBtn.setOnClickListener(v -> showManualAddDialog(activity, activeTab[0], density, renderList[0]));

        refreshSecurityUi.run();
        renderList[0].run();
        StudioFontHelper.applyGlobalFont(activity, root);

        closeBtn.setOnClickListener(v -> dialog.dismiss());
        dialog.show();
    }

    /**
     * Prompts the user to name a newly detected generated key or finalized password,
     * saves it into {@link NativeSecretSafeStore}, and confirms with a Toast.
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

            TextView msg = new TextView(activity);
            msg.setText(type == NativeSecretSafeStore.EntryType.KEY
                ? "New key detected (" + contextKey + "). Name it to save in Native Secret Safe:"
                : "Password input finalized (" + contextKey + "). Name it to save and enable auto-paste:");
            msg.setTextColor(0xFF9AA4B2);
            msg.setTextSize(13f);
            msg.setPadding(0, 0, 0, (int) (10 * density));
            container.addView(msg);

            EditText nameInput = createInput(activity, type == NativeSecretSafeStore.EntryType.KEY ? "Key name" : "Password label",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, density);
            nameInput.setText(defaultName);
            nameInput.setSelection(defaultName.length());
            container.addView(nameInput);

            MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
            b.setTitle(type == NativeSecretSafeStore.EntryType.KEY ? "Save Key to Secret Safe" : "Save Password to Secret Safe")
                .setView(container)
                .setPositiveButton(encOn ? "Encrypt & Save" : "Save", (d, w) -> {
                    String chosen = nameInput.getText().toString().trim();
                    if (chosen.isEmpty()) chosen = defaultName;
                    NativeSecretSafeStore.SafeEntry entry = new NativeSecretSafeStore.SafeEntry(
                        UUID.randomUUID().toString(), type, chosen, secretValue, contextKey, fingerprint, System.currentTimeMillis());
                    boolean updated = NativeSecretSafeStore.upsertEntry(activity, entry);
                    String kind = type == NativeSecretSafeStore.EntryType.KEY ? "Key" : "Password";
                    Toast.makeText(activity,
                        updated
                            ? kind + " '" + chosen + "' updated in Native Secret Safe"
                            : kind + " '" + chosen + (encOn ? "' encrypted & saved to Native Secret Safe" : "' saved to Native Secret Safe"),
                        Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Dismiss", null);
            StudioDialogHelper.showThemedDialog(b);
        });
    }

    private static void showManualAddDialog(@NonNull Activity activity,
                                            @NonNull NativeSecretSafeStore.EntryType type,
                                            float density,
                                            @NonNull Runnable onSaved) {
        boolean encOn = NativeSecretSafeStore.isEncryptionEnabled(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * density);
        box.setPadding(pad, (int) (10 * density), pad, (int) (4 * density));

        EditText nameInput = createInput(activity,
            type == NativeSecretSafeStore.EntryType.KEY ? "Name (e.g. GitHub SSH Key)" : "Label (e.g. Home Server SFTP)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, density);
        EditText ctxInput = createInput(activity,
            type == NativeSecretSafeStore.EntryType.KEY ? "Path or Env Name (optional)" : "Match prompt/host (e.g. user@192.168.0.15 or sudo)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, density);
        EditText secretInput = createInput(activity,
            type == NativeSecretSafeStore.EntryType.KEY ? "Key / Token value" : "Password",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, density);

        box.addView(nameInput);
        box.addView(ctxInput);
        box.addView(secretInput);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity);
        b.setTitle(type == NativeSecretSafeStore.EntryType.KEY ? "Add Key to Secret Safe" : "Add Password to Secret Safe")
            .setView(box)
            .setPositiveButton(encOn ? "Encrypt & Save" : "Save", (d, w) -> {
                String name = nameInput.getText().toString().trim();
                String ctx = ctxInput.getText().toString().trim();
                String secret = secretInput.getText().toString();
                if (name.isEmpty() || secret.isEmpty()) {
                    Toast.makeText(activity, "Please enter both a name and value", Toast.LENGTH_SHORT).show();
                    return;
                }
                NativeSecretSafeStore.SafeEntry entry = new NativeSecretSafeStore.SafeEntry(
                    UUID.randomUUID().toString(), type, name, secret,
                    ctx.isEmpty() ? name.toLowerCase(Locale.ROOT) : ctx,
                    NativeSecretSafeStore.sha256Short(secret),
                    System.currentTimeMillis());
                boolean updated = NativeSecretSafeStore.upsertEntry(activity, entry);
                Toast.makeText(activity,
                    (updated ? "Updated '" : (encOn ? "Encrypted & saved '" : "Saved '")) + name + "' in Native Secret Safe",
                    Toast.LENGTH_SHORT).show();
                onSaved.run();
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    @SuppressLint("ClickableViewAccessibility")
    @NonNull
    private static View createSwipeableRow(@NonNull Activity activity,
                                           @NonNull NativeSecretSafeStore.SafeEntry entry,
                                           @NonNull StudioThemeEngine.Palette palette,
                                           float density,
                                           @NonNull Runnable onChanged) {
        final int deleteWidthPx = (int) (72 * density);

        FrameLayout wrapper = new FrameLayout(activity);
        LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wrapLp.setMargins(0, (int) (4 * density), 0, (int) (4 * density));
        wrapper.setLayoutParams(wrapLp);

        // Background red trashcan revealed on swipe left
        FrameLayout trashBg = new FrameLayout(activity);
        GradientDrawable trashShape = new GradientDrawable();
        trashShape.setColor(COLOR_DELETE_RED);
        trashShape.setCornerRadius(14f * density);
        trashBg.setBackground(trashShape);

        ImageButton trashBtn = new ImageButton(activity);
        trashBtn.setImageResource(R.drawable.ic_safe_trash);
        ImageViewCompat.setImageTintList(trashBtn, ColorStateList.valueOf(Color.WHITE));
        trashBtn.setBackground(null);
        trashBtn.setContentDescription("Delete " + entry.name);
        FrameLayout.LayoutParams trashBtnLp = new FrameLayout.LayoutParams(deleteWidthPx, ViewGroup.LayoutParams.MATCH_PARENT);
        trashBtnLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        trashBg.addView(trashBtn, trashBtnLp);

        wrapper.addView(trashBg, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Foreground card
        LinearLayout fg = new LinearLayout(activity);
        fg.setOrientation(LinearLayout.VERTICAL);
        fg.setPadding((int) (14 * density), (int) (11 * density), (int) (14 * density), (int) (11 * density));
        GradientDrawable fgBg = new GradientDrawable();
        fgBg.setColor(0xFF1F2428);
        fgBg.setCornerRadius(14f * density);
        fgBg.setStroke((int) (1f * density), 0xFF2D333B);
        fg.setBackground(fgBg);

        LinearLayout topLine = new LinearLayout(activity);
        topLine.setOrientation(LinearLayout.HORIZONTAL);
        topLine.setGravity(Gravity.CENTER_VERTICAL);

        TextView nameTv = new TextView(activity);
        nameTv.setText(entry.name);
        nameTv.setTextColor(0xFFECEFF1);
        nameTv.setTextSize(14f);
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        nameTv.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        topLine.addView(nameTv);

        TextView timeTv = new TextView(activity);
        timeTv.setText(formatShortTime(entry.updatedAtMs));
        timeTv.setTextColor(0xFF7D8590);
        timeTv.setTextSize(10.5f);
        topLine.addView(timeTv);
        fg.addView(topLine);

        if (!entry.contextKey.isEmpty()) {
            TextView ctxTv = new TextView(activity);
            ctxTv.setText(entry.contextKey);
            ctxTv.setTextColor(palette.primaryLight);
            ctxTv.setTextSize(11f);
            ctxTv.setPadding(0, (int) (2 * density), 0, 0);
            fg.addView(ctxTv);
        }

        final TextView secretTv = new TextView(activity);
        secretTv.setText(MASK);
        secretTv.setTextColor(0xFF9AA4B2);
        secretTv.setTextSize(12f);
        secretTv.setTypeface(Typeface.MONOSPACE);
        secretTv.setMaxLines(3);
        secretTv.setPadding(0, (int) (4 * density), 0, 0);
        fg.addView(secretTv);

        wrapper.addView(fg, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Swipe-to-reveal-red-trashcan gesture + tap to reveal/copy
        final boolean[] revealed = {false};
        final boolean[] swipedOpen = {false};
        final float[] downX = {0f};
        final float[] downY = {0f};
        final float[] startTx = {0f};
        final boolean[] dragging = {false};
        final float slop = 10f * density;

        fg.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX[0] = ev.getRawX();
                    downY[0] = ev.getRawY();
                    startTx[0] = fg.getTranslationX();
                    dragging[0] = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = ev.getRawX() - downX[0];
                    float dy = ev.getRawY() - downY[0];
                    if (!dragging[0] && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) {
                        dragging[0] = true;
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    if (dragging[0]) {
                        float tx = Math.max(-deleteWidthPx, Math.min(0f, startTx[0] + dx));
                        fg.setTranslationX(tx);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                    if (dragging[0]) {
                        boolean open = fg.getTranslationX() < -(deleteWidthPx * 0.42f);
                        swipedOpen[0] = open;
                        fg.animate().translationX(open ? -deleteWidthPx : 0f).setDuration(150).start();
                    } else if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                        if (swipedOpen[0]) {
                            swipedOpen[0] = false;
                            fg.animate().translationX(0f).setDuration(150).start();
                        } else {
                            revealed[0] = !revealed[0];
                            if (revealed[0]) {
                                String preview = entry.secretValue.length() > 140
                                    ? entry.secretValue.substring(0, 140) + "\u2026"
                                    : entry.secretValue;
                                secretTv.setText(preview);
                                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                                if (cm != null) {
                                    cm.setPrimaryClip(ClipData.newPlainText(entry.name, entry.secretValue));
                                    Toast.makeText(activity, "Copied '" + entry.name + "' to clipboard", Toast.LENGTH_SHORT).show();
                                }
                            } else {
                                secretTv.setText(MASK);
                            }
                        }
                    }
                    return true;
            }
            return false;
        });

        // Clicking the red trashcan pops up a confirmation prompt before deleting
        trashBtn.setOnClickListener(v -> {
            MaterialAlertDialogBuilder confirm = StudioDialogHelper.newThemedBuilder(activity);
            confirm.setTitle("Delete '" + entry.name + "'?")
                .setMessage("Permanently remove this "
                    + (entry.type == NativeSecretSafeStore.EntryType.KEY ? "key" : "password")
                    + " from Native Secret Safe?")
                .setPositiveButton("Delete", (d, w) -> {
                    NativeSecretSafeStore.deleteEntry(activity, entry.id);
                    Toast.makeText(activity, "Deleted '" + entry.name + "'", Toast.LENGTH_SHORT).show();
                    onChanged.run();
                })
                .setNegativeButton("Cancel", (d, w) -> {
                    swipedOpen[0] = false;
                    fg.animate().translationX(0f).setDuration(150).start();
                });
            StudioDialogHelper.showThemedDialog(confirm);
        });

        return wrapper;
    }

    private static SwitchCompat createThemedSwitch(@NonNull Context context, int accentColor) {
        SwitchCompat sw = new SwitchCompat(context);
        int[][] states = new int[][] {
            new int[] { android.R.attr.state_checked },
            new int[] {}
        };
        int trackOn = Color.argb(120, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor));
        sw.setThumbTintList(new ColorStateList(states, new int[] { accentColor, 0xFF9AA4B2 }));
        sw.setTrackTintList(new ColorStateList(states, new int[] { trackOn, 0xFF3A414A }));
        return sw;
    }

    private static final class TabViews {
        final LinearLayout container;
        final ImageView icon;
        final TextView label;
        final View indicator;

        TabViews(LinearLayout container, ImageView icon, TextView label, View indicator) {
            this.container = container;
            this.icon = icon;
            this.label = label;
            this.indicator = indicator;
        }
    }

    private static TabViews createTabButton(@NonNull Context context, int iconRes, @NonNull String text, float density) {
        LinearLayout tab = new LinearLayout(context);
        tab.setOrientation(LinearLayout.VERTICAL);
        tab.setGravity(Gravity.CENTER);
        tab.setPadding((int) (8 * density), (int) (8 * density), (int) (8 * density), (int) (4 * density));
        tab.setClickable(true);
        tab.setFocusable(true);

        LinearLayout inner = new LinearLayout(context);
        inner.setOrientation(LinearLayout.HORIZONTAL);
        inner.setGravity(Gravity.CENTER);

        ImageView iv = new ImageView(context);
        iv.setImageResource(iconRes);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams((int) (22 * density), (int) (22 * density));
        ivLp.setMargins(0, 0, (int) (6 * density), 0);
        inner.addView(iv, ivLp);

        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setTextSize(13.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        inner.addView(tv);

        tab.addView(inner);

        View bar = new View(context);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (int) (2.5f * density));
        barLp.setMargins((int) (10 * density), (int) (8 * density), (int) (10 * density), 0);
        tab.addView(bar, barLp);

        return new TabViews(tab, iv, tv, bar);
    }

    private static void styleTab(@NonNull TabViews tab, boolean selected, int themeAccent) {
        int color = selected ? themeAccent : COLOR_INACTIVE_TAB;
        ImageViewCompat.setImageTintList(tab.icon, ColorStateList.valueOf(color));
        tab.label.setTextColor(color);
        tab.indicator.setBackgroundColor(selected ? themeAccent : Color.TRANSPARENT);
    }

    private static EditText createInput(@NonNull Context context, @NonNull String hint, int inputType, float density) {
        EditText et = new EditText(context);
        et.setHint(hint);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setTextColor(0xFFECEFF1);
        et.setHintTextColor(0xFF7D8590);
        int h = (int) (14 * density);
        int v = (int) (10 * density);
        et.setPadding(h, v, h, v);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1F2428);
        bg.setCornerRadius(12f * density);
        bg.setStroke((int) (1f * density), 0xFF30363D);
        et.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (8 * density);
        et.setLayoutParams(lp);
        return et;
    }

    private static Button createPillButton(@NonNull Context context, @NonNull String label,
                                           int fillColor, int textColor, float density) {
        Button btn = new Button(context);
        btn.setText(label);
        btn.setTextColor(textColor);
        btn.setTextSize(12f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setAllCaps(false);
        btn.setPadding((int) (12 * density), 0, (int) (12 * density), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fillColor);
        bg.setCornerRadius(18f * density);
        btn.setBackground(bg);
        return btn;
    }

    private static String formatShortTime(long ms) {
        if (ms <= 0L) return "";
        return new SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(new Date(ms));
    }
}
