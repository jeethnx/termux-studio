package com.termux.app.custom;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.method.TransformationMethod;
import android.util.Base64;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.FragmentActivity;

import com.termux.shared.logger.Logger;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Self-contained native security layer exclusively for the Remote Server module.
 * <p>
 * Completely decoupled from the Password/Secret Key Vault ({@link NativeSecretSafeStore}):
 * <ul>
 *   <li>Encrypts per-server passwords, passphrases, encryption key paths, and raw pasted keys
 *       natively with a dedicated Android Keystore AES-256-GCM key (StrongBox with TEE fallback)
 *       inside {@code files/remote_server_creds.enc} ({@code 0600}).</li>
 *   <li>Provides {@link AsteriskPasswordTransformationMethod} to instantaneously hide every
 *       typed or pasted character as a literal {@code *} with zero flash delay.</li>
 *   <li>Enforces Fingerprint / Biometric authentication for reconnecting to saved servers and
 *       securing any edits or credential updates.</li>
 * </ul>
 */
public final class RemoteServerSecurityStore {

    private static final String LOG_TAG = "RemoteServerSecurityStore";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS_SB = "termux_studio_server_sec_kek_sb_v1";
    private static final String KEY_ALIAS_TEE = "termux_studio_server_sec_kek_tee_v1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final String STORE_FILE = "remote_server_creds.enc";

    private static final Object LOCK = new Object();

    /** Decrypted native credentials belonging to a single saved server. */
    public static final class ServerCredentials {
        @NonNull public final String password;
        @NonNull public final String keyPath;
        @NonNull public final String inlineKey;

        public ServerCredentials(@Nullable String password,
                                 @Nullable String keyPath,
                                 @Nullable String inlineKey) {
            this.password = password == null ? "" : password;
            this.keyPath = keyPath == null ? "" : keyPath;
            this.inlineKey = inlineKey == null ? "" : inlineKey;
        }

        public boolean hasPassword() {
            return !password.isEmpty();
        }

        public boolean hasKeyPath() {
            return !keyPath.isEmpty();
        }

        public boolean hasInlineKey() {
            return !inlineKey.isEmpty();
        }

        public boolean hasAnyKey() {
            return hasKeyPath() || hasInlineKey();
        }

        public int getKeyMaskLength() {
            if (hasKeyPath()) return keyPath.length();
            if (hasInlineKey()) return Math.min(inlineKey.length(), 48);
            return 0;
        }

        public boolean isEmpty() {
            return !hasPassword() && !hasAnyKey();
        }
    }

    /** Non-sensitive length metadata used to display asterisk-per-character masks without exposing secrets. */
    public static final class CredentialMeta {
        public final int passwordLength;
        public final int keyLength;
        public final boolean isInlineKey;

        public CredentialMeta(int passwordLength, int keyLength, boolean isInlineKey) {
            this.passwordLength = Math.max(0, passwordLength);
            this.keyLength = Math.max(0, keyLength);
            this.isInlineKey = isInlineKey;
        }

        public boolean hasPassword() {
            return passwordLength > 0;
        }

        public boolean hasKey() {
            return keyLength > 0;
        }
    }

    private RemoteServerSecurityStore() {}

    /* ---------------------------------------------------------------------------------------- */
    /* Pure Masking & Key-Input Classification Helpers                                          */
    /* ---------------------------------------------------------------------------------------- */

    /** Returns an exact asterisk-per-character string of length {@code count}. */
    @NonNull
    public static String maskAsterisks(int count) {
        if (count <= 0) return "";
        char[] stars = new char[count];
        Arrays.fill(stars, '*');
        return new String(stars);
    }

    /**
     * Determines whether an unsaved input string represents a filesystem path to a key
     * (shown visibly while entering, then hidden as asterisks once saved) versus raw key
     * material / secret text (hidden immediately as asterisks, including pasted text).
     */
    public static boolean isKeyPathInput(@Nullable String raw) {
        if (raw == null) return true;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return true;
        if (trimmed.indexOf('\n') >= 0 || trimmed.indexOf('\r') >= 0) return false;
        String upper = trimmed.toUpperCase(java.util.Locale.ROOT);
        if (upper.contains("BEGIN ") || upper.contains("PRIVATE KEY")
            || upper.startsWith("SSH-RSA ") || upper.startsWith("SSH-ED25519 ")
            || upper.startsWith("ECDSA-SHA2-") || upper.startsWith("AGE-SECRET-KEY-")) {
            return false;
        }
        return trimmed.startsWith("~/")
            || trimmed.equals("~")
            || trimmed.startsWith("/")
            || trimmed.startsWith("./")
            || trimmed.startsWith("../")
            || trimmed.startsWith("$HOME")
            || trimmed.startsWith("${HOME}")
            || trimmed.startsWith("$PREFIX")
            || trimmed.startsWith("${PREFIX}")
            || trimmed.startsWith("file://")
            || trimmed.startsWith("-i ")
            || trimmed.startsWith("-i=");
    }

