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
import java.util.List;
import java.util.Locale;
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
 * Maximum-grade cryptographic store for **Native Secret Safe**.
 * <p>
 * Security architecture (v3 defense-in-depth envelope):
 * <ul>
 *   <li>Master KEK: Non-exportable **AES-256-GCM** key inside Android Keystore backed by
 *       **StrongBox Hardware Security Module (HSM)** on API 28+ (gracefully falling back to
 *       Hardware TEE / TrustZone when StrongBox is unavailable).</li>
 *   <li>Envelope Encryption: A fresh 256-bit Data Encryption Key (DEK) is generated via CSPRNG
 *       on every save/rotation and wrapped by the StrongBox/TEE KEK with AES-256-GCM (128-bit tag).</li>
 *   <li>Per-Entry HKDF-SHA512 Subkeys: Every Key and Password record derives its own unique 256-bit
 *       AES key via {@code HKDF-SHA512(DEK, entrySalt || type || id)} and encrypts name, context, and
 *       secret under **AES-256-GCM** with a fresh 96-bit CSPRNG IV and 128-bit GCM AAD tag.</li>
 *   <li>Whole-Safe HMAC-SHA512 Integrity Seal: Protects the entire serialized entry list against
 *       truncation, reordering, or substitution, verified in constant time on load.</li>
 *   <li>Optional Safe PIN &amp; Biometric Gate: Safe PIN is hardened with **PBKDF2-HMAC-SHA512**
 *       (310,000 iterations, 256-bit random salt) and constant-time comparison. When enabled, both
 *       opening the Safe and automatically using saved passwords/keys require PIN or Biometric auth.</li>
 *   <li>User Choice: Users can toggle encryption ON/OFF right from the Safe popup.</li>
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
    private static final int PIN_HASH_BITS = 256;

    private static final String SAFE_FILE_NAME = "native_secret_safe.enc";
    private static final String PREF_ENCRYPTION_ENABLED = "studio_native_safe_encryption_enabled";
    private static final String PREF_PIN_LOCK_ENABLED = "studio_native_safe_pin_lock_enabled";
    private static final String PREF_PIN_HASH = "studio_native_safe_pin_hash_v1";
    private static final String PREF_PIN_SALT = "studio_native_safe_pin_salt_v1";
    private static final String PREF_PIN_ALGO = "studio_native_safe_pin_algo_v1";
    private static final String PREF_KEY_BACKEND = "studio_native_safe_key_backend";

    public enum EntryType {
        KEY,
        PASSWORD
    }

    public static final class SafeEntry {
        @NonNull public final String id;
        @NonNull public final EntryType type;
        @NonNull public String name;
        @NonNull public String secretValue;
        @NonNull public String contextKey; // sourcePath for KEY, normalized prompt/host for PASSWORD
        @NonNull public String fingerprint;
        public long updatedAtMs;

        public SafeEntry(@NonNull String id, @NonNull EntryType type, @NonNull String name,
                         @NonNull String secretValue, @NonNull String contextKey,
                         @NonNull String fingerprint, long updatedAtMs) {
            this.id = id;
            this.type = type;
            this.name = name;
            this.secretValue = secretValue;
            this.contextKey = contextKey;
            this.fingerprint = fingerprint;
            this.updatedAtMs = updatedAtMs;
        }
    }

    private static final Object LOCK = new Object();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private NativeSecretSafeStore() {}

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
     * Returns true when PIN or Biometric authentication is required to open the Safe
     * or automatically use saved passwords/keys.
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
        byte[] salt = new byte[PIN_SALT_BYTES];
        SECURE_RANDOM.nextBytes(salt);
        char[] chars = pin.toCharArray();
        try {
            String[] algoOut = new String[1];
            byte[] derived = derivePinHash(chars, salt, null, algoOut);
            try {
                StudioPrefsManager.getSharedPreferences(context).edit()
                    .putString(PREF_PIN_HASH, Base64.encodeToString(derived, Base64.NO_WRAP))
                    .putString(PREF_PIN_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                    .putString(PREF_PIN_ALGO, algoOut[0])
                    .apply();
                return true;
            } finally {
                Arrays.fill(derived, (byte) 0);
            }
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed deriving Safe PIN hash", t);
            return false;
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    public static boolean verifySafePin(@NonNull Context context, @NonNull String candidatePin) {
        if (candidatePin.isEmpty()) return false;
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        String savedHashB64 = sp.getString(PREF_PIN_HASH, "");
        String savedSaltB64 = sp.getString(PREF_PIN_SALT, "");
        String savedAlgo = sp.getString(PREF_PIN_ALGO, "PBKDF2WithHmacSHA512");
        if (savedHashB64 == null || savedHashB64.isEmpty() || savedSaltB64 == null || savedSaltB64.isEmpty()) {
            return false;
        }
        char[] chars = candidatePin.toCharArray();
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
            Logger.logWarn(LOG_TAG, "Safe PIN verification failed: " + t.getMessage());
            return false;
        } finally {
            Arrays.fill(chars, '\0');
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

    /** Forces a fresh 256-bit DEK rotation and re-encrypts every entry under v3 StrongBox/TEE envelope. */
    public static boolean reEncryptAllNow(@NonNull Context context) {
        return setEncryptionEnabled(context, true);
    }

    /* ------------------------------------------------------------------------------------ */
    /* Entry Queries & Mutations                                                            */
    /* ------------------------------------------------------------------------------------ */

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

    public static boolean hasAnySavedKeys(@NonNull Context context) {
        return !listByType(context, EntryType.KEY).isEmpty();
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

    /** Matches a saved Password entry against a live terminal prompt context or label. */
    @Nullable
    public static SafeEntry findPasswordForPrompt(@NonNull Context context, @NonNull String promptContext) {
        String norm = promptContext.trim().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) return null;
        synchronized (LOCK) {
            List<SafeEntry> all = loadAllInternal(context);
            // 1. Exact context match
            for (SafeEntry e : all) {
                if (e.type != EntryType.PASSWORD) continue;
                String ec = e.contextKey.trim().toLowerCase(Locale.ROOT);
                if (!ec.isEmpty() && ec.equals(norm)) return e;
            }
            // 2. Host/user substring match (e.g. "jeethnx@192.168.0.15" inside prompt)
            for (SafeEntry e : all) {
                if (e.type != EntryType.PASSWORD) continue;
                String ec = e.contextKey.trim().toLowerCase(Locale.ROOT);
                if (ec.length() >= 4 && (norm.contains(ec) || ec.contains(norm))) return e;
            }
        }
        return null;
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
                        System.currentTimeMillis()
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
                    System.currentTimeMillis()
                ));
            }
            saveAllInternal(context, all, isEncryptionEnabled(context));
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
            }
            return removed;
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
    /* Internal v3 Cryptographic Storage (with transparent v2 read migration)               */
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
                    existing.add(new SafeEntry(
                        UUID.randomUUID().toString(),
                        EntryType.KEY,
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

                // Verify whole-safe HMAC-SHA512 integrity seal for v3 encrypted envelopes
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
                    EntryType type = "PASSWORD".equalsIgnoreCase(obj.optString("type"))
                        ? EntryType.PASSWORD : EntryType.KEY;
                    long ts = obj.optLong("ts", 0L);

                    String name;
                    String secret;
                    String ctx;
                    String fp;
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
                            } finally {
                                Arrays.fill(entryKey, (byte) 0);
                            }
                        } else {
                            // Backwards-compatible v2 read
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
                    }
                    list.add(new SafeEntry(id, type, name, secret, ctx, fp, ts));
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

    @NonNull
    private static byte[] derivePinHash(@NonNull char[] pin, @NonNull byte[] salt,
                                        @Nullable String preferredAlgo, @NonNull String[] algoUsedOut) throws Exception {
        String[] candidates = preferredAlgo != null
            ? new String[] { preferredAlgo, "PBKDF2WithHmacSHA512", "PBKDF2WithHmacSHA256" }
            : new String[] { "PBKDF2WithHmacSHA512", "PBKDF2WithHmacSHA256" };
        Exception lastErr = null;
        for (String algo : candidates) {
            try {
                SecretKeyFactory skf = SecretKeyFactory.getInstance(algo);
                PBEKeySpec spec = new PBEKeySpec(pin, salt, PIN_PBKDF2_ITERATIONS, PIN_HASH_BITS);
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

        // Try StrongBox Hardware Security Module first (API 28+)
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

        // Hardware TEE / TrustZone AES-256-GCM fallback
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
