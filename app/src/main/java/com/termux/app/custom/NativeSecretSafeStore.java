package com.termux.app.custom;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Maximum-grade cryptographic store for **Termux Studio Secret Vault** (formerly Native Secret Safe).
 * <p>
 * Security architecture (v4 defense-in-depth envelope, backwards-compatible with v2 &amp; v3):
 * <ul>
 *   <li>Master KEK: Non-exportable **AES-256-GCM** key inside Android Keystore backed by
 *       **StrongBox Hardware Security Module (HSM)** on API 28+ (falling back to Hardware TEE).</li>
 *   <li>Envelope Encryption: Fresh 256-bit DEK generated via CSPRNG on every save/rotation and
 *       wrapped by the StrongBox/TEE KEK with AES-256-GCM (128-bit tag).</li>
 *   <li>Per-Entry HKDF-SHA512 Subkeys: Every Password, PIN, Encryption Key, API Key, Script, and
 *       Locked File derives its own unique 256-bit AES key via {@code HKDF-SHA512}.</li>
 *   <li>Whole-Safe HMAC-SHA512 Integrity Seal: Protects the entire serialized entry list against
 *       truncation, reordering, or substitution, verified in constant time on load.</li>
 *   <li>Master PIN + Biometric Gate &amp; Per-Item Custom PINs (PBKDF2-HMAC-SHA512, 310,000 iters).</li>
 *   <li>Encrypted Backup Export/Import protected by a user-supplied backup PIN (PBKDF2 + AES-256-GCM).</li>
 *   <li>AI Backup Passcode (recovery wake word) to remove locks via Atlas chat, and a manually-armed
 *       Panic Wake Word for instant vault self-destruct.</li>
 * </ul>
 */
public final class NativeSecretSafeStore {

    private static final String LOG_TAG = "NativeSecretSafeStore";

    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS_STRONGBOX = "termux_studio_native_safe_kek_sb_v1";
    private static final String KEY_ALIAS_TEE = "termux_studio_native_safe_kek_tee_v1";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String HMAC_SHA512 = "HmacSHA512";
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_BYTES = 12;
    private static final int DEK_BYTES = 32; // 256-bit
    private static final int ENTRY_SALT_BYTES = 16; // 128-bit
    private static final int PIN_SALT_BYTES = 32; // 256-bit
    private static final int PIN_PBKDF2_ITERATIONS = 310_000;
    private static final int BACKUP_PBKDF2_ITERATIONS = 200_000;
    private static final int PIN_HASH_BITS = 256;

    private static final String SAFE_FILE_NAME = "native_secret_safe.enc";
    private static final String PREF_ENCRYPTION_ENABLED = "studio_native_safe_encryption_enabled";
    private static final String PREF_PIN_LOCK_ENABLED = "studio_native_safe_pin_lock_enabled";
    private static final String PREF_PIN_HASH = "studio_native_safe_pin_hash_v1";
    private static final String PREF_PIN_SALT = "studio_native_safe_pin_salt_v1";
    private static final String PREF_PIN_ALGO = "studio_native_safe_pin_algo_v1";
    private static final String PREF_KEY_BACKEND = "studio_native_safe_key_backend";
    private static final String PREF_VAULT_INITIALIZED = "studio_vault_initialized_v1";
    private static final String PREF_VAULT_VIEW_MODE = "studio_vault_view_mode_v1";
    private static final String PREF_VAULT_FLAG_ENABLED = "studio_vault_cli_flag_enabled_v1";
    private static final String PREF_VAULT_FLAG_COMMANDS = "studio_vault_cli_flag_commands_v1";
    private static final String PREF_VAULT_CUSTOM_FOLDERS = "studio_vault_custom_folders_v1";
    private static final String PREF_SERVER_KEY_BINDINGS = "studio_vault_server_key_bindings_v1";

    public static final String VAULT_KEY_PREFIX = "vault:";

    // AI Backup Passcode (Recovery Wake Word)
    private static final String PREF_AI_RECOVERY_HASH = "studio_vault_ai_recovery_hash_v1";
    private static final String PREF_AI_RECOVERY_SALT = "studio_vault_ai_recovery_salt_v1";
    private static final String PREF_AI_RECOVERY_ALGO = "studio_vault_ai_recovery_algo_v1";

    // Panic Self-Destruct Wake Word (must be manually armed)
    private static final String PREF_AI_PANIC_HASH = "studio_vault_ai_panic_hash_v1";
    private static final String PREF_AI_PANIC_SALT = "studio_vault_ai_panic_salt_v1";
    private static final String PREF_AI_PANIC_ALGO = "studio_vault_ai_panic_algo_v1";
    private static final String PREF_AI_PANIC_ARMED = "studio_vault_ai_panic_armed_v1";

    public static final String FOLDER_PASSWORDS = "Passwords";
    public static final String FOLDER_PINS = "PINs";
    public static final String FOLDER_KEYS = "Encryption Keys";
    public static final String FOLDER_API_KEYS = "API Keys";
    public static final String FOLDER_SCRIPTS = "Scripts";
    public static final String FOLDER_FILES = "Locked Files";

    public static final String DEFAULT_VAULT_FLAG_COMMANDS = "nano,vim,vi,micro,nvim,sh,bash,python3";

    public static final String VIEW_MODE_GRID = "grid";
    public static final String VIEW_MODE_LIST = "list";
    public static final String VIEW_MODE_PREVIEW = "preview";

    public enum EntryType {
        KEY,
        PASSWORD,
        PIN,
        API_KEY,
        SCRIPT,
        FILE;

        @NonNull
        public String defaultFolder() {
            switch (this) {
                case PASSWORD: return FOLDER_PASSWORDS;
                case PIN: return FOLDER_PINS;
                case API_KEY: return FOLDER_API_KEYS;
                case SCRIPT: return FOLDER_SCRIPTS;
                case FILE: return FOLDER_FILES;
                case KEY:
                default: return FOLDER_KEYS;
            }
        }

        @NonNull
        public static EntryType fromString(@Nullable String raw) {
            if (raw == null) return KEY;
            String upper = raw.trim().toUpperCase(Locale.ROOT);
            for (EntryType t : values()) {
                if (t.name().equals(upper)) return t;
            }
            return KEY;
        }
    }

    public static final class SafeEntry {
        @NonNull public final String id;
        @NonNull public final EntryType type;
        @NonNull public String name;
        @NonNull public String secretValue;
        @NonNull public String contextKey; // sourcePath for KEY/SCRIPT/FILE, prompt/host for PASSWORD/API_KEY
        @NonNull public String fingerprint;
        public long updatedAtMs;

        // Extended Vault v4 metadata
        @NonNull public String folder;
        @NonNull public String filePath;
        @NonNull public String mimeType;
        public boolean isBinary;
        public boolean useMasterPin;
        @NonNull public String customPinHash;
        @NonNull public String customPinSalt;
        @NonNull public String customPinAlgo;

        public SafeEntry(@NonNull String id, @NonNull EntryType type, @NonNull String name,
                         @NonNull String secretValue, @NonNull String contextKey,
                         @NonNull String fingerprint, long updatedAtMs) {
            this(id, type, name, secretValue, contextKey, fingerprint, updatedAtMs,
                type.defaultFolder(),
                defaultFilePathFor(type, name, contextKey),
                defaultMimeFor(type),
                false, true, "", "", "");
        }

        public SafeEntry(@NonNull String id, @NonNull EntryType type, @NonNull String name,
                         @NonNull String secretValue, @NonNull String contextKey,
                         @NonNull String fingerprint, long updatedAtMs,
                         @NonNull String folder, @NonNull String filePath, @NonNull String mimeType,
                         boolean isBinary, boolean useMasterPin,
                         @NonNull String customPinHash, @NonNull String customPinSalt, @NonNull String customPinAlgo) {
            this.id = id;
            this.type = type;
            this.name = name;
            this.secretValue = secretValue;
            this.contextKey = contextKey;
            this.fingerprint = fingerprint;
            this.updatedAtMs = updatedAtMs;
            this.folder = folder.trim().isEmpty() ? type.defaultFolder() : folder.trim();
            this.filePath = filePath.trim().isEmpty() ? defaultFilePathFor(type, name, contextKey) : filePath.trim();
            this.mimeType = mimeType.trim().isEmpty() ? defaultMimeFor(type) : mimeType.trim();
            this.isBinary = isBinary;
            this.useMasterPin = useMasterPin;
            this.customPinHash = customPinHash;
            this.customPinSalt = customPinSalt;
            this.customPinAlgo = customPinAlgo;
        }

        public boolean hasCustomPin() {
            return !useMasterPin && !customPinHash.isEmpty() && !customPinSalt.isEmpty();
        }

        @NonNull
        public String getDisplayPath() {
            if (!filePath.isEmpty()) return filePath;
            return "vault://" + folder + "/" + name;
        }
    }

    @NonNull
    public static String defaultFilePathFor(@NonNull EntryType type, @NonNull String name, @NonNull String contextKey) {
        if ((type == EntryType.SCRIPT || type == EntryType.FILE || type == EntryType.KEY)
            && (contextKey.startsWith("/") || contextKey.startsWith("~/"))) {
            return contextKey;
        }
        String safeName = name.trim().isEmpty() ? "untitled" : name.trim().replace(' ', '_');
        return "vault://" + type.defaultFolder() + "/" + safeName;
    }

    @NonNull
    private static String defaultMimeFor(@NonNull EntryType type) {
        switch (type) {
            case SCRIPT: return "text/x-shellscript";
            case KEY: return "application/x-pem-file";
            case FILE: return "application/octet-stream";
            default: return "text/plain";
        }
    }

    private static final Object LOCK = new Object();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private NativeSecretSafeStore() {}

