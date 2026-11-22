package com.termux.app.custom;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceDataStore;

import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * Single source of truth for the "Charcoal &amp; Teal Customization" preferences.
 * <p>
 * Every read and write goes through the {@link SharedPreferences} instance owned by
 * {@link TermuxAppSharedPreferences} (file {@code com.termux_preferences}), which is the exact
 * same storage Termux uses for its own app preferences. The settings screen writes through
 * {@link DataStore}, and {@code TermuxActivity} (via {@link NativeUpgradeController}) reads through
 * the getters below and listens with an {@link SharedPreferences.OnSharedPreferenceChangeListener}
 * registered on that same instance, so every change is applied immediately.
 * <p>
 * The defaults here MUST match the {@code app:defaultValue}s in {@code res/xml/root_preferences.xml}.
 */
public final class CharcoalPreferences {

    public static final String KEY_WELCOME_HUD_MODE = "studio_welcome_hud_mode";
    public static final String KEY_SHOW_STATUS_ICONS = "studio_show_status_icons";
    public static final String KEY_DEFAULT_DISTRO_ENV = "studio_default_distro_env";
    public static final String KEY_ENABLE_SHIZUKU_BRIDGE = "studio_enable_shizuku_bridge";
    public static final String KEY_BIOMETRIC_LOCK_ELEVATED = "studio_biometric_lock_elevated";
    public static final String KEY_CHARCOAL_TERMINAL_THEME = "studio_charcoal_terminal_theme";

    public static final String HUD_MODE_AUTOHIDE = "autohide";
    public static final String HUD_MODE_PINNED = "pinned";
    public static final String HUD_MODE_HIDDEN = "hidden";

    public static final String DISTRO_NATIVE = "native";

    public static final String DEFAULT_WELCOME_HUD_MODE = HUD_MODE_AUTOHIDE;
    public static final boolean DEFAULT_SHOW_STATUS_ICONS = true;
    public static final String DEFAULT_DEFAULT_DISTRO_ENV = DISTRO_NATIVE;
    public static final boolean DEFAULT_ENABLE_SHIZUKU_BRIDGE = false;
    public static final boolean DEFAULT_BIOMETRIC_LOCK_ELEVATED = false;
    public static final boolean DEFAULT_CHARCOAL_TERMINAL_THEME = true;

    /** Charcoal terminal palette applied when {@link #KEY_CHARCOAL_TERMINAL_THEME} is enabled. */
    public static final String CHARCOAL_TERMINAL_BACKGROUND = "#121417";
    public static final String CHARCOAL_TERMINAL_FOREGROUND = "#ECEFF1";

    private static final Set<String> HUD_MODES = Collections.unmodifiableSet(new HashSet<>(
        Arrays.asList(HUD_MODE_AUTOHIDE, HUD_MODE_PINNED, HUD_MODE_HIDDEN)));

    /** Allowed distro values. Also guards against shell injection when building the login command. */
    private static final Set<String> DISTROS = Collections.unmodifiableSet(new HashSet<>(
        Arrays.asList(DISTRO_NATIVE, "debian", "ubuntu", "alpine")));

    private static final Set<String> STRING_KEYS = Collections.unmodifiableSet(new HashSet<>(
        Arrays.asList(KEY_WELCOME_HUD_MODE, KEY_DEFAULT_DISTRO_ENV)));

    private static final Set<String> BOOLEAN_KEYS = Collections.unmodifiableSet(new HashSet<>(
        Arrays.asList(KEY_SHOW_STATUS_ICONS, KEY_ENABLE_SHIZUKU_BRIDGE,
            KEY_BIOMETRIC_LOCK_ELEVATED, KEY_CHARCOAL_TERMINAL_THEME)));

    private CharcoalPreferences() {}



    /** Get the Termux-owned {@link SharedPreferences} backing these preferences. */
    @Nullable
    public static SharedPreferences getSharedPreferences(@Nullable TermuxAppSharedPreferences preferences) {
        return preferences == null ? null : preferences.getSharedPreferences();
    }

    public static boolean isManagedKey(@Nullable String key) {
        return key != null && (STRING_KEYS.contains(key) || BOOLEAN_KEYS.contains(key));
    }



    @NonNull
    public static String getWelcomeHudMode(@Nullable SharedPreferences sp) {
        String value = getString(sp, KEY_WELCOME_HUD_MODE, DEFAULT_WELCOME_HUD_MODE);
        return HUD_MODES.contains(value) ? value : DEFAULT_WELCOME_HUD_MODE;
    }

    public static boolean shouldShowStatusIcons(@Nullable SharedPreferences sp) {
        return getBoolean(sp, KEY_SHOW_STATUS_ICONS, DEFAULT_SHOW_STATUS_ICONS);
    }

    /** Returns a validated, lower-case distro alias or {@link #DISTRO_NATIVE}. */
    @NonNull
    public static String getDefaultDistroEnv(@Nullable SharedPreferences sp) {
        String value = getString(sp, KEY_DEFAULT_DISTRO_ENV, DEFAULT_DEFAULT_DISTRO_ENV).toLowerCase(Locale.ROOT);
        return DISTROS.contains(value) ? value : DISTRO_NATIVE;
    }

    public static boolean isShizukuBridgeEnabled(@Nullable SharedPreferences sp) {
        return getBoolean(sp, KEY_ENABLE_SHIZUKU_BRIDGE, DEFAULT_ENABLE_SHIZUKU_BRIDGE);
    }

