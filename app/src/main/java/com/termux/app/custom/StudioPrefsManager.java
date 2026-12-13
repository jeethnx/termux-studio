package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.util.Base64;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Single source of truth for Termux Studio UI Preferences ("termux_studio_v3_prefs").
 * Backed by generation counting and salted PIN hashing.
 */
public final class StudioPrefsManager {

    public static final String PREF_FILE_NAME = "termux_studio_v3_prefs";

    public static final String KEY_STUDIO_UI_FONT = "studio_ui_font";
    public static final String KEY_STUDIO_ACCENT_PALETTE = "studio_accent_palette";
    public static final String KEY_STUDIO_INFINITE_SCROLLBACK = "studio_infinite_scrollback";
    public static final String KEY_STUDIO_DEFAULT_DISTRO_ENV = "studio_default_distro_env";
    public static final String KEY_STUDIO_APP_LOCK_ENABLED = "studio_app_lock_enabled";
    public static final String KEY_STUDIO_APP_LOCK_PIN_HASH = "studio_app_lock_pin_hash";
    public static final String KEY_STUDIO_APP_LOCK_PIN_SALT = "studio_app_lock_pin_salt";
    public static final String KEY_STUDIO_APP_LOCK_USE_BIOMETRICS = "studio_app_lock_use_biometrics";
    public static final String KEY_STUDIO_STARRED_SESSIONS = "studio_starred_sessions";
    /** One-shot flag: distro whose session must be opened the next time TermuxActivity connects. */
    public static final String KEY_STUDIO_PENDING_DISTRO_LAUNCH = "studio_pending_distro_launch";

    // Native upgrades
    public static final String KEY_STUDIO_SAF_MOUNTS = "studio_saf_mounts";
    public static final String KEY_STUDIO_VAULT_ENTRY_PREFIX = "studio_vault_entry_";
    public static final String KEY_STUDIO_PROXY_TUNNEL_ENABLED = "studio_proxy_tunnel_enabled";
    public static final String KEY_STUDIO_PROXY_ENDPOINT = "studio_proxy_endpoint";
    public static final String KEY_STUDIO_EVENT_HOOKS_ENABLED = "studio_event_hooks_enabled";
    public static final String KEY_STUDIO_TURBO_WAKELOCK = "studio_turbo_wakelock";
    public static final String KEY_STUDIO_ENABLE_ALT_REPOS = "studio_enable_alt_repos";
    public static final String KEY_STUDIO_ONE_TAP_COPY = "studio_one_tap_copy";
    public static final String KEY_STUDIO_CODE_PREVIEW_ENGINE = "studio_code_preview_engine";
    public static final String DEFAULT_PROXY_ENDPOINT = "http://127.0.0.1:18118";

    public static boolean isTurboWakeLockEnabled(@NonNull Context context) {
        return safeGetBoolean(getSharedPreferences(context), KEY_STUDIO_TURBO_WAKELOCK, false);
    }

    public static boolean isOneTapCopyEnabled(@NonNull Context context) {
        return safeGetBoolean(getSharedPreferences(context), KEY_STUDIO_ONE_TAP_COPY, true);
    }

    public static boolean isCodePreviewEngineEnabled(@NonNull Context context) {
        return safeGetBoolean(getSharedPreferences(context), KEY_STUDIO_CODE_PREVIEW_ENGINE, true);
    }

    public static final String FONT_ROUNDED = "rounded";
    public static final String FONT_GEOMETRIC = "geometric";
    public static final String FONT_MONOSPACE = "monospace";
    public static final String FONT_SYSTEM = "system";

    public static final String KEY_STUDIO_TERMINAL_FONT_SIZE = "studio_terminal_font_size";
    public static final int TERMINAL_FONT_MIN_PT = 6;
    public static final int TERMINAL_FONT_MAX_PT = 32;
    public static final int TERMINAL_FONT_DEFAULT_PT = 12;