    /**
     * TransformationMethod that instantaneously maps every single character (typed or pasted)
     * to a literal ASCII asterisk ({@code '*'}) with zero reveal delay.
     */
    public static final class AsteriskPasswordTransformationMethod implements TransformationMethod {
        private static final AsteriskPasswordTransformationMethod INSTANCE =
            new AsteriskPasswordTransformationMethod();

        @NonNull
        public static AsteriskPasswordTransformationMethod getInstance() {
            return INSTANCE;
        }

        @Override
        public CharSequence getTransformation(CharSequence source, View view) {
            return new AsteriskCharSequence(source);
        }

        @Override
        public void onFocusChanged(View view, CharSequence sourceText, boolean focused,
                                   int direction, Rect previouslyFocusedRect) {
            // Always keep masked; never flash characters on focus change.
        }

        private static final class AsteriskCharSequence implements CharSequence, android.text.GetChars {
            private final CharSequence mSource;

            AsteriskCharSequence(CharSequence source) {
                mSource = source;
            }

            @Override
            public int length() {
                return mSource.length();
            }

            @Override
            public char charAt(int index) {
                return '*';
            }

            @NonNull
            @Override
            public CharSequence subSequence(int start, int end) {
                return new AsteriskCharSequence(mSource.subSequence(start, end));
            }

            @Override
            public void getChars(int start, int end, char[] dest, int destoff) {
                int len = Math.max(0, end - start);
                Arrays.fill(dest, destoff, destoff + len, '*');
            }

            @NonNull
            @Override
            public String toString() {
                return maskAsterisks(mSource.length());
            }
        }
    }

    /** Blocks Copy/Cut/Share context actions on masked secret inputs while still allowing Paste. */
    private static final ActionMode.Callback NO_COPY_ACTION_CALLBACK = new ActionMode.Callback() {
        @Override
        public boolean onCreateActionMode(ActionMode mode, Menu menu) {
            menu.removeItem(android.R.id.copy);
            menu.removeItem(android.R.id.cut);
            menu.removeItem(android.R.id.shareText);
            return true;
        }

        @Override
        public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
            menu.removeItem(android.R.id.copy);
            menu.removeItem(android.R.id.cut);
            menu.removeItem(android.R.id.shareText);
            return false;
        }