    public static boolean isBiometricLockEnabled(@Nullable SharedPreferences sp) {
        return getBoolean(sp, KEY_BIOMETRIC_LOCK_ELEVATED, DEFAULT_BIOMETRIC_LOCK_ELEVATED);
    }

    public static boolean isCharcoalTerminalThemeEnabled(@Nullable SharedPreferences sp) {
        return getBoolean(sp, KEY_CHARCOAL_TERMINAL_THEME, DEFAULT_CHARCOAL_TERMINAL_THEME);
    }

    /**
     * Force the charcoal background, foreground and the active palette's cursor color into the terminal
     * color {@link Properties} loaded from {@code ~/.termux/colors.properties} (which may be empty if the
     * file does not exist yet).
     */
    public static void applyCharcoalTerminalColors(@NonNull android.content.Context context, @NonNull Properties props) {
        int primary = StudioThemeEngine.getActivePalette(context).primary;
        String accentHex = String.format(Locale.ROOT, "#%06X", primary & 0xFFFFFF);
        props.setProperty("background", CHARCOAL_TERMINAL_BACKGROUND);
        props.setProperty("foreground", CHARCOAL_TERMINAL_FOREGROUND);
        props.setProperty("cursor", accentHex);
        props.setProperty("color254", accentHex);
    }



    @NonNull
    private static String getString(@Nullable SharedPreferences sp, @NonNull String key, @NonNull String def) {
        if (sp == null) return def;
        try {
            String value = sp.getString(key, def);
            return value == null ? def : value;
        } catch (ClassCastException e) {
            return def;
        }
    }

    private static boolean getBoolean(@Nullable SharedPreferences sp, @NonNull String key, boolean def) {
        if (sp == null) return def;
        try {
            return sp.getBoolean(key, def);
        } catch (ClassCastException e) {
            return def;
        }
    }



    /**
     * {@link PreferenceDataStore} used by {@code SettingsActivity.RootPreferencesFragment}, following
     * the same pattern as Termux's other preference fragments (e.g. TerminalViewPreferencesDataStore).
     * Routes both Charcoal keys and all "studio_" keys so no setting is ever silently dropped.
     */
    public static final class DataStore extends PreferenceDataStore {

        @Nullable
        private final SharedPreferences mSharedPreferences;
        @NonNull
        private final SharedPreferences mStudioSharedPreferences;

        public DataStore(@NonNull Context context) {
            mSharedPreferences = getSharedPreferences(TermuxAppSharedPreferences.build(context, true));
            mStudioSharedPreferences = StudioPrefsManager.getSharedPreferences(context);
        }

        @Override
        public void putString(String key, @Nullable String value) {
            if (key == null) return;
            if (StudioPrefsManager.isStudioKey(key)) {
                mStudioSharedPreferences.edit().putString(key, value).commit();
                return;
            }
            if (mSharedPreferences == null) return;
            mSharedPreferences.edit().putString(key, value).commit();
        }

        @Nullable
        @Override
        public String getString(String key, @Nullable String defValue) {
            if (key == null) return defValue;
            if (StudioPrefsManager.isStudioKey(key)) {
                return mStudioSharedPreferences.getString(key, defValue);
            }
            switch (key) {
                case KEY_WELCOME_HUD_MODE:
                    return getWelcomeHudMode(mSharedPreferences);
                case KEY_DEFAULT_DISTRO_ENV:
                    return getDefaultDistroEnv(mSharedPreferences);
                default:
                    if (mSharedPreferences == null) return defValue;
                    try {
                        return mSharedPreferences.getString(key, defValue);
                    } catch (ClassCastException e) {
                        return defValue;
                    }
            }
        }

        @Override
        public void putBoolean(String key, boolean value) {
            if (key == null) return;
            if (StudioPrefsManager.isStudioKey(key)) {
                mStudioSharedPreferences.edit().putBoolean(key, value).commit();
                return;
            }
            if (mSharedPreferences == null) return;
            mSharedPreferences.edit().putBoolean(key, value).commit();
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            if (key == null) return defValue;
            if (StudioPrefsManager.isStudioKey(key)) {
                return mStudioSharedPreferences.getBoolean(key, defValue);
            }
            switch (key) {
                case KEY_SHOW_STATUS_ICONS:
                    return shouldShowStatusIcons(mSharedPreferences);
                case KEY_ENABLE_SHIZUKU_BRIDGE:
                    return isShizukuBridgeEnabled(mSharedPreferences);
                case KEY_BIOMETRIC_LOCK_ELEVATED:
                    return isBiometricLockEnabled(mSharedPreferences);
                case KEY_CHARCOAL_TERMINAL_THEME:
                    return isCharcoalTerminalThemeEnabled(mSharedPreferences);
                default:
                    return CharcoalPreferences.getBoolean(mSharedPreferences, key, defValue);
            }
        }

        @Override
        public void putInt(String key, int value) {
            if (key == null) return;
            if (StudioPrefsManager.isStudioKey(key)) {
                mStudioSharedPreferences.edit().putInt(key, value).commit();
                return;
            }
            if (mSharedPreferences != null) {
                mSharedPreferences.edit().putInt(key, value).commit();
            }
        }

        @Override
        public int getInt(String key, int defValue) {
            if (key == null) return defValue;
            if (StudioPrefsManager.isStudioKey(key)) {
                return mStudioSharedPreferences.getInt(key, defValue);
            }
            if (mSharedPreferences != null) {
                try {
                    return mSharedPreferences.getInt(key, defValue);
                } catch (ClassCastException e) {
                    return defValue;
                }
            }
            return defValue;
        }
    }

}