    /** Converts a Settings slider value in pt (6..32) to Termux terminal font size in pixels. */
    public static int fontPtToPx(int pt, float density, int minPx, int maxPx) {
        int clampedPt = Math.max(TERMINAL_FONT_MIN_PT, Math.min(TERMINAL_FONT_MAX_PT, pt));
        float safeDensity = density > 0.5f ? density : 1.0f;
        int px = Math.round(clampedPt * safeDensity);
        if (px % 2 == 1 && px + 1 <= maxPx) px++;
        return Math.max(minPx, Math.min(maxPx, px));
    }

    /** Converts Termux terminal font size in pixels back to the Settings slider pt range (6..32). */
    public static int fontPxToPt(int px, float density) {
        float safeDensity = density > 0.5f ? density : 1.0f;
        int pt = Math.round(px / safeDensity);
        return Math.max(TERMINAL_FONT_MIN_PT, Math.min(TERMINAL_FONT_MAX_PT, pt));
    }

    public static final String DISTRO_NATIVE = "native";

    /** Non-native proot-distro environments. Also guards against shell injection in launch commands. */
    public static final Set<String> SUPPORTED_DISTROS = Collections.unmodifiableSet(new HashSet<>(
        Arrays.asList("debian", "ubuntu", "alpine")));

    /** Config generation counter incremented on every preference change. */
    public static volatile long sConfigGeneration = 1L;

    public static volatile String sPendingDistroLaunch = null;
    public static volatile String sPendingTerminalCommand = null;
    public static volatile boolean sPendingNativeX11Launch = false;
    public static volatile long sLastDistroLaunchMs = 0L;

    private StudioPrefsManager() {}

    @NonNull
    public static SharedPreferences getSharedPreferences(@NonNull Context context) {
        return context.getApplicationContext().getSharedPreferences(PREF_FILE_NAME, Context.MODE_PRIVATE);
    }

    public static void notifyConfigChanged() {
        sConfigGeneration++;
    }

    public static boolean isStudioKey(@Nullable String key) {
        return key != null && (key.startsWith("studio_")
            || KEY_STUDIO_UI_FONT.equals(key)
            || KEY_STUDIO_ACCENT_PALETTE.equals(key)
            || KEY_STUDIO_INFINITE_SCROLLBACK.equals(key)
            || KEY_STUDIO_DEFAULT_DISTRO_ENV.equals(key)
            || KEY_STUDIO_APP_LOCK_ENABLED.equals(key));
    }

    public static boolean safeGetBoolean(@NonNull SharedPreferences sp, @NonNull String key, boolean defValue) {
        try {
            java.util.Map<String, ?> all = sp.getAll();
            if (all == null || !all.containsKey(key)) return defValue;
            Object val = all.get(key);
            if (val == null) return defValue;
            if (val instanceof Boolean) return (Boolean) val;
            if (val instanceof String) {
                String str = ((String) val).trim().toLowerCase(Locale.ROOT);
                boolean parsed = "true".equals(str) || "1".equals(str) || "yes".equals(str) || "on".equals(str);
                try { sp.edit().putBoolean(key, parsed).commit(); } catch (Throwable ignored) {}
                return parsed;
            }
            if (val instanceof Number) {
                boolean parsed = ((Number) val).intValue() != 0;
                try { sp.edit().putBoolean(key, parsed).commit(); } catch (Throwable ignored) {}
                return parsed;
            }
            return defValue;
        } catch (Throwable t) {
            return defValue;
        }
    }

    @Nullable
    public static String safeGetString(@NonNull SharedPreferences sp, @NonNull String key, @Nullable String defValue) {
        try {
            java.util.Map<String, ?> all = sp.getAll();
            if (all == null || !all.containsKey(key)) return defValue;
            Object val = all.get(key);
            if (val == null) return defValue;
            if (val instanceof String) return (String) val;
            String str = String.valueOf(val);
            try { sp.edit().putString(key, str).commit(); } catch (Throwable ignored) {}
            return str;
        } catch (Throwable t) {
            return defValue;
        }
    }