        @Override
        public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
            int id = item.getItemId();
            return id == android.R.id.copy || id == android.R.id.cut || id == android.R.id.shareText;
        }

        @Override
        public void onDestroyActionMode(ActionMode mode) {}
    };

    /**
     * Toggles instant asterisk masking on an {@link EditText} while preserving cursor position,
     * disabling Android Autofill, and blocking Copy/Cut when masked.
     */
    public static void setAsteriskMasking(@NonNull EditText editText, boolean masked) {
        int selStart = editText.getSelectionStart();
        int selEnd = editText.getSelectionEnd();
        TransformationMethod current = editText.getTransformationMethod();
        boolean alreadyMasked = current instanceof AsteriskPasswordTransformationMethod;
        if (masked && !alreadyMasked) {
            editText.setTransformationMethod(AsteriskPasswordTransformationMethod.getInstance());
            editText.setCustomSelectionActionModeCallback(NO_COPY_ACTION_CALLBACK);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                editText.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            }
        } else if (!masked && alreadyMasked) {
            editText.setTransformationMethod(null);
            editText.setCustomSelectionActionModeCallback(null);
        }
        int len = editText.getText() == null ? 0 : editText.getText().length();
        if (selStart >= 0 && selEnd >= 0) {
            editText.setSelection(Math.min(selStart, len), Math.min(selEnd, len));
        }
    }

    /* ---------------------------------------------------------------------------------------- */
    /* Fingerprint / Biometric Gate                                                             */
    /* ---------------------------------------------------------------------------------------- */

    /**
     * Enforces Fingerprint / Biometric authentication (with system device-lock fallback) for
     * reconnecting to saved servers or securing edits/changes to server credentials.
     */
    public static void authenticateFingerprint(@NonNull FragmentActivity activity,
                                               @NonNull String title,
                                               @NonNull String subtitle,
                                               @NonNull Runnable onAuthenticated,
                                               @Nullable Runnable onCancelled) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            if (onCancelled != null) onCancelled.run();
            return;
        }

        BiometricManager bm = BiometricManager.from(activity);
        int authenticators;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG
                | BiometricManager.Authenticators.BIOMETRIC_WEAK
                | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
        } else {
            authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK
                | BiometricManager.Authenticators.DEVICE_CREDENTIAL;
        }

        boolean canBiometricOrCred = bm.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS;
        boolean hasBiometricOnly = bm.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG
                | BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS;

        if (!canBiometricOrCred && !hasBiometricOnly) {
            KeyguardManager km = (KeyguardManager) activity.getSystemService(Context.KEYGUARD_SERVICE);
            boolean deviceSecure = km != null && km.isDeviceSecure();
            if (!deviceSecure) {
                // Device/emulator has no fingerprint or screen lock configured: show M3 confirmation gate.
                showNoBiometricFallbackDialog(activity, title, subtitle, onAuthenticated, onCancelled);
                return;
            }
        }

        try {
            BiometricPrompt.PromptInfo.Builder infoBuilder = new BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle(subtitle);
            if (canBiometricOrCred) {
                infoBuilder.setAllowedAuthenticators(authenticators);
            } else {
                infoBuilder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG
                        | BiometricManager.Authenticators.BIOMETRIC_WEAK);
                infoBuilder.setNegativeButtonText("Cancel");
            }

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
                        if (errorCode == BiometricPrompt.ERROR_NO_BIOMETRICS
                            || errorCode == BiometricPrompt.ERROR_HW_NOT_PRESENT
                            || errorCode == BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL) {
                            showNoBiometricFallbackDialog(activity, title, subtitle, onAuthenticated, onCancelled);
                        } else if (onCancelled != null) {
                            onCancelled.run();
                        }
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        // Keep system fingerprint dialog open for retry.
                    }
                });
            prompt.authenticate(infoBuilder.build());
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "BiometricPrompt unavailable, falling back: " + t.getMessage());
            showNoBiometricFallbackDialog(activity, title, subtitle, onAuthenticated, onCancelled);
        }
    }

    private static void showNoBiometricFallbackDialog(@NonNull FragmentActivity activity,
                                                      @NonNull String title,
                                                      @NonNull String subtitle,
                                                      @NonNull Runnable onAuthenticated,
                                                      @Nullable Runnable onCancelled) {
        final boolean[] handled = {false};
        StudioDialogHelper.showThemedDialog(activity, StudioDialogHelper.newThemedBuilder(activity)
            .setTitle(title)
            .setMessage(subtitle + "\n\n(No fingerprint or device lock is enrolled on this device. Enroll a fingerprint in Android Settings for biometric protection.)")
            .setPositiveButton("Confirm", (d, w) -> {
                handled[0] = true;
                onAuthenticated.run();
            })
            .setNegativeButton(android.R.string.cancel, (d, w) -> {
                handled[0] = true;
                if (onCancelled != null) onCancelled.run();
            })
            .setOnDismissListener(d -> {
                if (!handled[0] && onCancelled != null) onCancelled.run();
            }));
    }

    /* ---------------------------------------------------------------------------------------- */
    /* Native Encrypted Persistence (Keystore AES-256-GCM, 100% separate from Secret Vault)     */
    /* ---------------------------------------------------------------------------------------- */

    @NonNull
    public static ServerCredentials loadCredentials(@NonNull Context context, @NonNull String serverId) {
        synchronized (LOCK) {
            Map<String, ServerCredentials> all = readAllLocked(context);
            ServerCredentials creds = all.get(serverId);
            return creds != null ? creds : new ServerCredentials("", "", "");
        }
    }

    @NonNull
    public static CredentialMeta getCredentialMeta(@NonNull Context context, @NonNull String serverId) {
        ServerCredentials c = loadCredentials(context, serverId);
        return new CredentialMeta(c.password.length(), c.getKeyMaskLength(), c.hasInlineKey() && !c.hasKeyPath());
    }

    @NonNull
    public static Map<String, CredentialMeta> loadAllMeta(@NonNull Context context) {
        synchronized (LOCK) {
            Map<String, ServerCredentials> all = readAllLocked(context);
            Map<String, CredentialMeta> out = new HashMap<>();
            for (Map.Entry<String, ServerCredentials> entry : all.entrySet()) {
                ServerCredentials c = entry.getValue();
                out.put(entry.getKey(),
                    new CredentialMeta(c.password.length(), c.getKeyMaskLength(), c.hasInlineKey() && !c.hasKeyPath()));
            }
            return out;
        }
    }

    public static void saveCredentials(@NonNull Context context,
                                       @NonNull String serverId,
                                       @NonNull ServerCredentials credentials) {
        synchronized (LOCK) {
            Map<String, ServerCredentials> all = readAllLocked(context);
            if (credentials.isEmpty()) {
                all.remove(serverId);
            } else {
                all.put(serverId, credentials);
            }
            writeAllLocked(context, all);
        }
    }

    public static void deleteCredentials(@NonNull Context context, @NonNull String serverId) {
        synchronized (LOCK) {
            Map<String, ServerCredentials> all = readAllLocked(context);
            if (all.remove(serverId) != null) {
                writeAllLocked(context, all);
            }
        }
    }

    @NonNull
    private static File storeFile(@NonNull Context context) {
        return new File(context.getApplicationContext().getFilesDir(), STORE_FILE);
    }

    @NonNull
    private static Map<String, ServerCredentials> readAllLocked(@NonNull Context context) {
        Map<String, ServerCredentials> result = new HashMap<>();
        File file = storeFile(context);
        if (!file.isFile() || file.length() == 0) return result;
        try {
            byte[] raw = readFileBytes(file);
            if (raw.length == 0) return result;
            JSONObject envelope = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            int version = envelope.optInt("v", 1);
            String jsonText;
            if (version == 1 && envelope.has("iv") && envelope.has("ct")) {
                byte[] iv = Base64.decode(envelope.getString("iv"), Base64.NO_WRAP);
                byte[] ct = Base64.decode(envelope.getString("ct"), Base64.NO_WRAP);
                String alias = envelope.optString("alias", KEY_ALIAS_TEE);
                SecretKey key = getOrCreateKeystoreKey(alias);
                Cipher cipher = Cipher.getInstance(TRANSFORMATION);
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                byte[] pt = cipher.doFinal(ct);
                jsonText = new String(pt, StandardCharsets.UTF_8);
            } else {
                return result;
            }
            JSONObject root = new JSONObject(jsonText);
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String id = keys.next();
                JSONObject item = root.optJSONObject(id);
                if (item == null) continue;
                result.put(id, new ServerCredentials(
                    item.optString("pw", ""),
                    item.optString("kp", ""),
                    item.optString("ik", "")
                ));
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed reading server credentials store: " + t.getMessage());
        }
        return result;
    }

    private static void writeAllLocked(@NonNull Context context, @NonNull Map<String, ServerCredentials> all) {
        try {
            JSONObject root = new JSONObject();
            for (Map.Entry<String, ServerCredentials> entry : all.entrySet()) {
                ServerCredentials c = entry.getValue();
                if (c == null || c.isEmpty()) continue;
                JSONObject item = new JSONObject();
                if (c.hasPassword()) item.put("pw", c.password);
                if (c.hasKeyPath()) item.put("kp", c.keyPath);
                if (c.hasInlineKey()) item.put("ik", c.inlineKey);
                root.put(entry.getKey(), item);
            }
            byte[] pt = root.toString().getBytes(StandardCharsets.UTF_8);
            String alias = selectPreferredKeyAlias();
            SecretKey key = getOrCreateKeystoreKey(alias);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(pt);
            Arrays.fill(pt, (byte) 0);

            JSONObject envelope = new JSONObject();
            envelope.put("v", 1);
            envelope.put("alias", alias);
            envelope.put("iv", Base64.encodeToString(iv, Base64.NO_WRAP));
            envelope.put("ct", Base64.encodeToString(ct, Base64.NO_WRAP));

            File file = storeFile(context);
            File tmp = new File(file.getParentFile(), STORE_FILE + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(envelope.toString().getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }
            // Restrict to owner read/write only
            //noinspection ResultOfMethodCallIgnored
            tmp.setReadable(false, false);
            //noinspection ResultOfMethodCallIgnored
            tmp.setReadable(true, true);
            //noinspection ResultOfMethodCallIgnored
            tmp.setWritable(false, false);
            //noinspection ResultOfMethodCallIgnored
            tmp.setWritable(true, true);
            if (!tmp.renameTo(file)) {
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    fos.write(envelope.toString().getBytes(StandardCharsets.UTF_8));
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed writing server credentials store", t);
        }
    }

    @NonNull
    private static String selectPreferredKeyAlias() {
        try {
            KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
            ks.load(null);
            if (ks.containsAlias(KEY_ALIAS_SB)) return KEY_ALIAS_SB;
            if (ks.containsAlias(KEY_ALIAS_TEE)) return KEY_ALIAS_TEE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    getOrCreateKeystoreKey(KEY_ALIAS_SB);
                    return KEY_ALIAS_SB;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return KEY_ALIAS_TEE;
    }

    @NonNull
    private static SecretKey getOrCreateKeystoreKey(@NonNull String alias) throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (ks.containsAlias(alias)) {
            KeyStore.Entry entry = ks.getEntry(alias, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        KeyGenParameterSpec.Builder builder = new KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && KEY_ALIAS_SB.equals(alias)) {
            builder.setIsStrongBoxBacked(true);
        }
        kg.init(builder.build());
        return kg.generateKey();
    }

    @NonNull
    private static byte[] readFileBytes(@NonNull File file) throws Exception {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }
}