    /* ------------------------------------------------------------------------------------ */
    /* Vault Initialization, View Mode & CLI -v Flag Configuration                          */
    /* ------------------------------------------------------------------------------------ */

    public static boolean isVaultInitialized(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_VAULT_INITIALIZED, false)
            || hasSafePin(context);
    }

    public static void markVaultInitialized(@NonNull Context context) {
        setVaultInitialized(context, true);
    }

    public static void setVaultInitialized(@NonNull Context context, boolean initialized) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_VAULT_INITIALIZED, initialized)
            .apply();
    }

    @NonNull
    public static List<String> getVaultFlagCommands(@NonNull Context context) {
        return getVaultFlagCommandList(context);
    }

    @NonNull
    public static byte[] decodeEntryBytes(@NonNull SafeEntry entry) {
        if (entry.isBinary) {
            try {
                return Base64.decode(entry.secretValue, Base64.DEFAULT);
            } catch (Throwable ignored) {}
        }
        return entry.secretValue.getBytes(StandardCharsets.UTF_8);
    }

    @NonNull
    public static String getViewMode(@NonNull Context context) {
        String m = StudioPrefsManager.getSharedPreferences(context).getString(PREF_VAULT_VIEW_MODE, VIEW_MODE_GRID);
        if (VIEW_MODE_LIST.equals(m) || VIEW_MODE_PREVIEW.equals(m)) return m;
        return VIEW_MODE_GRID;
    }

    public static void setViewMode(@NonNull Context context, @NonNull String mode) {
        String normalized = (VIEW_MODE_LIST.equals(mode) || VIEW_MODE_PREVIEW.equals(mode)) ? mode : VIEW_MODE_GRID;
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_VAULT_VIEW_MODE, normalized)
            .apply();
    }

    public static boolean isVaultFlagEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_VAULT_FLAG_ENABLED, true);
    }

    public static void setVaultFlagEnabled(@NonNull Context context, boolean enabled) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_VAULT_FLAG_ENABLED, enabled)
            .apply();
        syncVaultCliStateToPrefix(context);
    }

    @NonNull
    public static String getVaultFlagCommandsCsv(@NonNull Context context) {
        String raw = StudioPrefsManager.getSharedPreferences(context)
            .getString(PREF_VAULT_FLAG_COMMANDS, DEFAULT_VAULT_FLAG_COMMANDS);
        return (raw == null || raw.trim().isEmpty()) ? DEFAULT_VAULT_FLAG_COMMANDS : raw.trim();
    }

    @NonNull
    public static List<String> getVaultFlagCommandList(@NonNull Context context) {
        String csv = getVaultFlagCommandsCsv(context);
        List<String> out = new ArrayList<>();
        for (String part : csv.split("[,\\s]+")) {
            String clean = part.trim().replaceAll("[^A-Za-z0-9._-]", "");
            if (!clean.isEmpty() && !out.contains(clean)) out.add(clean);
        }
        if (out.isEmpty()) {
            out.addAll(Arrays.asList("nano", "vim", "vi", "sh", "bash", "python3"));
        }
        return out;
    }

    public static void setVaultFlagCommandsCsv(@NonNull Context context, @NonNull String csv) {
        StringBuilder sb = new StringBuilder();
        for (String part : csv.split("[,\\s]+")) {
            String clean = part.trim().replaceAll("[^A-Za-z0-9._-]", "");
            if (!clean.isEmpty()) {
                if (sb.length() > 0) sb.append(',');
                sb.append(clean);
            }
        }
        String finalCsv = sb.length() > 0 ? sb.toString() : DEFAULT_VAULT_FLAG_COMMANDS;
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_VAULT_FLAG_COMMANDS, finalCsv)
            .apply();
        syncVaultCliStateToPrefix(context);
    }

    /** Writes live -v flag state and protected file path index to $PREFIX/tmp so shell wrappers check locally in <1ms. */
    public static void syncVaultCliStateToPrefix(@NonNull Context context) {
        try {
            File tmp = StudioBridgeSupport.tmpDir();
            if (!tmp.isDirectory()) return;
            StringBuilder cfg = new StringBuilder();
            cfg.append("VAULT_FLAG_ENABLED=").append(isVaultFlagEnabled(context) ? "1" : "0").append('\n');
            cfg.append("VAULT_FLAG_CMDS='").append(getVaultFlagCommandsCsv(context).replace("'", "")).append("'\n");
            StudioBridgeSupport.writeFile(
                new File(tmp, ".studio_vault_flag_cfg"),
                cfg.toString().getBytes(StandardCharsets.UTF_8),
                0644);

            // Also write list of vault-protected paths (filenames/paths only, never secrets!) for instant shell detection
            StringBuilder paths = new StringBuilder();
            synchronized (LOCK) {
                for (SafeEntry e : loadAllInternal(context)) {
                    if (e.type == EntryType.SCRIPT || e.type == EntryType.FILE) {
                        if (!e.filePath.isEmpty() && !e.filePath.startsWith("vault://")) {
                            paths.append(e.filePath).append('\n');
                        }
                        if (!e.contextKey.isEmpty() && !e.contextKey.startsWith("vault://")) {
                            paths.append(e.contextKey).append('\n');
                        }
                    }
                }
            }
            StudioBridgeSupport.writeFile(
                new File(tmp, ".studio_vault_paths"),
                paths.toString().getBytes(StandardCharsets.UTF_8),
                0644);
        } catch (Throwable ignored) {}
    }

    /* ------------------------------------------------------------------------------------ */
    /* Encryption & PIN / Biometric Lock Configuration                                      */
    /* ------------------------------------------------------------------------------------ */

    public static boolean isEncryptionEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_ENCRYPTION_ENABLED, true);
    }

    public static boolean isPinLockEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_PIN_LOCK_ENABLED, false);
    }

    public static boolean hasSafePin(@NonNull Context context) {
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        String h = sp.getString(PREF_PIN_HASH, "");
        String s = sp.getString(PREF_PIN_SALT, "");
        return h != null && !h.isEmpty() && s != null && !s.isEmpty();
    }

    /**
     * Returns true when PIN or Biometric authentication is required to open the Vault
     * or automatically use saved passwords/keys/scripts.
     */
    public static boolean isAuthLockRequired(@NonNull Context context) {
        return isPinLockEnabled(context) && hasSafePin(context);
    }

    public static boolean setPinLockEnabled(@NonNull Context context, boolean enabled) {
        if (enabled && !hasSafePin(context)) return false;
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_PIN_LOCK_ENABLED, enabled)
            .apply();
        if (enabled && !isEncryptionEnabled(context)) {
            setEncryptionEnabled(context, true);
        }
        return true;
    }

    public static boolean setSafePin(@NonNull Context context, @NonNull String pin) {
        if (pin.length() < 4 || pin.length() > 8) return false;
        String[] hashOut = hashSecretPbkdf2(pin);
        if (hashOut == null) return false;
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_PIN_HASH, hashOut[0])
            .putString(PREF_PIN_SALT, hashOut[1])
            .putString(PREF_PIN_ALGO, hashOut[2])
            .putBoolean(PREF_VAULT_INITIALIZED, true)
            .apply();
        return true;
    }

    public static boolean verifySafePin(@NonNull Context context, @NonNull String candidatePin) {
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        return verifySecretPbkdf2(
            candidatePin,
            sp.getString(PREF_PIN_HASH, ""),
            sp.getString(PREF_PIN_SALT, ""),
            sp.getString(PREF_PIN_ALGO, "PBKDF2WithHmacSHA512"));
    }

    /** Sets a dedicated 4-8 digit custom PIN on a specific vault entry (script/file). */
    public static boolean setEntryCustomPin(@NonNull Context context, @NonNull String entryId, @NonNull String pin) {
        if (pin.length() < 4 || pin.length() > 8) return false;
        String[] hashOut = hashSecretPbkdf2(pin);
        if (hashOut == null) return false;
        synchronized (LOCK) {
            List<SafeEntry> all = loadAllInternal(context);
            for (SafeEntry e : all) {
                if (e.id.equals(entryId)) {
                    e.useMasterPin = false;
                    e.customPinHash = hashOut[0];
                    e.customPinSalt = hashOut[1];
                    e.customPinAlgo = hashOut[2];
                    e.updatedAtMs = System.currentTimeMillis();
                    return saveAllInternal(context, all, isEncryptionEnabled(context));
                }
            }
        }
        return false;
    }

    /** Switches a specific vault entry back to using the Vault Master PIN / Biometrics. */
    public static boolean useMasterPinForEntry(@NonNull Context context, @NonNull String entryId) {
        synchronized (LOCK) {
            List<SafeEntry> all = loadAllInternal(context);
            for (SafeEntry e : all) {
                if (e.id.equals(entryId)) {
                    e.useMasterPin = true;
                    e.customPinHash = "";
                    e.customPinSalt = "";
                    e.customPinAlgo = "";
                    e.updatedAtMs = System.currentTimeMillis();
                    return saveAllInternal(context, all, isEncryptionEnabled(context));
                }
            }
        }
        return false;
    }

    public static boolean verifyEntryPin(@NonNull Context context, @NonNull SafeEntry entry, @NonNull String candidatePin) {
        if (entry.hasCustomPin()) {
            return verifySecretPbkdf2(candidatePin, entry.customPinHash, entry.customPinSalt,
                entry.customPinAlgo.isEmpty() ? "PBKDF2WithHmacSHA512" : entry.customPinAlgo);
        }
        return verifySafePin(context, candidatePin);
    }

    /* ------------------------------------------------------------------------------------ */
    /* AI Backup Passcode (Recovery Wake Word) & Manually-Armed Panic Self-Destruct         */
    /* ------------------------------------------------------------------------------------ */

    public static boolean setAiRecoveryWakeWord(@NonNull Context context, @NonNull String phrase) {
        String clean = phrase.trim();
        if (clean.length() < 3) return false;
        String[] hashOut = hashSecretPbkdf2(clean);
        if (hashOut == null) return false;
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_AI_RECOVERY_HASH, hashOut[0])
            .putString(PREF_AI_RECOVERY_SALT, hashOut[1])
            .putString(PREF_AI_RECOVERY_ALGO, hashOut[2])
            .apply();
        return true;
    }

    public static boolean hasAiRecoveryWakeWord(@NonNull Context context) {
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        String h = sp.getString(PREF_AI_RECOVERY_HASH, "");
        String s = sp.getString(PREF_AI_RECOVERY_SALT, "");
        return h != null && !h.isEmpty() && s != null && !s.isEmpty();
    }

    public static void clearAiRecoveryWakeWord(@NonNull Context context) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .remove(PREF_AI_RECOVERY_HASH)
            .remove(PREF_AI_RECOVERY_SALT)
            .remove(PREF_AI_RECOVERY_ALGO)
            .apply();
    }

    public static boolean matchesAiRecoveryWakeWord(@NonNull Context context, @Nullable String candidate) {
        if (candidate == null || candidate.trim().isEmpty() || !hasAiRecoveryWakeWord(context)) return false;
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        return verifySecretPbkdf2(
            candidate.trim(),
            sp.getString(PREF_AI_RECOVERY_HASH, ""),
            sp.getString(PREF_AI_RECOVERY_SALT, ""),
            sp.getString(PREF_AI_RECOVERY_ALGO, "PBKDF2WithHmacSHA512"));
    }

    /**
     * Executed when the user types their configured AI Backup Passcode into the Atlas chatbox:
     * removes Vault Master PIN, biometric lock, per-item PIN locks, and App Lock PIN/password.
     */
    public static void executeAiRecoveryUnlock(@NonNull Context context) {
        synchronized (LOCK) {
            SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
            sp.edit()
                .putBoolean(PREF_PIN_LOCK_ENABLED, false)
                .remove(PREF_PIN_HASH)
                .remove(PREF_PIN_SALT)
                .remove(PREF_PIN_ALGO)
                .putBoolean(StudioPrefsManager.KEY_STUDIO_APP_LOCK_ENABLED, false)
                .remove(StudioPrefsManager.KEY_STUDIO_APP_LOCK_PIN_HASH)
                .remove(StudioPrefsManager.KEY_STUDIO_APP_LOCK_PIN_SALT)
                .putBoolean(StudioPrefsManager.KEY_STUDIO_APP_LOCK_USE_BIOMETRICS, false)
                .putBoolean(CharcoalPreferences.KEY_BIOMETRIC_LOCK_ELEVATED, false)
                .commit();

            // Also strip custom per-entry PINs so locked scripts/files are unlocked
            List<SafeEntry> all = loadAllInternal(context);
            boolean modified = false;
            for (SafeEntry e : all) {
                if (e.hasCustomPin()) {
                    e.useMasterPin = true;
                    e.customPinHash = "";
                    e.customPinSalt = "";
                    e.customPinAlgo = "";
                    modified = true;
                }
            }
            if (modified) {
                saveAllInternal(context, all, isEncryptionEnabled(context));
            }
            StudioPrefsManager.notifyConfigChanged();
        }
    }

    public static boolean setAiPanicWakeWord(@NonNull Context context, @NonNull String phrase) {
        String clean = phrase.trim();
        if (clean.length() < 3) return false;
        String[] hashOut = hashSecretPbkdf2(clean);
        if (hashOut == null) return false;
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putString(PREF_AI_PANIC_HASH, hashOut[0])
            .putString(PREF_AI_PANIC_SALT, hashOut[1])
            .putString(PREF_AI_PANIC_ALGO, hashOut[2])
            .apply();
        return true;
    }

    public static boolean hasAiPanicWakeWord(@NonNull Context context) {
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        String h = sp.getString(PREF_AI_PANIC_HASH, "");
        String s = sp.getString(PREF_AI_PANIC_SALT, "");
        return h != null && !h.isEmpty() && s != null && !s.isEmpty();
    }

    public static void clearAiPanicWakeWord(@NonNull Context context) {
        StudioPrefsManager.getSharedPreferences(context).edit()
            .remove(PREF_AI_PANIC_HASH)
            .remove(PREF_AI_PANIC_SALT)
            .remove(PREF_AI_PANIC_ALGO)
            .putBoolean(PREF_AI_PANIC_ARMED, false)
            .apply();
    }

    public static boolean isPanicSelfDestructArmed(@NonNull Context context) {
        return hasAiPanicWakeWord(context)
            && StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_AI_PANIC_ARMED, false);
    }

    public static boolean setPanicSelfDestructArmed(@NonNull Context context, boolean armed) {
        if (armed && !hasAiPanicWakeWord(context)) return false;
        StudioPrefsManager.getSharedPreferences(context).edit()
            .putBoolean(PREF_AI_PANIC_ARMED, armed)
            .apply();
        return true;
    }

    /** Returns true ONLY if Panic Self-Destruct is explicitly armed AND the phrase matches. */
    public static boolean matchesArmedPanicWakeWord(@NonNull Context context, @Nullable String candidate) {
        if (!isPanicSelfDestructArmed(context)) return false;
        if (candidate == null || candidate.trim().isEmpty()) return false;
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        return verifySecretPbkdf2(
            candidate.trim(),
            sp.getString(PREF_AI_PANIC_HASH, ""),
            sp.getString(PREF_AI_PANIC_SALT, ""),
            sp.getString(PREF_AI_PANIC_ALGO, "PBKDF2WithHmacSHA512"));
    }

    /**
     * Permanently shreds the encrypted vault file, legacy vault entries, ephemeral temp files,
     * PINs, and wake words when the armed Panic Wake Word is triggered.
     */
    public static void executePanicSelfDestruct(@NonNull Context context) {
        synchronized (LOCK) {
            try {
                File safeFile = new File(context.getFilesDir(), SAFE_FILE_NAME);
                secureShredFile(safeFile);
                File tmpSafe = new File(context.getFilesDir(), SAFE_FILE_NAME + ".tmp");
                secureShredFile(tmpSafe);

                // Remove legacy HardwareSecretVault entries
                for (String name : StudioPrefsManager.getVaultEntryNames(context)) {
                    HardwareSecretVault.remove(context, name);
                }

                // Wipe ephemeral vault work files & index in $PREFIX/tmp
                File tmp = StudioBridgeSupport.tmpDir();
                if (tmp.isDirectory()) {
                    File[] files = tmp.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            String n = f.getName();
                            if (n.startsWith(".vault_work_") || n.startsWith(".vault_srv_key_")
                                || n.startsWith(".vault_key_") || ".studio_vault_paths".equals(n)) {
                                secureShredFile(f);
                            }
                        }
                    }
                }

                // Clear vault & app lock prefs + disarm panic
                StudioPrefsManager.getSharedPreferences(context).edit()
                    .putBoolean(PREF_PIN_LOCK_ENABLED, false)
                    .remove(PREF_PIN_HASH)
                    .remove(PREF_PIN_SALT)
                    .remove(PREF_PIN_ALGO)
                    .remove(PREF_AI_RECOVERY_HASH)
                    .remove(PREF_AI_RECOVERY_SALT)
                    .remove(PREF_AI_RECOVERY_ALGO)
                    .remove(PREF_AI_PANIC_HASH)
                    .remove(PREF_AI_PANIC_SALT)
                    .remove(PREF_AI_PANIC_ALGO)
                    .remove(PREF_SERVER_KEY_BINDINGS)
                    .putBoolean(PREF_AI_PANIC_ARMED, false)
                    .putBoolean(PREF_VAULT_INITIALIZED, false)
                    .putBoolean(StudioPrefsManager.KEY_STUDIO_APP_LOCK_ENABLED, false)
                    .remove(StudioPrefsManager.KEY_STUDIO_APP_LOCK_PIN_HASH)
                    .remove(StudioPrefsManager.KEY_STUDIO_APP_LOCK_PIN_SALT)
                    .putBoolean(StudioPrefsManager.KEY_STUDIO_APP_LOCK_USE_BIOMETRICS, false)
                    .commit();

                StudioPrefsManager.notifyConfigChanged();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Panic self-destruct encountered error: " + t.getMessage());
            }
        }
    }

    private static void secureShredFile(@NonNull File file) {
        if (!file.isFile()) return;
        try {
            long len = Math.min(file.length(), 1024L * 1024L);
            if (len > 0) {
                byte[] junk = new byte[(int) len];
                SECURE_RANDOM.nextBytes(junk);
                try (FileOutputStream fos = new FileOutputStream(file, false)) {
                    fos.write(junk);
                    fos.getFD().sync();
                }
            }
        } catch (Throwable ignored) {}
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Encrypted Backup Export & Restore (PIN-Protected Portable .tsvault File)             */
    /* ------------------------------------------------------------------------------------ */

    /**
     * Exports the entire vault into a portable AES-256-GCM encrypted backup protected by {@code backupPin}.
     */
    @Nullable
    public static byte[] exportEncryptedBackup(@NonNull Context context, @NonNull String backupPin) {
        if (backupPin.length() < 4) return null;
        synchronized (LOCK) {
            byte[] key = null;
            char[] pinChars = backupPin.toCharArray();
            try {
                List<SafeEntry> entries = loadAllInternal(context);
                JSONObject payload = new JSONObject();
                payload.put("exported_at", System.currentTimeMillis());
                payload.put("app", "Termux Studio");
                payload.put("count", entries.size());
                JSONArray arr = new JSONArray();
                for (SafeEntry e : entries) {
                    JSONObject o = new JSONObject();
                    o.put("id", e.id);
                    o.put("type", e.type.name());
                    o.put("name", e.name);
                    o.put("secret", e.secretValue);
                    o.put("ctx", e.contextKey);
                    o.put("fp", e.fingerprint);
                    o.put("ts", e.updatedAtMs);
                    o.put("folder", e.folder);
                    o.put("filePath", e.filePath);
                    o.put("mime", e.mimeType);
                    o.put("isBinary", e.isBinary);
                    o.put("useMasterPin", e.useMasterPin);
                    o.put("cPinHash", e.customPinHash);
                    o.put("cPinSalt", e.customPinSalt);
                    o.put("cPinAlgo", e.customPinAlgo);
                    arr.put(o);
                }
                payload.put("entries", arr);

                byte[] salt = new byte[PIN_SALT_BYTES];
                SECURE_RANDOM.nextBytes(salt);
                String[] algoOut = new String[1];
                key = deriveBackupKey(pinChars, salt, null, BACKUP_PBKDF2_ITERATIONS, algoOut);

                String aad = "termux-studio-vault-backup-v1|" + algoOut[0] + "|" + BACKUP_PBKDF2_ITERATIONS;
                String blob = encryptWithKey(key, payload.toString(), aad);

                JSONObject envelope = new JSONObject();
                envelope.put("format", "termux-studio-vault-backup-v1");
                envelope.put("kdf", algoOut[0]);
                envelope.put("iterations", BACKUP_PBKDF2_ITERATIONS);
                envelope.put("salt", Base64.encodeToString(salt, Base64.NO_WRAP));
                envelope.put("cipher", "AES-256-GCM");
                envelope.put("blob", blob);
                return envelope.toString(2).getBytes(StandardCharsets.UTF_8);
            } catch (Throwable t) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed exporting encrypted vault backup", t);
                return null;
            } finally {
                Arrays.fill(pinChars, '\0');
                if (key != null) Arrays.fill(key, (byte) 0);
            }
        }
    }

    /**
     * Decrypts and restores entries from a portable {@code .tsvault} backup using {@code backupPin}.
     * Returns number of restored entries, or {@code -1} if the PIN is incorrect or the file is invalid.
     */
    public static int importEncryptedBackup(@NonNull Context context, @NonNull byte[] backupBytes,
                                            @NonNull String backupPin, boolean merge) {
        if (backupPin.length() < 4 || backupBytes.length == 0) return -1;
        synchronized (LOCK) {
            byte[] key = null;
            char[] pinChars = backupPin.toCharArray();
            try {
                JSONObject envelope = new JSONObject(new String(backupBytes, StandardCharsets.UTF_8));
                if (!"termux-studio-vault-backup-v1".equals(envelope.optString("format"))) {
                    return -1;
                }
                String kdf = envelope.optString("kdf", "PBKDF2WithHmacSHA256");
                int iters = envelope.optInt("iterations", BACKUP_PBKDF2_ITERATIONS);
                byte[] salt = Base64.decode(envelope.optString("salt", ""), Base64.NO_WRAP);
                String blob = envelope.optString("blob", "");
                if (salt.length == 0 || blob.isEmpty()) return -1;

                key = deriveBackupKey(pinChars, salt, kdf, iters, new String[1]);
                String aad = "termux-studio-vault-backup-v1|" + kdf + "|" + iters;
                String jsonStr = decryptWithKey(key, blob, aad);
                if (jsonStr == null) return -1;

                JSONObject payload = new JSONObject(jsonStr);
                JSONArray arr = payload.optJSONArray("entries");
                if (arr == null) return 0;

                List<SafeEntry> target = merge ? loadAllInternal(context) : new ArrayList<>();
                int imported = 0;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    EntryType type = EntryType.fromString(o.optString("type", "KEY"));
                    String id = o.optString("id", UUID.randomUUID().toString());
                    String name = o.optString("name", "Untitled");
                    String secret = o.optString("secret", "");
                    String ctx = o.optString("ctx", "");
                    String fp = o.optString("fp", sha256Short(secret));
                    long ts = o.optLong("ts", System.currentTimeMillis());
                    String folder = o.optString("folder", type.defaultFolder());
                    String filePath = o.optString("filePath", defaultFilePathFor(type, name, ctx));
                    String mime = o.optString("mime", defaultMimeFor(type));
                    boolean isBin = o.optBoolean("isBinary", false);
                    boolean useMaster = o.optBoolean("useMasterPin", true);
                    String cHash = o.optString("cPinHash", "");
                    String cSalt = o.optString("cPinSalt", "");
                    String cAlgo = o.optString("cPinAlgo", "");

                    SafeEntry restored = new SafeEntry(id, type, name, secret, ctx, fp, ts,
                        folder, filePath, mime, isBin, useMaster, cHash, cSalt, cAlgo);

                    boolean replaced = false;
                    for (int j = 0; j < target.size(); j++) {
                        if (target.get(j).id.equals(id)) {
                            target.set(j, restored);
                            replaced = true;
                            break;
                        }
                    }
                    if (!replaced) target.add(0, restored);
                    imported++;
                }

                if (saveAllInternal(context, target, isEncryptionEnabled(context))) {
                    syncVaultCliStateToPrefix(context);
                    return imported;
                }
                return -1;
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Failed importing encrypted vault backup: " + t.getMessage());
                return -1;
            } finally {
                Arrays.fill(pinChars, '\0');
                if (key != null) Arrays.fill(key, (byte) 0);
            }
        }
    }

    @NonNull
    public static String getEncryptionTierLabel(@NonNull Context context) {
        if (!isEncryptionEnabled(context)) {
            return "Grade: OFF \u00b7 Unencrypted (Standard Storage)";
        }
        String backend = resolveBackendName(context);
        if (isAuthLockRequired(context)) {
            return "MAX GRADE \u00b7 " + backend + " \u00b7 AES-256-GCM + HKDF-512 + PBKDF2";
        }
        return "HIGH GRADE \u00b7 " + backend + " \u00b7 AES-256-GCM + HKDF-SHA512";
    }

    @NonNull
    public static String getHardwareBackendName(@NonNull Context context) {
        return resolveBackendName(context);
    }

    @NonNull
    private static String resolveBackendName(@NonNull Context context) {
        String backend = StudioPrefsManager.getSharedPreferences(context).getString(PREF_KEY_BACKEND, null);
        if (backend == null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    getOrCreateMasterKey(context);
                }
                backend = StudioPrefsManager.getSharedPreferences(context).getString(PREF_KEY_BACKEND, "Hardware TEE");
            } catch (Throwable ignored) {
                backend = "Hardware TEE";
            }
        }
        return backend != null ? backend : "Hardware TEE";
    }

    /**
     * Toggles active encryption mode and immediately re-saves the entire safe (rotating to a brand-new
     * 256-bit StrongBox/TEE-wrapped DEK + fresh HKDF-SHA512 per-entry salts whenever encryption is enabled).
     */
    public static boolean setEncryptionEnabled(@NonNull Context context, boolean enabled) {
        synchronized (LOCK) {
            List<SafeEntry> entries = loadAllInternal(context);
            SharedPreferences.Editor ed = StudioPrefsManager.getSharedPreferences(context).edit()
                .putBoolean(PREF_ENCRYPTION_ENABLED, enabled);
            if (!enabled) {
                ed.putBoolean(PREF_PIN_LOCK_ENABLED, false);
            }
            ed.apply();
            return saveAllInternal(context, entries, enabled);
        }
    }

    /** Forces a fresh 256-bit DEK rotation and re-encrypts every entry under v4 StrongBox/TEE envelope. */
    public static boolean reEncryptAllNow(@NonNull Context context) {
        return setEncryptionEnabled(context, true);
    }

    /* ------------------------------------------------------------------------------------ */
    /* Entry Queries, Folder Listing, Path Search & Mutations                               */
    /* ------------------------------------------------------------------------------------ */

    @NonNull
    public static List<SafeEntry> listAll(@NonNull Context context) {
        synchronized (LOCK) {
            migrateLegacyVaultIfNeeded(context);
            return new ArrayList<>(loadAllInternal(context));
        }
    }

    @NonNull
    public static List<SafeEntry> listByType(@NonNull Context context, @NonNull EntryType type) {
        synchronized (LOCK) {
            migrateLegacyVaultIfNeeded(context);
            List<SafeEntry> all = loadAllInternal(context);
            List<SafeEntry> filtered = new ArrayList<>();
            for (SafeEntry e : all) {
                if (e.type == type) filtered.add(e);
            }
            return filtered;
        }
    }

    @NonNull
    public static List<String> listFolders(@NonNull Context context) {
        Set<String> folders = new LinkedHashSet<>();
        folders.add(FOLDER_PASSWORDS);
        folders.add(FOLDER_PINS);
        folders.add(FOLDER_KEYS);
        folders.add(FOLDER_API_KEYS);
        folders.add(FOLDER_SCRIPTS);
        folders.add(FOLDER_FILES);
        String customCsv = StudioPrefsManager.getSharedPreferences(context)
            .getString(PREF_VAULT_CUSTOM_FOLDERS, "");
        if (customCsv != null && !customCsv.trim().isEmpty()) {
            for (String part : customCsv.split("\\|")) {
                String clean = part.trim();
                if (!clean.isEmpty()) folders.add(clean);
            }
        }
        for (SafeEntry e : listAll(context)) {
            if (!e.folder.isEmpty()) folders.add(e.folder);
        }
        return new ArrayList<>(folders);
    }

    public static boolean addCustomFolder(@NonNull Context context, @NonNull String folderName) {
        String clean = folderName.trim().replace("|", "").replace("/", "");
        if (clean.isEmpty()) return false;
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        String existing = sp.getString(PREF_VAULT_CUSTOM_FOLDERS, "");
        Set<String> set = new LinkedHashSet<>();
        if (existing != null && !existing.trim().isEmpty()) {
            for (String part : existing.split("\\|")) {
                if (!part.trim().isEmpty()) set.add(part.trim());
            }
        }
        set.add(clean);
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append('|');
            sb.append(s);
        }
        sp.edit().putString(PREF_VAULT_CUSTOM_FOLDERS, sb.toString()).apply();
        return true;
    }

    public static boolean moveEntryToFolder(@NonNull Context context,
                                            @NonNull String entryId,
                                            @NonNull String targetFolder) {
        String cleanFolder = targetFolder.trim();
        if (cleanFolder.isEmpty()) return false;
        synchronized (LOCK) {
            List<SafeEntry> all = loadAllInternal(context);
            for (SafeEntry e : all) {
                if (e.id.equals(entryId)) {
                    e.folder = cleanFolder;
                    if (e.filePath.startsWith("vault://")) {
                        e.filePath = "vault://" + cleanFolder + "/" + e.name;
                    }
                    e.updatedAtMs = System.currentTimeMillis();
                    boolean ok = saveAllInternal(context, all, isEncryptionEnabled(context));
                    if (ok) syncVaultCliStateToPrefix(context);
                    return ok;
                }
            }
        }
        return false;
    }

    /* ------------------------------------------------------------------------------------ */
    /* Cryptographic Secret Generators (CSPRNG via SecureRandom)                            */
    /* ------------------------------------------------------------------------------------ */

    private static final String GEN_UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String GEN_LOWER = "abcdefghijkmnopqrstuvwxyz";
    private static final String GEN_DIGITS = "23456789";
    private static final String GEN_SYMBOLS = "!@#$%^&*-_=+?";
    private static final String GEN_URLSAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-";
    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();

    @NonNull
    public static String generateStrongPassword(int length, boolean includeSymbols) {
        int len = Math.max(8, Math.min(64, length));
        String pool = GEN_UPPER + GEN_LOWER + GEN_DIGITS + (includeSymbols ? GEN_SYMBOLS : "");
        char[] out = new char[len];
        int idx = 0;
        out[idx++] = GEN_UPPER.charAt(SECURE_RANDOM.nextInt(GEN_UPPER.length()));
        out[idx++] = GEN_LOWER.charAt(SECURE_RANDOM.nextInt(GEN_LOWER.length()));
        out[idx++] = GEN_DIGITS.charAt(SECURE_RANDOM.nextInt(GEN_DIGITS.length()));
        if (includeSymbols) {
            out[idx++] = GEN_SYMBOLS.charAt(SECURE_RANDOM.nextInt(GEN_SYMBOLS.length()));
        }
        while (idx < len) {
            out[idx++] = pool.charAt(SECURE_RANDOM.nextInt(pool.length()));
        }
        for (int i = len - 1; i > 0; i--) {
            int j = SECURE_RANDOM.nextInt(i + 1);
            char tmp = out[i];
            out[i] = out[j];
            out[j] = tmp;
        }
        return new String(out);
    }

    @NonNull
    public static String generateNumericPin(int digits) {
        int len = Math.max(4, Math.min(12, digits));
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(SECURE_RANDOM.nextInt(10));
        }
        return sb.toString();
    }

    @NonNull
    public static String generateApiToken(@Nullable String prefix, int randomChars) {
        int len = Math.max(16, Math.min(96, randomChars));
        StringBuilder sb = new StringBuilder((prefix != null ? prefix.length() : 0) + len);
        if (prefix != null && !prefix.isEmpty()) sb.append(prefix);
        for (int i = 0; i < len; i++) {
            sb.append(GEN_URLSAFE.charAt(SECURE_RANDOM.nextInt(GEN_URLSAFE.length())));
        }
        return sb.toString();
    }

    @NonNull
    public static String generateEncryptionKeyHex(int bits) {
        int byteLen = Math.max(16, Math.min(64, bits / 8));
        byte[] raw = new byte[byteLen];
        SECURE_RANDOM.nextBytes(raw);
        char[] out = new char[byteLen * 2];
        for (int i = 0; i < byteLen; i++) {
            int v = raw[i] & 0xFF;
            out[i * 2] = HEX_UPPER[v >>> 4];
            out[i * 2 + 1] = HEX_UPPER[v & 0x0F];
        }
        return new String(out);
    }

    @NonNull
    public static List<SafeEntry> listByFolder(@NonNull Context context, @NonNull String folder) {
        List<SafeEntry> out = new ArrayList<>();
        for (SafeEntry e : listAll(context)) {
            if (e.folder.equalsIgnoreCase(folder)) out.add(e);
        }
        return out;
    }

    /**
     * Searches across all vault entries supporting BOTH standard keyword searches (name, folder,
     * context, MIME type) AND file-path searches (e.g. {@code /scripts/deploy.sh}, {@code ~/notes.txt},
     * {@code vault://API Keys/...}, {@code .sh}).
     */
    @NonNull
    public static List<SafeEntry> searchEntries(@NonNull Context context, @NonNull String query) {
        String q = query.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return listAll(context);
        boolean pathQuery = q.startsWith("/") || q.startsWith("~/") || q.startsWith("vault://") || q.contains("/");
        String normalizedPathQuery = normalizePathForMatch(q);

        List<SafeEntry> matches = new ArrayList<>();
        for (SafeEntry e : listAll(context)) {
            String nameL = e.name.toLowerCase(Locale.ROOT);
            String folderL = e.folder.toLowerCase(Locale.ROOT);
            String pathL = e.getDisplayPath().toLowerCase(Locale.ROOT);
            String normEntryPath = normalizePathForMatch(pathL);
            String ctxL = e.contextKey.toLowerCase(Locale.ROOT);
            String typeL = e.type.name().toLowerCase(Locale.ROOT);

            if (pathQuery) {
                if (pathL.contains(q) || normEntryPath.contains(normalizedPathQuery)
                    || ctxL.contains(q) || (folderL + "/" + nameL).contains(q.replace("vault://", ""))) {
                    matches.add(e);
                }
            } else {
                if (nameL.contains(q) || folderL.contains(q) || pathL.contains(q)
                    || ctxL.contains(q) || typeL.contains(q)) {
                    matches.add(e);
                }
            }
        }
        return matches;
    }

    @NonNull
    private static String normalizePathForMatch(@NonNull String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("~/")) {
            s = TermuxConstants.TERMUX_HOME_DIR_PATH.toLowerCase(Locale.ROOT) + s.substring(1);
        }
        return s.replace("//", "/");
    }

    @Nullable
    public static SafeEntry findById(@NonNull Context context, @NonNull String id) {
        if (id.isEmpty()) return null;
        for (SafeEntry e : listAll(context)) {
            if (e.id.equals(id)) return e;
        }
        return null;
    }

    @Nullable
    public static SafeEntry findByFilePath(@NonNull Context context, @NonNull String path) {
        if (path.trim().isEmpty()) return null;
        String norm = normalizePathForMatch(path);
        String baseName = new File(path).getName().toLowerCase(Locale.ROOT);
        SafeEntry nameFallback = null;
        for (SafeEntry e : listAll(context)) {
            if (e.type != EntryType.SCRIPT && e.type != EntryType.FILE) continue;
            if (normalizePathForMatch(e.filePath).equals(norm)
                || normalizePathForMatch(e.contextKey).equals(norm)) {
                return e;
            }
            if (nameFallback == null && !baseName.isEmpty() && e.name.equalsIgnoreCase(baseName)) {
                nameFallback = e;
            }
        }
        return nameFallback;
    }

    public static boolean hasAnySavedKeys(@NonNull Context context) {
        return !listByType(context, EntryType.KEY).isEmpty() || !listByType(context, EntryType.API_KEY).isEmpty();
    }

    @Nullable
    public static SafeEntry findByContext(@NonNull Context context, @NonNull EntryType type, @NonNull String contextKey) {
        if (contextKey.trim().isEmpty()) return null;
        String norm = contextKey.trim().toLowerCase(Locale.ROOT);
        synchronized (LOCK) {
            for (SafeEntry e : loadAllInternal(context)) {
                if (e.type == type && e.contextKey.trim().toLowerCase(Locale.ROOT).equals(norm)) {
                    return e;
                }
            }
        }
        return null;
    }

    @Nullable
    public static SafeEntry findByFingerprint(@NonNull Context context, @NonNull EntryType type, @NonNull String fingerprint) {
        if (fingerprint.trim().isEmpty()) return null;
        synchronized (LOCK) {
            for (SafeEntry e : loadAllInternal(context)) {
                if (e.type == type && fingerprint.equals(e.fingerprint)) {
                    return e;
                }
            }
        }
        return null;
    }

    /** Matches a saved Password, PIN, or API Key entry against a live terminal prompt context or label. */
    @Nullable
    public static SafeEntry findPasswordForPrompt(@NonNull Context context, @NonNull String promptContext) {
        String norm = promptContext.trim().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) return null;
        boolean wantsApi = norm.startsWith("api:") || norm.contains("api") || norm.contains("token");
        boolean wantsPin = norm.startsWith("pin:");
        synchronized (LOCK) {
            List<SafeEntry> all = loadAllInternal(context);
            // 1. Exact context match across eligible secret types
            for (SafeEntry e : all) {
                if (!isAutofillSecretType(e.type, wantsApi, wantsPin)) continue;
                String ec = e.contextKey.trim().toLowerCase(Locale.ROOT);
                if (!ec.isEmpty() && ec.equals(norm)) return e;
            }
            // 2. Host/user/service substring match (e.g. "jeethnx@192.168.0.15" or "openai" inside prompt)
            for (SafeEntry e : all) {
                if (!isAutofillSecretType(e.type, wantsApi, wantsPin)) continue;
                String ec = e.contextKey.trim().toLowerCase(Locale.ROOT);
                String en = e.name.trim().toLowerCase(Locale.ROOT);
                if (ec.length() >= 3 && (norm.contains(ec) || ec.contains(norm))) return e;
                if (en.length() >= 3 && (norm.contains(en) || en.contains(norm.replaceFirst("^(pwd|api|pin|ssh|sudo):", "")))) {
                    return e;
                }
            }
        }
        return null;
    }

    private static boolean isAutofillSecretType(@NonNull EntryType type, boolean wantsApi, boolean wantsPin) {
        if (wantsApi) return type == EntryType.API_KEY || type == EntryType.KEY;
        if (wantsPin) return type == EntryType.PIN || type == EntryType.PASSWORD;
        return type == EntryType.PASSWORD || type == EntryType.PIN || type == EntryType.API_KEY;
    }

    /** Inserts or updates an entry (by id or contextKey) and persists. Returns true if updated existing. */
    public static boolean upsertEntry(@NonNull Context context, @NonNull SafeEntry entry) {
        synchronized (LOCK) {
            List<SafeEntry> all = loadAllInternal(context);
            boolean updatedExisting = false;
            for (int i = 0; i < all.size(); i++) {
                SafeEntry cur = all.get(i);
                if (cur.id.equals(entry.id)
                    || (cur.type == entry.type && !entry.contextKey.isEmpty()
                        && cur.contextKey.equalsIgnoreCase(entry.contextKey))) {
                    all.set(i, new SafeEntry(
                        cur.id,
                        entry.type,
                        entry.name.isEmpty() ? cur.name : entry.name,
                        entry.secretValue,
                        entry.contextKey,
                        entry.fingerprint.isEmpty() ? sha256Short(entry.secretValue) : entry.fingerprint,
                        System.currentTimeMillis(),
                        entry.folder.isEmpty() ? cur.folder : entry.folder,
                        entry.filePath.isEmpty() ? cur.filePath : entry.filePath,
                        entry.mimeType.isEmpty() ? cur.mimeType : entry.mimeType,
                        entry.isBinary,
                        entry.useMasterPin,
                        entry.customPinHash.isEmpty() && !entry.useMasterPin ? cur.customPinHash : entry.customPinHash,
                        entry.customPinSalt.isEmpty() && !entry.useMasterPin ? cur.customPinSalt : entry.customPinSalt,
                        entry.customPinAlgo.isEmpty() && !entry.useMasterPin ? cur.customPinAlgo : entry.customPinAlgo
                    ));
                    updatedExisting = true;
                    break;
                }
            }
            if (!updatedExisting) {
                all.add(0, new SafeEntry(
                    entry.id.isEmpty() ? UUID.randomUUID().toString() : entry.id,
                    entry.type,
                    entry.name,
                    entry.secretValue,
                    entry.contextKey,
                    entry.fingerprint.isEmpty() ? sha256Short(entry.secretValue) : entry.fingerprint,
                    System.currentTimeMillis(),
                    entry.folder,
                    entry.filePath,
                    entry.mimeType,
                    entry.isBinary,
                    entry.useMasterPin,
                    entry.customPinHash,
                    entry.customPinSalt,
                    entry.customPinAlgo
                ));
            }
            saveAllInternal(context, all, isEncryptionEnabled(context));
            syncVaultCliStateToPrefix(context);
            return updatedExisting;
        }
    }

    public static boolean deleteEntry(@NonNull Context context, @NonNull String id) {
        synchronized (LOCK) {
            List<SafeEntry> all = loadAllInternal(context);
            boolean removed = false;
            for (int i = all.size() - 1; i >= 0; i--) {
                if (all.get(i).id.equals(id)) {
                    all.remove(i);
                    removed = true;
                }
            }
            if (removed) {
                saveAllInternal(context, all, isEncryptionEnabled(context));
                removeServerKeyBindingsForRef(context, VAULT_KEY_PREFIX + id);
                syncVaultCliStateToPrefix(context);
            }
            return removed;
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* Per-Server SSH Key Bindings (Zero Auto-Key-Spray)                                    */
    /* ------------------------------------------------------------------------------------ */

    public static boolean isVaultKeyRef(@Nullable String keyRef) {
        return keyRef != null
            && keyRef.startsWith(VAULT_KEY_PREFIX)
            && keyRef.length() > VAULT_KEY_PREFIX.length();
    }

    /**
     * Canonical per-server identifier used to bind a single SSH key (if any) to a server connection.
     * Format: {@code user@host:port} (or {@code host:port} when user is empty), lowercased.
     */
    @NonNull
    public static String buildServerConnectionKey(@Nullable String user, @NonNull String host, int port) {
        String cleanHost = host.trim();
        if (cleanHost.startsWith("[") && cleanHost.endsWith("]") && cleanHost.length() > 2) {
            cleanHost = cleanHost.substring(1, cleanHost.length() - 1);
        }
        cleanHost = cleanHost.toLowerCase(Locale.ROOT);
        int effectivePort = (port >= 1 && port <= 65535) ? port : 22;
        String cleanUser = user == null ? "" : user.trim();
        if (cleanUser.isEmpty()) {
            return cleanHost + ":" + effectivePort;
        }
        return cleanUser + "@" + cleanHost + ":" + effectivePort;
    }

    /**
     * Saves which specific key (local path or {@code vault:<entryId>}) belongs to a server connection.
     * Passing a null or blank {@code keyRef} clears the binding so the server uses password/interactive
     * authentication without auto-trying other keys.
     */
    public static void saveServerKeyBinding(@NonNull Context context,
                                            @NonNull String serverKey,
                                            @Nullable String keyRef) {
        String normServer = serverKey.trim().toLowerCase(Locale.ROOT);
        if (normServer.isEmpty()) return;
        String cleanRef = keyRef == null ? "" : keyRef.trim();
        synchronized (LOCK) {
            JSONObject map = loadServerKeyBindingsObject(context);
            try {
                if (cleanRef.isEmpty()) {
                    map.remove(normServer);
                } else {
                    map.put(normServer, cleanRef);
                }
                StudioPrefsManager.getSharedPreferences(context).edit()
                    .putString(PREF_SERVER_KEY_BINDINGS, map.toString())
                    .apply();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Failed saving server key binding: " + t.getMessage());
            }
        }
    }

    /** Returns the bound key reference for this exact server connection, or {@code null} if none. */
    @Nullable
    public static String getServerKeyBinding(@NonNull Context context, @NonNull String serverKey) {
        String normServer = serverKey.trim().toLowerCase(Locale.ROOT);
        if (normServer.isEmpty()) return null;
        synchronized (LOCK) {
            JSONObject map = loadServerKeyBindingsObject(context);
            String bound = map.optString(normServer, "");
            if (!bound.isEmpty()) return bound;
            // Fallback for default SSH port 22 bindings stored without explicit ":22"
            if (normServer.endsWith(":22")) {
                String withoutPort = normServer.substring(0, normServer.length() - 3);
                bound = map.optString(withoutPort, "");
                if (!bound.isEmpty()) return bound;
            }
            return null;
        }
    }

    public static void removeServerKeyBinding(@NonNull Context context, @NonNull String serverKey) {
        saveServerKeyBinding(context, serverKey, null);
    }

    public static void removeServerKeyBindingsForRef(@NonNull Context context, @NonNull String keyRef) {
        String cleanRef = keyRef.trim();
        if (cleanRef.isEmpty()) return;
        synchronized (LOCK) {
            JSONObject map = loadServerKeyBindingsObject(context);
            List<String> toRemove = new ArrayList<>();
            java.util.Iterator<String> it = map.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (cleanRef.equals(map.optString(k, ""))) {
                    toRemove.add(k);
                }
            }
            if (!toRemove.isEmpty()) {
                for (String k : toRemove) map.remove(k);
                StudioPrefsManager.getSharedPreferences(context).edit()
                    .putString(PREF_SERVER_KEY_BINDINGS, map.toString())
                    .apply();
            }
        }
    }

    @NonNull
    public static List<String> getBoundServersForKey(@NonNull Context context, @NonNull SafeEntry entry) {
        List<String> out = new ArrayList<>();
        String vaultRef = VAULT_KEY_PREFIX + entry.id;
        String entryPath = entry.filePath.trim();
        String entryCtx = entry.contextKey.trim();
        synchronized (LOCK) {
            JSONObject map = loadServerKeyBindingsObject(context);
            java.util.Iterator<String> it = map.keys();
            while (it.hasNext()) {
                String serverKey = it.next();
                String boundRef = map.optString(serverKey, "").trim();
                if (boundRef.isEmpty()) continue;
                if (vaultRef.equals(boundRef)
                    || (!entryPath.isEmpty() && entryPath.equals(boundRef))
                    || (!entryCtx.isEmpty() && entryCtx.equals(boundRef))) {
                    out.add(serverKey);
                }
            }
        }
        return out;
    }

    @Nullable
    public static SafeEntry findVaultKeyEntryByRef(@NonNull Context context, @Nullable String keyRef) {
        if (!isVaultKeyRef(keyRef)) return null;
        String entryId = keyRef.substring(VAULT_KEY_PREFIX.length()).trim();
        if (entryId.isEmpty()) return null;
        return findById(context, entryId);
    }

    @NonNull
    public static String formatKeyDisplayLabel(@NonNull Context context, @Nullable String keyRef) {
        if (keyRef == null || keyRef.trim().isEmpty()) {
            return "Password auth";
        }
        String clean = keyRef.trim();
        if (isVaultKeyRef(clean)) {
            SafeEntry entry = findVaultKeyEntryByRef(context, clean);
            return entry != null ? ("Vault: " + entry.name) : "Vault key (missing)";
        }
        String homePrefix = TermuxConstants.TERMUX_HOME_DIR_PATH + "/";
        if (clean.startsWith(homePrefix)) {
            return "~/" + clean.substring(homePrefix.length());
        }
        return clean;
    }

    @NonNull
    private static JSONObject loadServerKeyBindingsObject(@NonNull Context context) {
        String raw = StudioPrefsManager.getSharedPreferences(context)
            .getString(PREF_SERVER_KEY_BINDINGS, "");
        if (raw == null || raw.trim().isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    @NonNull
    public static String sha256Short(@NonNull String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(12, dig.length); i++) {
                sb.append(String.format(Locale.ROOT, "%02x", dig[i]));
            }
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(input.hashCode());
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* Internal v3/v4 Cryptographic Storage (with transparent v2/v3 read migration)         */
    /* ------------------------------------------------------------------------------------ */

    private static volatile boolean sLegacyMigrated = false;

    private static void migrateLegacyVaultIfNeeded(@NonNull Context context) {
        if (sLegacyMigrated) return;
        sLegacyMigrated = true;
        try {
            List<String> legacyNames = StudioPrefsManager.getVaultEntryNames(context);
            if (legacyNames.isEmpty()) return;
            List<SafeEntry> existing = loadAllInternal(context);
            boolean changed = false;
            for (String name : legacyNames) {
                String ctxKey = "env:" + name;
                boolean already = false;
                for (SafeEntry e : existing) {
                    if (ctxKey.equals(e.contextKey)) { already = true; break; }
                }
                if (already) continue;
                String val = HardwareSecretVault.get(context, name);
                if (val != null && !val.isEmpty()) {
                    EntryType t = name.toUpperCase(Locale.ROOT).contains("API")
                        || name.toUpperCase(Locale.ROOT).contains("TOKEN")
                        ? EntryType.API_KEY : EntryType.KEY;
                    existing.add(new SafeEntry(
                        UUID.randomUUID().toString(),
                        t,
                        name,
                        val,
                        ctxKey,
                        sha256Short(val),
                        System.currentTimeMillis()
                    ));
                    changed = true;
                }
            }
            if (changed) {
                saveAllInternal(context, existing, isEncryptionEnabled(context));
            }
        } catch (Throwable ignored) {}
    }

    @NonNull
    private static List<SafeEntry> loadAllInternal(@NonNull Context context) {
        List<SafeEntry> list = new ArrayList<>();
        File file = new File(context.getFilesDir(), SAFE_FILE_NAME);
        if (!file.exists()) return list;

        try {
            byte[] raw = readAllBytes(file);
            if (raw.length == 0) return list;
            JSONObject root = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            int version = root.optInt("version", 2);
            boolean encrypted = root.optBoolean("encrypted", true);
            byte[] dek = null;
            if (encrypted) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return list;
                String wrappedDek = root.optString("wrapped_dek", "");
                if (wrappedDek.isEmpty()) return list;
                dek = unwrapDek(context, wrappedDek);
                if (dek == null) return list;
            }

            try {
                JSONArray arr = root.optJSONArray("entries");
                if (arr == null) return list;

                // Verify whole-safe HMAC-SHA512 integrity seal for v3+ encrypted envelopes
                if (encrypted && version >= 3) {
                    String savedMac = root.optString("integrity_mac", "");
                    String expectedMac = computeEnvelopeMac(dek, version, arr.toString());
                    if (savedMac.isEmpty() || !MessageDigest.isEqual(
                        savedMac.getBytes(StandardCharsets.UTF_8),
                        expectedMac.getBytes(StandardCharsets.UTF_8))) {
                        Logger.logError(LOG_TAG, "Native Secret Safe HMAC-SHA512 integrity verification failed!");
                        return list;
                    }
                }

                for (int i = 0; i < arr.length(); i++) {
                    JSONObject obj = arr.optJSONObject(i);
                    if (obj == null) continue;
                    String id = obj.optString("id", UUID.randomUUID().toString());
                    EntryType type = EntryType.fromString(obj.optString("type", "KEY"));
                    long ts = obj.optLong("ts", 0L);

                    String name;
                    String secret;
                    String ctx;
                    String fp;
                    String folder = type.defaultFolder();
                    String filePath = "";
                    String mime = defaultMimeFor(type);
                    boolean isBinary = false;
                    boolean useMasterPin = true;
                    String cHash = "";
                    String cSalt = "";
                    String cAlgo = "";

                    if (encrypted) {
                        if (version >= 3) {
                            String entrySalt = obj.optString("salt", "");
                            byte[] entryKey = deriveHkdfSubkey(dek, "entry|v3|" + type.name() + "|" + id + "|" + entrySalt, DEK_BYTES);
                            try {
                                String aad = "v3|" + type.name() + "|" + id + "|" + ts + "|" + entrySalt;
                                String payloadJson = decryptWithKey(entryKey, obj.optString("blob", ""), aad);
                                if (payloadJson == null) continue;
                                JSONObject payload = new JSONObject(payloadJson);
                                name = payload.optString("name", "Untitled");
                                secret = payload.optString("secret", "");
                                ctx = payload.optString("ctx", "");
                                fp = payload.optString("fp", sha256Short(secret));
                                folder = payload.optString("folder", type.defaultFolder());
                                filePath = payload.optString("filePath", "");
                                mime = payload.optString("mime", defaultMimeFor(type));
                                isBinary = payload.optBoolean("isBinary", false);
                                useMasterPin = payload.optBoolean("useMasterPin", true);
                                cHash = payload.optString("cPinHash", "");
                                cSalt = payload.optString("cPinSalt", "");
                                cAlgo = payload.optString("cPinAlgo", "");
                            } finally {
                                Arrays.fill(entryKey, (byte) 0);
                            }
                        } else {
                            ctx = obj.optString("ctx", "");
                            fp = obj.optString("fp", "");
                            String aad = type.name() + "|" + id + "|" + ctx;
                            String payloadJson = decryptWithKey(dek, obj.optString("blob", ""), aad);
                            if (payloadJson == null) continue;
                            JSONObject payload = new JSONObject(payloadJson);
                            name = payload.optString("name", "Untitled");
                            secret = payload.optString("secret", "");
                        }
                    } else {
                        name = obj.optString("name", "Untitled");
                        secret = obj.optString("secret", "");
                        ctx = obj.optString("ctx", "");
                        fp = obj.optString("fp", sha256Short(secret));
                        folder = obj.optString("folder", type.defaultFolder());
                        filePath = obj.optString("filePath", "");
                        mime = obj.optString("mime", defaultMimeFor(type));
                        isBinary = obj.optBoolean("isBinary", false);
                        useMasterPin = obj.optBoolean("useMasterPin", true);
                        cHash = obj.optString("cPinHash", "");
                        cSalt = obj.optString("cPinSalt", "");
                        cAlgo = obj.optString("cPinAlgo", "");
                    }
                    list.add(new SafeEntry(id, type, name, secret, ctx, fp, ts,
                        folder, filePath, mime, isBinary, useMasterPin, cHash, cSalt, cAlgo));
                }
            } finally {
                if (dek != null) Arrays.fill(dek, (byte) 0);
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed reading Native Secret Safe: " + t.getMessage());
        }
        return list;
    }

    private static boolean saveAllInternal(@NonNull Context context, @NonNull List<SafeEntry> entries, boolean encrypt) {
        byte[] dek = null;
        try {
            JSONObject root = new JSONObject();
            int version = 3;
            root.put("version", version);
            boolean useCrypto = encrypt && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M;
            root.put("encrypted", useCrypto);

            if (useCrypto) {
                dek = new byte[DEK_BYTES];
                SECURE_RANDOM.nextBytes(dek);
                root.put("wrapped_dek", wrapDek(context, dek));
                root.put("cipher", "StrongBox/TEE-AES-256-GCM+HKDF-SHA512+HMAC-SHA512");
            }

            JSONArray arr = new JSONArray();
            for (SafeEntry e : entries) {
                JSONObject obj = new JSONObject();
                obj.put("id", e.id);
                obj.put("type", e.type.name());
                obj.put("ts", e.updatedAtMs);
                if (useCrypto) {
                    byte[] saltBytes = new byte[ENTRY_SALT_BYTES];
                    SECURE_RANDOM.nextBytes(saltBytes);
                    String entrySalt = Base64.encodeToString(saltBytes, Base64.NO_WRAP);
                    obj.put("salt", entrySalt);

                    byte[] entryKey = deriveHkdfSubkey(dek, "entry|v3|" + e.type.name() + "|" + e.id + "|" + entrySalt, DEK_BYTES);
                    try {
                        JSONObject payload = new JSONObject();
                        payload.put("name", e.name);
                        payload.put("secret", e.secretValue);
                        payload.put("ctx", e.contextKey);
                        payload.put("fp", e.fingerprint);
                        payload.put("folder", e.folder);
                        payload.put("filePath", e.filePath);
                        payload.put("mime", e.mimeType);
                        payload.put("isBinary", e.isBinary);
                        payload.put("useMasterPin", e.useMasterPin);
                        payload.put("cPinHash", e.customPinHash);
                        payload.put("cPinSalt", e.customPinSalt);
                        payload.put("cPinAlgo", e.customPinAlgo);
                        String aad = "v3|" + e.type.name() + "|" + e.id + "|" + e.updatedAtMs + "|" + entrySalt;
                        obj.put("blob", encryptWithKey(entryKey, payload.toString(), aad));
                    } finally {
                        Arrays.fill(entryKey, (byte) 0);
                    }
                } else {
                    obj.put("name", e.name);
                    obj.put("secret", e.secretValue);
                    obj.put("ctx", e.contextKey);
                    obj.put("fp", e.fingerprint);
                    obj.put("folder", e.folder);
                    obj.put("filePath", e.filePath);
                    obj.put("mime", e.mimeType);
                    obj.put("isBinary", e.isBinary);
                    obj.put("useMasterPin", e.useMasterPin);
                    obj.put("cPinHash", e.customPinHash);
                    obj.put("cPinSalt", e.customPinSalt);
                    obj.put("cPinAlgo", e.customPinAlgo);
                }
                arr.put(obj);
            }
            root.put("entries", arr);
            if (useCrypto) {
                root.put("integrity_mac", computeEnvelopeMac(dek, version, arr.toString()));
            }

            File target = new File(context.getFilesDir(), SAFE_FILE_NAME);
            File tmp = new File(context.getFilesDir(), SAFE_FILE_NAME + ".tmp");
            byte[] outBytes = root.toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
                fos.write(outBytes);
                fos.getFD().sync();
            }
            try { android.system.Os.chmod(tmp.getAbsolutePath(), 0600); } catch (Throwable ignored) {}
            if (!tmp.renameTo(target)) {
                try (FileOutputStream fos = new FileOutputStream(target, false)) {
                    fos.write(outBytes);
                    fos.getFD().sync();
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            try { android.system.Os.chmod(target.getAbsolutePath(), 0600); } catch (Throwable ignored) {}
            return true;
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed saving Native Secret Safe", t);
            return false;
        } finally {
            if (dek != null) Arrays.fill(dek, (byte) 0);
        }
    }

    @Nullable
    private static String[] hashSecretPbkdf2(@NonNull String secret) {
        byte[] salt = new byte[PIN_SALT_BYTES];
        SECURE_RANDOM.nextBytes(salt);
        char[] chars = secret.toCharArray();
        try {
            String[] algoOut = new String[1];
            byte[] derived = derivePinHash(chars, salt, null, algoOut);
            try {
                return new String[] {
                    Base64.encodeToString(derived, Base64.NO_WRAP),
                    Base64.encodeToString(salt, Base64.NO_WRAP),
                    algoOut[0]
                };
            } finally {
                Arrays.fill(derived, (byte) 0);
            }
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed deriving PBKDF2 hash", t);
            return null;
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    private static boolean verifySecretPbkdf2(@NonNull String candidate, @Nullable String savedHashB64,
                                              @Nullable String savedSaltB64, @Nullable String savedAlgo) {
        if (candidate.isEmpty() || savedHashB64 == null || savedHashB64.isEmpty()
            || savedSaltB64 == null || savedSaltB64.isEmpty()) {
            return false;
        }
        char[] chars = candidate.toCharArray();
        try {
            byte[] expected = Base64.decode(savedHashB64, Base64.NO_WRAP);
            byte[] salt = Base64.decode(savedSaltB64, Base64.NO_WRAP);
            byte[] actual = derivePinHash(chars, salt, savedAlgo, new String[1]);
            try {
                return MessageDigest.isEqual(expected, actual);
            } finally {
                Arrays.fill(actual, (byte) 0);
                Arrays.fill(expected, (byte) 0);
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "PBKDF2 verification failed: " + t.getMessage());
            return false;
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    @NonNull
    private static byte[] derivePinHash(@NonNull char[] pin, @NonNull byte[] salt,
                                        @Nullable String preferredAlgo, @NonNull String[] algoUsedOut) throws Exception {
        return deriveBackupKey(pin, salt, preferredAlgo, PIN_PBKDF2_ITERATIONS, algoUsedOut);
    }

    @NonNull
    private static byte[] deriveBackupKey(@NonNull char[] pin, @NonNull byte[] salt,
                                          @Nullable String preferredAlgo, int iterations,
                                          @NonNull String[] algoUsedOut) throws Exception {
        String[] candidates = preferredAlgo != null
            ? new String[] { preferredAlgo, "PBKDF2WithHmacSHA512", "PBKDF2WithHmacSHA256" }
            : new String[] { "PBKDF2WithHmacSHA512", "PBKDF2WithHmacSHA256" };
        Exception lastErr = null;
        for (String algo : candidates) {
            try {
                SecretKeyFactory skf = SecretKeyFactory.getInstance(algo);
                PBEKeySpec spec = new PBEKeySpec(pin, salt, iterations, PIN_HASH_BITS);
                try {
                    byte[] out = skf.generateSecret(spec).getEncoded();
                    algoUsedOut[0] = algo;
                    return out;
                } finally {
                    spec.clearPassword();
                }
            } catch (Exception e) {
                lastErr = e;
            }
        }
        throw lastErr != null ? lastErr : new IllegalStateException("No PBKDF2 provider available");
    }

    /** Single-block HKDF-Expand using HMAC-SHA512 (RFC 5869) producing up to 64 bytes. */
    @NonNull
    private static byte[] deriveHkdfSubkey(@NonNull byte[] ikm, @NonNull String info, int outLen) throws Exception {
        Mac mac = Mac.getInstance(HMAC_SHA512);
        mac.init(new SecretKeySpec(ikm, HMAC_SHA512));
        mac.update(info.getBytes(StandardCharsets.UTF_8));
        mac.update((byte) 0x01);
        byte[] okm = mac.doFinal();
        try {
            return Arrays.copyOf(okm, Math.min(outLen, okm.length));
        } finally {
            Arrays.fill(okm, (byte) 0);
        }
    }

    @NonNull
    private static String computeEnvelopeMac(@NonNull byte[] dek, int version, @NonNull String entriesJson) throws Exception {
        byte[] macKey = deriveHkdfSubkey(dek, "NativeSecretSafe|v" + version + "|envelope-mac", 64);
        try {
            Mac mac = Mac.getInstance(HMAC_SHA512);
            mac.init(new SecretKeySpec(macKey, HMAC_SHA512));
            mac.update(("v" + version + "|").getBytes(StandardCharsets.UTF_8));
            mac.update(entriesJson.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(mac.doFinal(), Base64.NO_WRAP);
        } finally {
            Arrays.fill(macKey, (byte) 0);
        }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    @NonNull
    private static String wrapDek(@NonNull Context context, @NonNull byte[] dek) throws Exception {
        SecretKey master = getOrCreateMasterKey(context);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, master);
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(dek);
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }

    @RequiresApi(Build.VERSION_CODES.M)
    @Nullable
    private static byte[] unwrapDek(@NonNull Context context, @NonNull String wrapped) {
        try {
            int sep = wrapped.indexOf(':');
            if (sep <= 0 || sep >= wrapped.length() - 1) return null;
            byte[] iv = Base64.decode(wrapped.substring(0, sep), Base64.NO_WRAP);
            byte[] ct = Base64.decode(wrapped.substring(sep + 1), Base64.NO_WRAP);
            SecretKey master = getOrCreateMasterKey(context);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, master, new GCMParameterSpec(GCM_TAG_BITS, iv));
            return cipher.doFinal(ct);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed unwrapping DEK: " + t.getClass().getSimpleName());
            return null;
        }
    }

    @NonNull
    private static String encryptWithKey(@NonNull byte[] key, @NonNull String plaintext, @NonNull String aad) throws Exception {
        byte[] iv = new byte[GCM_IV_BYTES];
        SECURE_RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        byte[] ct = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }

    @Nullable
    private static String decryptWithKey(@NonNull byte[] key, @NonNull String blob, @NonNull String aad) {
        try {
            int sep = blob.indexOf(':');
            if (sep <= 0 || sep >= blob.length() - 1) return null;
            byte[] iv = Base64.decode(blob.substring(0, sep), Base64.NO_WRAP);
            byte[] ct = Base64.decode(blob.substring(sep + 1), Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Record decryption/auth failed: " + t.getClass().getSimpleName());
            return null;
        }
    }

    @RequiresApi(Build.VERSION_CODES.M)
    @NonNull
    private static synchronized SecretKey getOrCreateMasterKey(@NonNull Context context) throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);

        if (ks.containsAlias(KEY_ALIAS_STRONGBOX)) {
            KeyStore.Entry e = ks.getEntry(KEY_ALIAS_STRONGBOX, null);
            if (e instanceof KeyStore.SecretKeyEntry) {
                sp.edit().putString(PREF_KEY_BACKEND, "StrongBox HSM").apply();
                return ((KeyStore.SecretKeyEntry) e).getSecretKey();
            }
        }
        if (ks.containsAlias(KEY_ALIAS_TEE)) {
            KeyStore.Entry e = ks.getEntry(KEY_ALIAS_TEE, null);
            if (e instanceof KeyStore.SecretKeyEntry) {
                sp.edit().putString(PREF_KEY_BACKEND, "Hardware TEE").apply();
                return ((KeyStore.SecretKeyEntry) e).getSecretKey();
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
                gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS_STRONGBOX,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .setIsStrongBoxBacked(true)
                    .build());
                SecretKey key = gen.generateKey();
                sp.edit().putString(PREF_KEY_BACKEND, "StrongBox HSM").apply();
                return key;
            } catch (java.security.ProviderException ignored) {
                Logger.logInfo(LOG_TAG, "StrongBox unavailable on this device, falling back to Hardware TEE.");
            }
        }

        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS_TEE,
            KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build());
        SecretKey key = gen.generateKey();
        sp.edit().putString(PREF_KEY_BACKEND, "Hardware TEE").apply();
        return key;
    }

    @NonNull
    private static byte[] readAllBytes(@NonNull File file) throws Exception {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }
}