    public static int safeGetInt(@NonNull SharedPreferences sp, @NonNull String key, int defValue) {
        try {
            java.util.Map<String, ?> all = sp.getAll();
            if (all == null || !all.containsKey(key)) return defValue;
            Object val = all.get(key);
            if (val == null) return defValue;
            if (val instanceof Number) return ((Number) val).intValue();
            if (val instanceof String) {
                int parsed = Integer.parseInt(((String) val).trim());
                try { sp.edit().putInt(key, parsed).commit(); } catch (Throwable ignored) {}
                return parsed;
            }
            if (val instanceof Boolean) {
                int parsed = ((Boolean) val) ? 1 : 0;
                try { sp.edit().putInt(key, parsed).commit(); } catch (Throwable ignored) {}
                return parsed;
            }
            return defValue;
        } catch (Throwable t) {
            return defValue;
        }
    }

    @NonNull
    public static String getAccentPalette(@NonNull Context context) {
        String val = safeGetString(getSharedPreferences(context), KEY_STUDIO_ACCENT_PALETTE, StudioThemeEngine.PALETTE_TEAL);
        return val != null ? val : StudioThemeEngine.PALETTE_TEAL;
    }

    @NonNull
    public static String getUiFont(@NonNull Context context) {
        String val = safeGetString(getSharedPreferences(context), KEY_STUDIO_UI_FONT, FONT_ROUNDED);
        return val != null ? val : FONT_ROUNDED;
    }

    @NonNull
    public static Typeface getUiTypeface(@NonNull Context context) {
        String font = getUiFont(context);
        switch (font) {
            case FONT_GEOMETRIC: {
                Typeface tf = loadStudioFont(context, "studio_font_bold");
                return tf != null ? tf : Typeface.create("sans-serif", Typeface.BOLD);
            }
            case FONT_MONOSPACE: {
                Typeface tf = loadStudioFont(context, "studio_font_mono");
                return tf != null ? tf : Typeface.MONOSPACE;
            }
            case FONT_SYSTEM:
                return Typeface.SERIF;
            case FONT_ROUNDED:
            default: {
                Typeface tf = loadStudioFont(context, "studio_font_rounded");
                return tf != null ? tf : Typeface.create("sans-serif-rounded", Typeface.NORMAL);
            }
        }
    }

