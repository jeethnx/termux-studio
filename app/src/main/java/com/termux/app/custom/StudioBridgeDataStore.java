package com.termux.app.custom;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceDataStore;

import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Delegating PreferenceDataStore routing any "studio_" prefixed key directly to StudioPrefsManager.
 * <p>
 * Every write is persisted synchronously with {@link SharedPreferences.Editor#commit()} the instant
 * an option is tapped, and bumps {@link StudioPrefsManager#sConfigGeneration} so that every resumed
 * activity can detect the change and recreate itself with the new theme / font / settings.
 * Registered {@link SharedPreferences.OnSharedPreferenceChangeListener}s fire after the commit, so
 * they always observe the new value (unlike {@code OnPreferenceChangeListener}, which fires before).
 */
public class StudioBridgeDataStore extends PreferenceDataStore {

    @NonNull
    private final Context mContext;
    @NonNull
    private final SharedPreferences mStudioSp;
    @Nullable
    private final PreferenceDataStore mDelegate;

    public StudioBridgeDataStore(@NonNull Context context, @Nullable PreferenceDataStore delegate) {
        mContext = context;
        mStudioSp = StudioPrefsManager.getSharedPreferences(context);
        mDelegate = delegate;
    }

    private boolean isCustomKey(String key) {
        return StudioPrefsManager.isStudioKey(key) || key.startsWith("pref_");
    }

    @Override
    public void putString(String key, @Nullable String value) {
        if (key == null) return;
        // Bump the generation before committing so change listeners already see the new generation.
        StudioPrefsManager.notifyConfigChanged();
        if ("studio_default_distro_env".equals(key) || "pref_default_distro_env".equals(key)) {
            String env = (value == null) ? "native" : value.trim().toLowerCase(java.util.Locale.ROOT);
            mStudioSp.edit().putString("studio_default_distro_env", env).commit();
            writeTargetEnv(env);
            if ("debian".equals(env) || "ubuntu".equals(env) || "alpine".equals(env)) {
                StudioPrefsManager.sPendingTerminalCommand = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/studio-distro-boot " + env;
            } else {
                StudioPrefsManager.sPendingTerminalCommand = null;
            }
        } else if (isCustomKey(key)) {
            boolean shouldLowercase = "studio_accent_palette".equals(key)
                || "studio_ui_font".equals(key)
                || "studio_cursor_style".equals(key)
                || "studio_welcome_hud_mode".equals(key)
                || "studio_private_dns_mode".equals(key);
            String val = value != null ? (shouldLowercase ? value.trim().toLowerCase(java.util.Locale.ROOT) : value.trim()) : "";
            mStudioSp.edit().putString(key, val).commit();
        } else if (mDelegate != null) {
            mDelegate.putString(key, value);
        }
    }
    
    private void writeTargetEnv(String env) {
        try {
            new File(TermuxConstants.TERMUX_HOME_DIR_PATH).mkdirs();
            File targetEnvFile = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".studio_target_env");
            try (FileOutputStream fos = new FileOutputStream(targetEnvFile)) {
                String val = (env != null && !env.isEmpty() ? env : "native") + "\n";
                fos.write(val.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                Toast.makeText(mContext, "Active Environment: " + env, Toast.LENGTH_SHORT).show();
            });
        } catch (Exception ignored) {}
    }

    @Nullable
    @Override
    public String getString(String key, @Nullable String defValue) {
        if (key == null) return defValue;
        if (isCustomKey(key)) {
            try {
                Object val = mStudioSp.getAll().get(key);
                if (val == null) return defValue;
                if (val instanceof String) return (String) val;
                String str = String.valueOf(val);
                mStudioSp.edit().putString(key, str).commit();
                return str;
            } catch (Throwable t) {
                return defValue;
            }
        }
        return mDelegate != null ? mDelegate.getString(key, defValue) : defValue;
    }

    @Override
    public void putBoolean(String key, boolean value) {
        if (key == null) return;
        StudioPrefsManager.notifyConfigChanged();
        if (isCustomKey(key)) {
            mStudioSp.edit().putBoolean(key, value).commit();
        } else if (mDelegate != null) {
            mDelegate.putBoolean(key, value);
        }
    }

    @Override
    public boolean getBoolean(String key, boolean defValue) {
        if (key == null) return defValue;
        if (isCustomKey(key)) {
            try {
                Object val = mStudioSp.getAll().get(key);
                if (val == null) return defValue;
                if (val instanceof Boolean) return (Boolean) val;
                if (val instanceof String) {
                    String str = ((String) val).trim().toLowerCase(java.util.Locale.ROOT);
                    boolean parsed = "true".equals(str) || "1".equals(str) || "yes".equals(str) || "on".equals(str) || "pinned".equals(str);
                    mStudioSp.edit().putBoolean(key, parsed).commit();
                    return parsed;
                }
                if (val instanceof Number) {
                    boolean parsed = ((Number) val).intValue() != 0;
                    mStudioSp.edit().putBoolean(key, parsed).commit();
                    return parsed;
                }
                return defValue;
            } catch (Throwable t) {
                return defValue;
            }
        }
        return mDelegate != null ? mDelegate.getBoolean(key, defValue) : defValue;
    }

    @Override
    public void putInt(String key, int value) {
        if (key == null) return;
        StudioPrefsManager.notifyConfigChanged();
        if (isCustomKey(key)) {
            mStudioSp.edit().putInt(key, value).commit();
        } else if (mDelegate != null) {
            mDelegate.putInt(key, value);
        }
    }

    @Override
    public int getInt(String key, int defValue) {
        if (key == null) return defValue;
        if (isCustomKey(key)) {
            try {
                Object val = mStudioSp.getAll().get(key);
                if (val == null) return defValue;
                if (val instanceof Number) return ((Number) val).intValue();
                if (val instanceof String) {
                    int parsed = Integer.parseInt(((String) val).trim());
                    mStudioSp.edit().putInt(key, parsed).commit();
                    return parsed;
                }
                if (val instanceof Boolean) {
                    int parsed = ((Boolean) val) ? 1 : 0;
                    mStudioSp.edit().putInt(key, parsed).commit();
                    return parsed;
                }
                return defValue;
            } catch (Throwable t) {
                return defValue;
            }
        }
        return mDelegate != null ? mDelegate.getInt(key, defValue) : defValue;
    }
}