    @Nullable
    private static Typeface loadStudioFont(@NonNull Context context, @NonNull String fontResName) {
        try {
            int resId = context.getResources().getIdentifier(fontResName, "font", context.getPackageName());
            if (resId != 0) {
                return androidx.core.content.res.ResourcesCompat.getFont(context, resId);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** @deprecated use {@link StudioFontHelper#applyGlobalFont(Context, View)} which preserves styles. */
    @Deprecated
    public static void applyTypefaceToViewTree(@Nullable View view, @NonNull Typeface typeface) {
        StudioFontHelper.applyTypeface(view, typeface);
    }

    public static boolean isInfiniteScrollbackEnabled(@NonNull Context context) {
        return safeGetBoolean(getSharedPreferences(context), KEY_STUDIO_INFINITE_SCROLLBACK, true);
    }

    /** Returns a validated, lower-case distro alias or {@link #DISTRO_NATIVE}. */
    @NonNull
    public static String getDefaultDistroEnv(@NonNull Context context) {
        String value = safeGetString(getSharedPreferences(context), KEY_STUDIO_DEFAULT_DISTRO_ENV, DISTRO_NATIVE);
        if (value == null) return DISTRO_NATIVE;
        value = value.toLowerCase(Locale.ROOT);
        return SUPPORTED_DISTROS.contains(value) ? value : DISTRO_NATIVE;
    }

    public static boolean isSupportedDistro(@Nullable String distro) {
        return distro != null && SUPPORTED_DISTROS.contains(distro);
    }

    /** Request that TermuxActivity opens a new session for {@code distro} as soon as it connects. */
    public static void requestPendingDistroLaunch(@NonNull Context context, @NonNull String distro) {
        if (!isSupportedDistro(distro)) return;
        getSharedPreferences(context).edit().putString(KEY_STUDIO_PENDING_DISTRO_LAUNCH, distro).commit();
    }

    /** Returns and clears the pending distro launch request, or {@code null} if there is none. */
    @Nullable
    public static String consumePendingDistroLaunch(@NonNull Context context) {
        SharedPreferences sp = getSharedPreferences(context);
        String distro = safeGetString(sp, KEY_STUDIO_PENDING_DISTRO_LAUNCH, null);
        if (distro == null) return null;
        sp.edit().remove(KEY_STUDIO_PENDING_DISTRO_LAUNCH).commit();
        return isSupportedDistro(distro) ? distro : null;
    }

    public static boolean isAppLockEnabled(@NonNull Context context) {
        return safeGetBoolean(getSharedPreferences(context), KEY_STUDIO_APP_LOCK_ENABLED, false);
    }

    public static boolean isAppLockUseBiometrics(@NonNull Context context) {
        return safeGetBoolean(getSharedPreferences(context), KEY_STUDIO_APP_LOCK_USE_BIOMETRICS, false);
    }

    public static boolean hasPinSet(@NonNull Context context) {
        SharedPreferences sp = getSharedPreferences(context);
        String hash = safeGetString(sp, KEY_STUDIO_APP_LOCK_PIN_HASH, "");
        return hash != null && !hash.isEmpty();
    }

    public static boolean savePin(@NonNull Context context, @NonNull String pin, boolean useBiometrics) {
        if (pin.length() < 4 || pin.length() > 6) return false;
        try {
            byte[] salt = new byte[16];
            new SecureRandom().nextBytes(salt);
            String saltBase64 = Base64.encodeToString(salt, Base64.NO_WRAP);
            String hashBase64 = hashPin(pin, salt);

            getSharedPreferences(context).edit()
                .putBoolean(KEY_STUDIO_APP_LOCK_ENABLED, true)
                .putString(KEY_STUDIO_APP_LOCK_PIN_HASH, hashBase64)
                .putString(KEY_STUDIO_APP_LOCK_PIN_SALT, saltBase64)
                .putBoolean(KEY_STUDIO_APP_LOCK_USE_BIOMETRICS, useBiometrics)
                .commit();

            notifyConfigChanged();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean verifyPin(@NonNull Context context, @NonNull String inputPin) {
        try {
            SharedPreferences sp = getSharedPreferences(context);
            String savedHash = sp.getString(KEY_STUDIO_APP_LOCK_PIN_HASH, "");
            String savedSalt = sp.getString(KEY_STUDIO_APP_LOCK_PIN_SALT, "");
            if (savedHash.isEmpty() || savedSalt.isEmpty()) return false;

            byte[] salt = Base64.decode(savedSalt, Base64.NO_WRAP);
            String inputHash = hashPin(inputPin, salt);
            return savedHash.equals(inputHash);
        } catch (Throwable t) {
            return false;
        }
    }

    @NonNull
    private static String hashPin(@NonNull String pin, @NonNull byte[] salt) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(salt);
        byte[] digest = md.digest(pin.getBytes("UTF-8"));
        return Base64.encodeToString(digest, Base64.NO_WRAP);
    }

    @NonNull
    public static Set<String> getStarredSessions(@NonNull Context context) {
        Set<String> set = getSharedPreferences(context).getStringSet(KEY_STUDIO_STARRED_SESSIONS, null);
        return set != null ? new HashSet<>(set) : new HashSet<String>();
    }

    public static boolean isSessionStarred(@NonNull Context context, @Nullable String sessionHandle) {
        if (sessionHandle == null) return false;
        return getStarredSessions(context).contains(sessionHandle);
    }

    public static void setSessionStarred(@NonNull Context context, @Nullable String sessionHandle, boolean starred) {
        if (sessionHandle == null) return;
        Set<String> set = getStarredSessions(context);
        if (starred) {
            set.add(sessionHandle);
        } else {
            set.remove(sessionHandle);
        }
        // Starring is session state, not UI configuration: do not bump sConfigGeneration, otherwise
        // TermuxActivity would needlessly recreate itself on its next resume.
        getSharedPreferences(context).edit().putStringSet(KEY_STUDIO_STARRED_SESSIONS, set).commit();
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Proxy injector / event hooks                                                             */
    /* ---------------------------------------------------------------------------------------- */

    public static boolean isProxyTunnelEnabled(@NonNull Context context) {
        return safeGetBoolean(getSharedPreferences(context), KEY_STUDIO_PROXY_TUNNEL_ENABLED, true);
    }

    @NonNull
    public static String getProxyEndpoint(@NonNull Context context) {
        String value = safeGetString(getSharedPreferences(context), KEY_STUDIO_PROXY_ENDPOINT, DEFAULT_PROXY_ENDPOINT);
        return value == null || value.trim().isEmpty() ? DEFAULT_PROXY_ENDPOINT : value.trim();
    }

    public static boolean areEventHooksEnabled(@NonNull Context context) {
        return getSharedPreferences(context).getBoolean(KEY_STUDIO_EVENT_HOOKS_ENABLED, true);
    }



    /* ---------------------------------------------------------------------------------------- */
    /* SAF mounts (alias -> persisted tree URI)                                                 */
    /* ---------------------------------------------------------------------------------------- */

    private static final String SAF_SEPARATOR = "\t";

    /** Alias (lower-case a-z, 0-9, _ and -) to persisted tree URI string. */
    @NonNull
    public static java.util.Map<String, String> getSafMounts(@NonNull Context context) {
        java.util.Map<String, String> result = new java.util.TreeMap<>();
        Set<String> set = getSharedPreferences(context).getStringSet(KEY_STUDIO_SAF_MOUNTS, null);
        if (set == null) return result;
        for (String entry : set) {
            int idx = entry.indexOf(SAF_SEPARATOR);
            if (idx > 0 && idx < entry.length() - 1) result.put(entry.substring(0, idx), entry.substring(idx + 1));
        }
        return result;
    }

    public static boolean isValidSafAlias(@Nullable String alias) {
        return alias != null && alias.matches("[a-z0-9][a-z0-9_-]{0,31}");
    }

    public static boolean putSafMount(@NonNull Context context, @NonNull String alias, @NonNull String treeUri) {
        if (!isValidSafAlias(alias)) return false;
        java.util.Map<String, String> mounts = getSafMounts(context);
        mounts.put(alias, treeUri);
        return saveSafMounts(context, mounts);
    }

    public static boolean removeSafMount(@NonNull Context context, @NonNull String alias) {
        java.util.Map<String, String> mounts = getSafMounts(context);
        if (mounts.remove(alias) == null) return false;
        return saveSafMounts(context, mounts);
    }

    private static boolean saveSafMounts(@NonNull Context context, @NonNull java.util.Map<String, String> mounts) {
        Set<String> set = new HashSet<>();
        for (java.util.Map.Entry<String, String> e : mounts.entrySet()) set.add(e.getKey() + SAF_SEPARATOR + e.getValue());
        return getSharedPreferences(context).edit().putStringSet(KEY_STUDIO_SAF_MOUNTS, set).commit();
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Secret vault blobs (Base64(IV):Base64(ciphertext)), see HardwareSecretVault              */
    /* ---------------------------------------------------------------------------------------- */

    @NonNull
    public static java.util.List<String> getVaultEntryNames(@NonNull Context context) {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (String key : getSharedPreferences(context).getAll().keySet()) {
            if (key.startsWith(KEY_STUDIO_VAULT_ENTRY_PREFIX)) names.add(key.substring(KEY_STUDIO_VAULT_ENTRY_PREFIX.length()));
        }
        Collections.sort(names);
        return names;
    }

    @Nullable
    public static String getVaultBlob(@NonNull Context context, @NonNull String name) {
        return getSharedPreferences(context).getString(KEY_STUDIO_VAULT_ENTRY_PREFIX + name, null);
    }

    public static boolean putVaultBlob(@NonNull Context context, @NonNull String name, @NonNull String blob) {
        return getSharedPreferences(context).edit().putString(KEY_STUDIO_VAULT_ENTRY_PREFIX + name, blob).commit();
    }

    public static boolean removeVaultBlob(@NonNull Context context, @NonNull String name) {
        return getSharedPreferences(context).edit().remove(KEY_STUDIO_VAULT_ENTRY_PREFIX + name).commit();
    }
}
