package com.termux.app.activities;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.activity.result.ActivityResult;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.DialogFragment;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.preference.EditTextPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.termux.TermuxConstants;
import com.termux.app.custom.CharcoalPreferences;
import com.termux.app.custom.StudioPermissionWizard;
import com.termux.app.custom.StudioSystemBridge;
import com.termux.app.custom.WirelessAdbEngine;
import com.termux.app.custom.StudioBootstrapProvisioner;
import com.termux.app.custom.StudioBridgeDataStore;
import com.termux.app.custom.StudioDialogs;
import com.termux.app.custom.StudioFontHelper;
import com.termux.app.custom.StudioMassSyncEngine;
import com.termux.app.custom.StudioPhantomKillerManager;
import com.termux.app.custom.StudioPrefsManager;
import com.termux.app.custom.StudioSessionEnvironment;
import com.termux.app.custom.StudioUserPackagePlugin;
import com.termux.app.custom.StudioThemeEngine;
import com.termux.shared.termux.settings.preferences.TermuxAPIAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxFloatAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxTaskerAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxWidgetAppSharedPreferences;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.theme.NightMode;

public class SettingsActivity extends AppCompatActivity {

    private String mAppliedAccentPalette;
    private String mAppliedUiFont;

    /**
     * Applies the studio font to every preference screen's lazily-bound RecyclerView rows and to every
     * dialog shown by a DialogFragment (ListPreference / EditTextPreference pickers).
     */
    private final FragmentManager.FragmentLifecycleCallbacks mFontLifecycleCallbacks =
        new FragmentManager.FragmentLifecycleCallbacks() {
            @Override
            public void onFragmentViewCreated(@NonNull FragmentManager fm, @NonNull Fragment f,
                                              @NonNull View v, @Nullable Bundle savedInstanceState) {
                // RootPreferencesFragment attaches its own listener in onViewCreated().
                if (f instanceof PreferenceFragmentCompat && !(f instanceof RootPreferencesFragment)) {
                    StudioFontHelper.attachPreferenceStyling(SettingsActivity.this, (PreferenceFragmentCompat) f);
                }
            }

            @Override
            public void onFragmentStarted(@NonNull FragmentManager fm, @NonNull Fragment f) {
                // DialogFragment.onStart() has already called Dialog.show(), so its views exist.
                if (f instanceof DialogFragment) {
                    StudioFontHelper.applyToDialog(SettingsActivity.this, ((DialogFragment) f).getDialog());
                }
            }
        };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Must run before super.onCreate() so the whole screen inflates with the accent overlay.
        StudioThemeEngine.applyThemeOverlay(this);
        mAppliedAccentPalette = StudioPrefsManager.getAccentPalette(this);
        mAppliedUiFont = StudioPrefsManager.getUiFont(this);
        super.onCreate(savedInstanceState);

        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);

        getSupportFragmentManager().registerFragmentLifecycleCallbacks(mFontLifecycleCallbacks, true);

        setContentView(R.layout.activity_settings);
        if (savedInstanceState == null) {
            getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.settings, new RootPreferencesFragment())
                .commit();
        }

        AppCompatActivityUtils.setToolbar(this, R.id.settings_toolbar);
        AppCompatActivityUtils.setShowBackButtonInActionBar(this, true);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle("Settings");
        }
        setTitle("Settings");
        StudioThemeEngine.applySystemBars(this, StudioThemeEngine.CHARCOAL_BG);
        StudioFontHelper.applyGlobalFont(this, getWindow().getDecorView());
    }

    @Override
    protected void onResume() {
        super.onResume();
        StudioThemeEngine.applySystemBars(this, StudioThemeEngine.CHARCOAL_BG);
        com.termux.app.custom.StudioNativeAuthority.refreshActiveDashboardIfOpen(this);
        if (StudioPermissionWizard.sWizardActive) {
            StudioPermissionWizard.onActivityResumed(this);
        }
        // Theme or font changed elsewhere while we were paused: repaint with the new values.
        if (!StudioPrefsManager.getAccentPalette(this).equals(mAppliedAccentPalette)
            || !StudioPrefsManager.getUiFont(this).equals(mAppliedUiFont)) {
            recreate();
            return;
        }
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle("Settings");
        }
        setTitle("Settings");
        StudioFontHelper.applyGlobalFont(this, getWindow().getDecorView());
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        StudioPermissionWizard.onRuntimePermissionsResult(this, requestCode);
    }

    @Override
    protected void onDestroy() {
        getSupportFragmentManager().unregisterFragmentLifecycleCallbacks(mFontLifecycleCallbacks);
        super.onDestroy();
    }

    @Override
    public boolean onSupportNavigateUp() {
        onBackPressed();
        return true;
    }

    public static class RootPreferencesFragment extends PreferenceFragmentCompat {

        /**
         * Fires AFTER the new value has been committed (unlike OnPreferenceChangeListener, which fires
         * before the value is persisted), so every refresh below reads the fresh value.
         * Held as a field: SharedPreferences only keeps weak references to listeners.
         */
        private final SharedPreferences.OnSharedPreferenceChangeListener mStudioPrefsListener =
            (sharedPreferences, key) -> onStudioPreferenceCommitted(key);

        private final com.termux.app.custom.StudioUsbOtgBridge.StateListener mUsbStateListener = () -> {
            Activity activity = getActivity();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            activity.runOnUiThread(() -> {
                Preference usbPref = findPreference("studio_usb_otg_suite");
                if (usbPref != null) updateUsbOtgSummary(usbPref, activity);
            });
        };

        private final android.content.BroadcastReceiver mLiveStatusReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                Activity activity = getActivity();
                if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
                String action = intent == null ? "" : intent.getAction();
                if (WirelessAdbEngine.ACTION_WIRELESS_ADB_STATE_CHANGED.equals(action)) {
                    Preference wirelessPref = findPreference("studio_wireless_adb_pair");
                    if (wirelessPref != null) updateWirelessAdbSummary(wirelessPref, activity);
                } else if (com.termux.app.custom.StudioAdminPrivilegeController.ACTION_ADMIN_STATE_CHANGED.equals(action)) {
                    Preference adminPref = findPreference("studio_one_tap_admin");
                    if (adminPref != null) updateOneTapAdminSummary(adminPref, activity);
                }
            }
        };
        private boolean mLiveStatusReceiverRegistered = false;

        @Override
        public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
            super.onViewCreated(view, savedInstanceState);
            // Titles and summaries are bound lazily by the RecyclerView: style each row on attach.
            // Also tints every PreferenceCategory title with the active palette primary.
            StudioFontHelper.attachPreferenceStyling(view.getContext(), this);
        }

        @Override
        public void onResume() {
            super.onResume();
            if (getActivity() != null && ((AppCompatActivity) getActivity()).getSupportActionBar() != null) {
                ((AppCompatActivity) getActivity()).getSupportActionBar().setTitle("Settings");
            }
            Context context = getContext();
            if (context != null) {
                StudioPrefsManager.getSharedPreferences(context).registerOnSharedPreferenceChangeListener(mStudioPrefsListener);
                com.termux.app.custom.StudioUsbOtgBridge.getInstance(context).addListener(mUsbStateListener);
                try {
                    android.content.IntentFilter filter = new android.content.IntentFilter();
                    filter.addAction(WirelessAdbEngine.ACTION_WIRELESS_ADB_STATE_CHANGED);
                    filter.addAction(com.termux.app.custom.StudioAdminPrivilegeController.ACTION_ADMIN_STATE_CHANGED);
                    androidx.core.content.ContextCompat.registerReceiver(
                        context, mLiveStatusReceiver, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
                    mLiveStatusReceiverRegistered = true;
                } catch (Throwable ignored) {}
                Preference adminPref = findPreference("studio_one_tap_admin");
                if (adminPref != null) updateOneTapAdminSummary(adminPref, context);
                Preference usbPref = findPreference("studio_usb_otg_suite");
                if (usbPref != null) updateUsbOtgSummary(usbPref, context);
                Preference wirelessPref = findPreference("studio_wireless_adb_pair");
                if (wirelessPref != null) updateWirelessAdbSummary(wirelessPref, context);
                syncTerminalFontSizeSlider(context);
            }
        }

        @Override
        public void onPause() {
            Context context = getContext();
            if (context != null) {
                StudioPrefsManager.getSharedPreferences(context).unregisterOnSharedPreferenceChangeListener(mStudioPrefsListener);
                com.termux.app.custom.StudioUsbOtgBridge.getInstance(context).removeListener(mUsbStateListener);
                if (mLiveStatusReceiverRegistered) {
                    try { context.unregisterReceiver(mLiveStatusReceiver); } catch (Throwable ignored) {}
                    mLiveStatusReceiverRegistered = false;
                }
            }
            super.onPause();
        }

        private void onStudioPreferenceCommitted(@Nullable String key) {
            Activity activity = getActivity();
            if (key == null || activity == null || activity.isFinishing()) return;

            switch (key) {
                case StudioPrefsManager.KEY_STUDIO_ACCENT_PALETTE:
                case StudioPrefsManager.KEY_STUDIO_UI_FONT:
                    // Repaint the Settings screen itself in the new theme / font on the spot.
                    // TermuxActivity sees the bumped sConfigGeneration and recreates on resume.
                    activity.recreate();
                    break;
                case StudioPrefsManager.KEY_STUDIO_DEFAULT_DISTRO_ENV:
                    refreshSummary(StudioPrefsManager.KEY_STUDIO_DEFAULT_DISTRO_ENV);
                    break;
                default:
                    refreshSummary(key);
                    break;
            }
        }

        /** Make sure the visible summary matches the committed value immediately. */
        private void refreshSummary(@NonNull String key) {
            Preference preference = findPreference(key);
            if (preference instanceof ListPreference) {
                ListPreference listPreference = (ListPreference) preference;
                Context context = getContext();
                if (context == null) return;
                String value = StudioPrefsManager.getSharedPreferences(context).getString(key, listPreference.getValue());
                if (value != null && !value.equals(listPreference.getValue())) listPreference.setValue(value);
            }
        }

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            Context context = getContext();
            if (context == null) return;

            // Bridge Charcoal and Studio preferences so no setting prefixed with "studio_" is dropped.
            getPreferenceManager().setPreferenceDataStore(new StudioBridgeDataStore(context, new CharcoalPreferences.DataStore(context)));

            setPreferencesFromResource(R.xml.root_preferences, rootKey);

            ListPreference envPref = findPreference("studio_default_distro_env");
            if (envPref != null) {
                envPref.setOnPreferenceChangeListener((p, newValue) -> {
                    String env = (newValue == null) ? "native" : String.valueOf(newValue).trim().toLowerCase(java.util.Locale.ROOT);
                    SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
                    SharedPreferences.Editor ed = sp.edit()
                        .putString("studio_default_distro_env", env)
                        .remove(StudioPrefsManager.KEY_STUDIO_PENDING_DISTRO_LAUNCH);
                    if ("debian".equals(env) || "ubuntu".equals(env) || "alpine".equals(env)) {
                        ed.putString("pending_env_login_distro", env);
                    } else {
                        ed.remove("pending_env_login_distro").remove("active_distro_name");
                        StudioPrefsManager.sPendingTerminalCommand = null;
                    }
                    ed.commit();
                    try {
                        java.io.File envFile = new java.io.File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".studio_target_env");
                        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(envFile)) {
                            fos.write((env + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                    } catch (Throwable ignored) {}
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing()) {
                        activity.finish();
                    }
                    return true;
                });
            }
            
            configureTerminalFontSizePreference(context);
            configureAppLockPreferences(context);
            configureNativeUpgradePreferences(context);

            new Thread() {
                @Override
                public void run() {
                    configureTermuxAPIPreference(context);
                    configureTermuxFloatPreference(context);
                    configureTermuxTaskerPreference(context);
                    configureTermuxWidgetPreference(context);
                    configureAboutPreference(context);
                }
            }.start();
        }

        private void configureTerminalFontSizePreference(@NonNull Context context) {
            androidx.preference.SeekBarPreference fontSlider = findPreference(StudioPrefsManager.KEY_STUDIO_TERMINAL_FONT_SIZE);
            if (fontSlider == null) return;
            fontSlider.setMin(StudioPrefsManager.TERMINAL_FONT_MIN_PT);
            fontSlider.setMax(StudioPrefsManager.TERMINAL_FONT_MAX_PT);
            fontSlider.setSeekBarIncrement(1);
            fontSlider.setUpdatesContinuously(true);
            syncTerminalFontSizeSlider(context);

            fontSlider.setOnPreferenceChangeListener((preference, newValue) -> {
                if (!(newValue instanceof Integer)) return false;
                int newPt = (Integer) newValue;
                com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences termuxPrefs =
                    com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences.build(context);
                if (termuxPrefs == null) return false;
                int[] bounds = com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences.getDefaultFontSizes(context);
                float density = context.getResources().getDisplayMetrics().density;
                int newPx = StudioPrefsManager.fontPtToPx(newPt, density, bounds[1], bounds[2]);
                termuxPrefs.setFontSize(newPx);
                StudioPrefsManager.notifyConfigChanged();
                fontSlider.setSummary(newPt + " pt (" + newPx + " px) \u2014 Live terminal text size");
                return true;
            });
        }

        private void syncTerminalFontSizeSlider(@NonNull Context context) {
            androidx.preference.SeekBarPreference fontSlider = findPreference(StudioPrefsManager.KEY_STUDIO_TERMINAL_FONT_SIZE);
            if (fontSlider == null) return;
            com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences termuxPrefs =
                com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences.build(context);
            if (termuxPrefs == null) return;
            int currentPx = termuxPrefs.getFontSize();
            float density = context.getResources().getDisplayMetrics().density;
            int currentPt = StudioPrefsManager.fontPxToPt(currentPx, density);
            fontSlider.setValue(currentPt);
            fontSlider.setSummary(currentPt + " pt (" + currentPx + " px) \u2014 Live terminal text size");
        }

        private void configureAppLockPreferences(@NonNull Context context) {
            SwitchPreferenceCompat lockPref = findPreference(StudioPrefsManager.KEY_STUDIO_APP_LOCK_ENABLED);
            if (lockPref != null) {
                lockPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean enabling = (Boolean) newValue;
                    if (enabling && !StudioPrefsManager.hasPinSet(context)) {
                        showPinSetupDialog(context, lockPref);
                        return false;
                    }
                    return true;
                });
            }

            Preference changePinPref = findPreference("studio_change_pin");
            if (changePinPref != null) {
                changePinPref.setOnPreferenceClickListener(p -> {
                    showPinSetupDialog(context, lockPref);
                    return true;
                });
            }
        }

        private void showPinSetupDialog(@NonNull Context context, @Nullable SwitchPreferenceCompat lockPref) {
            Activity activity = getActivity();
            if (activity == null || activity.isFinishing()) return;

            LinearLayout container = new LinearLayout(activity);
            container.setOrientation(LinearLayout.VERTICAL);
            container.setPadding(48, 24, 48, 24);

            EditText pinInput = new EditText(activity);
            pinInput.setHint("Enter 4-6 digit PIN");
            pinInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);

            EditText pinConfirm = new EditText(activity);
            pinConfirm.setHint("Confirm PIN");
            pinConfirm.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);

            CheckBox bioCheck = new CheckBox(activity);
            bioCheck.setText("Also allow Fingerprint / Biometrics");
            bioCheck.setChecked(StudioPrefsManager.isAppLockUseBiometrics(context));

            container.addView(pinInput);
            container.addView(pinConfirm);
            container.addView(bioCheck);

            StudioDialogs.show(activity, StudioDialogs.builder(activity)
                .setTitle("Set Terminal PIN")
                .setView(container)
                .setPositiveButton("Save PIN", (dialog, which) -> {
                    String p1 = pinInput.getText().toString().trim();
                    String p2 = pinConfirm.getText().toString().trim();
                    if (p1.length() < 4 || p1.length() > 6) {
                        Toast.makeText(activity, "PIN must be 4 to 6 digits", Toast.LENGTH_SHORT).show();
                        if (lockPref != null) lockPref.setChecked(false);
                        return;
                    }
                    if (!p1.equals(p2)) {
                        Toast.makeText(activity, "PINs do not match", Toast.LENGTH_SHORT).show();
                        if (lockPref != null) lockPref.setChecked(false);
                        return;
                    }
                    boolean saved = StudioPrefsManager.savePin(context, p1, bioCheck.isChecked());
                    if (saved) {
                        Toast.makeText(activity, "PIN saved successfully", Toast.LENGTH_SHORT).show();
                        if (lockPref != null) lockPref.setChecked(true);
                    } else {
                        Toast.makeText(activity, "Failed to save PIN", Toast.LENGTH_SHORT).show();
                        if (lockPref != null) lockPref.setChecked(false);
                    }
                })
                .setNegativeButton("Cancel", (dialog, which) -> {
                    if (lockPref != null) lockPref.setChecked(StudioPrefsManager.isAppLockEnabled(context));
                })
                .setOnCancelListener(dialog -> {
                    if (lockPref != null) lockPref.setChecked(StudioPrefsManager.isAppLockEnabled(context));
                }));
        }

        private void configureTermuxAPIPreference(@NonNull Context context) {
            Preference termuxAPIPreference = findPreference("termux_api");
            if (termuxAPIPreference != null) {
                TermuxAPIAppSharedPreferences preferences = TermuxAPIAppSharedPreferences.build(context, false);
                termuxAPIPreference.setVisible(preferences != null);
            }
        }

        private void configureTermuxFloatPreference(@NonNull Context context) {
            Preference termuxFloatPreference = findPreference("termux_float");
            if (termuxFloatPreference != null) {
                TermuxFloatAppSharedPreferences preferences = TermuxFloatAppSharedPreferences.build(context, false);
                termuxFloatPreference.setVisible(preferences != null);
            }
        }

        private void configureTermuxTaskerPreference(@NonNull Context context) {
            Preference termuxTaskerPreference = findPreference("termux_tasker");
            if (termuxTaskerPreference != null) {
                TermuxTaskerAppSharedPreferences preferences = TermuxTaskerAppSharedPreferences.build(context, false);
                termuxTaskerPreference.setVisible(preferences != null);
            }
        }

        private void configureTermuxWidgetPreference(@NonNull Context context) {
            Preference termuxWidgetPreference = findPreference("termux_widget");
            if (termuxWidgetPreference != null) {
                TermuxWidgetAppSharedPreferences preferences = TermuxWidgetAppSharedPreferences.build(context, false);
                termuxWidgetPreference.setVisible(preferences != null);
            }
        }

        private void configureAboutPreference(@NonNull Context context) {
            Preference aboutPreference = findPreference("about");
            if (aboutPreference != null) {
                aboutPreference.setOnPreferenceClickListener(preference -> {
                    context.startActivity(new Intent(context, AboutActivity.class));
                    return true;
                });
            }
        }

        /* ------------------------------------------------------------------------------------ */
        /* Native upgrades: SAF mounts, secret vault, proxy injector                            */
        /* ------------------------------------------------------------------------------------ */

        private final ActivityResultLauncher<Intent> mSafPickerLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), this::onSafPickerResult);

        private final ActivityResultLauncher<Intent> mGgufPickerLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                Activity activity = getActivity();
                Intent data = result.getData();
                if (activity == null || result.getResultCode() != Activity.RESULT_OK || data == null || data.getData() == null) return;
                com.termux.app.custom.StudioAiPanelController.importPickedGgufUri(activity, data.getData(), () -> {
                    Preference aiPref = findPreference("studio_ai_suite_plugin");
                    if (aiPref != null) updateAiSuiteSummary(aiPref, activity);
                });
            });

        private void launchSettingsGgufPicker() {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            try {
                mGgufPickerLauncher.launch(intent);
            } catch (ActivityNotFoundException e) {
                Toast.makeText(requireContext(), "No file picker available on this device", Toast.LENGTH_LONG).show();
            }
        }

        private void updateAiSuiteSummary(@NonNull Preference pref, @NonNull Context context) {
            String aiName = com.termux.app.custom.StudioAiConfig.getAiName(context);
            if (!com.termux.app.custom.StudioAiConfig.isModuleActivated(context)) {
                pref.setSummary("Deactivated · Tap to activate " + aiName + " AI module");
                return;
            }
            String modelLabel = com.termux.app.custom.StudioAiConfig.getActiveModelDisplayLabel(context);
            boolean binOk = com.termux.app.custom.StudioAiConfig.isLlamaBinaryInstalled();
            boolean liveOn = com.termux.app.custom.StudioAiConfig.isAiFeaturesEnabled(context);
            pref.setSummary("Activated · " + aiName + " · " + modelLabel
                + (binOk ? " · LLama ready" : " · Tap to configure")
                + (liveOn ? "" : " · Live assistant off"));
        }

        private void updateProxyDashboardSummary(@NonNull Preference pref, @NonNull Context context) {
            com.termux.app.custom.StudioProtectiveProxyServer proxy =
                com.termux.app.custom.StudioProtectiveProxyServer.getInstance(context);
            if (proxy.isRunning()) {
                pref.setSummary("Active on " + proxy.getLocalEndpoint()
                    + " · " + proxy.getBlockedCount() + " threats blocked · Tap to open dashboard");
            } else {
                pref.setSummary("Stopped · Tap to open Proxy Dashboard");
            }
        }

        private void configureNativeUpgradePreferences(@NonNull Context context) {
            Preference grantPermsPref = findPreference("studio_grant_all_permissions");
            if (grantPermsPref != null) {
                grantPermsPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null) StudioPermissionWizard.startFullPermissionFlow(activity);
                    return true;
                });
            }

            Preference oneTapAdminPref = findPreference("studio_one_tap_admin");
            if (oneTapAdminPref != null) {
                updateOneTapAdminSummary(oneTapAdminPref, context);
                oneTapAdminPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing()) {
                        com.termux.app.custom.StudioAdminPrivilegeController.onBlankAdminButtonClicked(
                            activity,
                            () -> updateOneTapAdminSummary(oneTapAdminPref, activity)
                        );
                    }
                    return true;
                });
            }

            Preference tunnelsPref = findPreference("studio_port_tunnels");
            if (tunnelsPref != null) {
                tunnelsPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                        com.termux.app.custom.StudioTunnelManager.showTunnelManagerDialog(activity);
                    }
                    return true;
                });
            }

            Preference clipHistPref = findPreference("studio_clipboard_history");
            if (clipHistPref != null) {
                clipHistPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                        com.termux.app.custom.StudioClipboardManager.showClipboardHistoryDialog(activity, null);
                    }
                    return true;
                });
            }

            Preference usbOtgPref = findPreference("studio_usb_otg_suite");
            if (usbOtgPref != null) {
                updateUsbOtgSummary(usbOtgPref, context);
                usbOtgPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing()) {
                        com.termux.app.custom.StudioUsbAdbDialog.showUsbOtg(activity);
                    }
                    return true;
                });
            }

            Preference wirelessAdbPref = findPreference("studio_wireless_adb_pair");
            if (wirelessAdbPref != null) {
                updateWirelessAdbSummary(wirelessAdbPref, context);
                wirelessAdbPref.setOnPreferenceChangeListener((p, newValue) -> {
                    Activity activity = getActivity();
                    if (activity != null) {
                        boolean checked = Boolean.TRUE.equals(newValue);
                        if (checked) {
                            WirelessAdbEngine.setToggleEnabled(activity, true);
                            boolean wirelessOn = com.termux.app.custom.SystemTelemetryHelper.isWirelessDebuggingEnabled(activity);
                            if (WirelessAdbEngine.isLikelyPaired(activity) && wirelessOn) {
                                WirelessAdbEngine.enableAndConnect(activity, true);
                            } else {
                                WirelessAdbEngine.openWirelessDebuggingSettings(activity);
                            }
                        } else {
                            WirelessAdbEngine.setToggleEnabled(activity, false);
                            WirelessAdbEngine.disconnect(activity);
                            Toast.makeText(activity, "Wireless ADB: Off", Toast.LENGTH_SHORT).show();
                        }
                        updateWirelessAdbSummary(wirelessAdbPref, activity);
                    }
                    return true;
                });
            }

            Preference safPreference = findPreference("studio_saf_mount_picker");
            if (safPreference != null) {
                updateSafSummary(safPreference, context);
                safPreference.setOnPreferenceClickListener(p -> {
                    if (StudioPrefsManager.getSafMounts(context).isEmpty()) launchSafPicker();
                    else showSafMountsDialog();
                    return true;
                });
            }

            Preference vaultPreference = findPreference("studio_secret_vault_manage");
            if (vaultPreference != null) {
                vaultPreference.setSummary(com.termux.app.custom.NativeSecretSafeStore.getEncryptionTierLabel(context));
                vaultPreference.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing()) {
                        com.termux.app.custom.StudioVaultActivity.launch(activity);
                    }
                    return true;
                });
            }

            SwitchPreferenceCompat renewPref = findPreference(com.termux.app.custom.StudioRenewProtocol.KEY_RENEW_PROTOCOL_ENABLED);
            if (renewPref != null) {
                renewPref.setChecked(com.termux.app.custom.StudioRenewProtocol.isEnabled(context));
                renewPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean enabled = Boolean.TRUE.equals(newValue);
                    com.termux.app.custom.StudioRenewProtocol.setEnabled(context, enabled);
                    Toast.makeText(context,
                        enabled ? "Renew Protocol enabled (use 'renew <target>' in terminal)"
                                : "Renew Protocol disabled",
                        Toast.LENGTH_SHORT).show();
                    return true;
                });
            }

            SwitchPreferenceCompat autoCorrectPref = findPreference(com.termux.app.custom.StudioCommandAutoCorrect.PREF_KEY);
            if (autoCorrectPref != null) {
                autoCorrectPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean enabled = Boolean.TRUE.equals(newValue);
                    com.termux.app.custom.StudioCommandAutoCorrect.setEnabled(context, enabled);
                    Toast.makeText(context,
                        enabled ? "Command Input Auto-Correct enabled" : "Command Input Auto-Correct disabled",
                        Toast.LENGTH_SHORT).show();
                    return true;
                });
            }

            Preference authorityPref = findPreference("studio_native_authority_dashboard");
            if (authorityPref != null) {
                authorityPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null) com.termux.app.custom.StudioNativeAuthority.showAuthorityDashboardDialog(activity);
                    return true;
                });
            }

            SwitchPreferenceCompat animPref = findPreference("studio_zero_anim_scale");
            if (animPref != null) {
                animPref.setOnPreferenceChangeListener((p, newValue) -> {
                    com.termux.app.custom.StudioNativeAuthority.toggleZeroAnimationScale(context, (Boolean) newValue);
                    return true;
                });
            }

            ListPreference dnsPref = findPreference("studio_private_dns_mode");
            if (dnsPref != null) {
                dnsPref.setOnPreferenceChangeListener((p, newValue) -> {
                    com.termux.app.custom.StudioNativeAuthority.setPrivateDns(context, String.valueOf(newValue));
                    return true;
                });
            }

            SwitchPreferenceCompat suPref = findPreference("studio_enable_native_su");
            if (suPref != null) {
                suPref.setOnPreferenceChangeListener((p, newValue) -> {
                    com.termux.app.custom.StudioNativeAuthority.toggleNativeSuBinary((Boolean) newValue);
                    return true;
                });
            }

            Preference syncNowPref = findPreference("studio_install_basics_btn");
            if (syncNowPref != null) {
                syncNowPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null) {
                        Toast.makeText(activity, "Running full update, sync & package audit...", Toast.LENGTH_SHORT).show();
                        StudioMassSyncEngine.runFullAuditAndSync(activity, true);
                    }
                    return true;
                });
            }

            SwitchPreferenceCompat autoSyncPref = findPreference("studio_auto_mass_sync_enabled");
            if (autoSyncPref != null) {
                autoSyncPref.setOnPreferenceChangeListener((p, newValue) -> {
                    boolean enabled = (Boolean) newValue;
                    if (enabled) StudioMassSyncEngine.scheduleIntervalPolling(context);
                    else StudioMassSyncEngine.cancelPolling(context);
                    return true;
                });
            }

            androidx.preference.SeekBarPreference intervalPref = findPreference("studio_sync_interval_hours");
            if (intervalPref != null) {
                intervalPref.setOnPreferenceChangeListener((p, newValue) -> {
                    StudioMassSyncEngine.scheduleIntervalPolling(context);
                    return true;
                });
            }

            Preference aiSuitePref = findPreference("studio_ai_suite_plugin");
            SwitchPreferenceCompat aiPrivacyToggle = findPreference(com.termux.app.custom.StudioAiConfig.PREF_AI_FEATURES_ENABLED);
            if (aiPrivacyToggle != null) {
                aiPrivacyToggle.setOnPreferenceChangeListener((p, newVal) -> {
                    boolean enabled = Boolean.TRUE.equals(newVal);
                    com.termux.app.custom.StudioAiConfig.setAiFeaturesEnabled(context, enabled);
                    if (!enabled) {
                        Toast.makeText(context, "AI features off (predictions & Copilot paused; AI chat & icon kept)", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(context, "AI features & live assistant enabled", Toast.LENGTH_SHORT).show();
                    }
                    if (aiSuitePref != null) updateAiSuiteSummary(aiSuitePref, context);
                    return true;
                });
            }
            if (aiSuitePref != null) {
                updateAiSuiteSummary(aiSuitePref, context);
                aiSuitePref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing()) {
                        if (!com.termux.app.custom.StudioAiConfig.isModuleActivated(activity)) {
                            com.termux.app.custom.StudioAiPanelController.showActivationPromptDialog(
                                activity,
                                () -> updateAiSuiteSummary(aiSuitePref, activity)
                            );
                        } else {
                            com.termux.app.custom.StudioAiPanelController.showAiSettingsDialog(
                                activity,
                                this::launchSettingsGgufPicker,
                                () -> updateAiSuiteSummary(aiSuitePref, activity)
                            );
                        }
                    }
                    return true;
                });
            }

            SwitchPreferenceCompat aiHealthToggle = findPreference(com.termux.app.custom.StudioAiHealthMonitor.PREF_ENABLED);
            androidx.preference.SeekBarPreference aiHealthInterval = findPreference(com.termux.app.custom.StudioAiHealthMonitor.PREF_INTERVAL_HOURS);
            SwitchPreferenceCompat aiHealthAutoFix = findPreference(com.termux.app.custom.StudioAiHealthMonitor.PREF_AUTOFIX_ENABLED);
            Preference aiHealthReportPref = findPreference("studio_ai_health_report_now");
            if (aiHealthReportPref != null) {
                aiHealthReportPref.setSummary(com.termux.app.custom.StudioAiHealthMonitor.getSettingsSummary(context));
                aiHealthReportPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing()) {
                        com.termux.app.custom.StudioAiHealthMonitor.showHealthMonitorDialog(activity);
                    }
                    return true;
                });
            }
            if (aiHealthToggle != null) {
                aiHealthToggle.setOnPreferenceChangeListener((p, newVal) -> {
                    boolean enabled = Boolean.TRUE.equals(newVal);
                    com.termux.app.custom.StudioAiHealthMonitor.setEnabled(context, enabled);
                    if (aiHealthReportPref != null) {
                        aiHealthReportPref.setSummary(com.termux.app.custom.StudioAiHealthMonitor.getSettingsSummary(context));
                    }
                    return true;
                });
            }
            if (aiHealthInterval != null) {
                aiHealthInterval.setOnPreferenceChangeListener((p, newVal) -> {
                    int hours = (newVal instanceof Number)
                        ? ((Number) newVal).intValue()
                        : com.termux.app.custom.StudioAiHealthMonitor.DEFAULT_INTERVAL_HOURS;
                    com.termux.app.custom.StudioAiHealthMonitor.setIntervalHours(context, hours);
                    if (aiHealthReportPref != null) {
                        aiHealthReportPref.setSummary(com.termux.app.custom.StudioAiHealthMonitor.getSettingsSummary(context));
                    }
                    return true;
                });
            }
            if (aiHealthAutoFix != null) {
                aiHealthAutoFix.setOnPreferenceChangeListener((p, newVal) -> {
                    com.termux.app.custom.StudioAiHealthMonitor.setAutoFixEnabled(context, Boolean.TRUE.equals(newVal));
                    return true;
                });
            }

            Preference doubleTapPref = findPreference("studio_double_tap_mapper");
            if (doubleTapPref != null) {
                doubleTapPref.setSummary(com.termux.app.custom.StudioTapGestureMapper.getSummary(context, 2));
                doubleTapPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing()) {
                        com.termux.app.custom.StudioTapGestureMapper.showPickerDialog(
                            activity, 2,
                            () -> doubleTapPref.setSummary(com.termux.app.custom.StudioTapGestureMapper.getSummary(activity, 2))
                        );
                    }
                    return true;
                });
            }

            Preference tripleTapPref = findPreference("studio_triple_tap_mapper");
            if (tripleTapPref != null) {
                tripleTapPref.setSummary(com.termux.app.custom.StudioTapGestureMapper.getSummary(context, 3));
                tripleTapPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing()) {
                        com.termux.app.custom.StudioTapGestureMapper.showPickerDialog(
                            activity, 3,
                            () -> tripleTapPref.setSummary(com.termux.app.custom.StudioTapGestureMapper.getSummary(activity, 3))
                        );
                    }
                    return true;
                });
            }

            Preference proxyDashPref = findPreference("studio_proxy_dashboard");
            if (proxyDashPref != null) {
                updateProxyDashboardSummary(proxyDashPref, context);
                proxyDashPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null && !activity.isFinishing()) {
                        com.termux.app.custom.StudioProxyDialog.show(activity);
                        updateProxyDashboardSummary(proxyDashPref, activity);
                    }
                    return true;
                });
            }

            SwitchPreferenceCompat proxyTogglePref = findPreference(StudioPrefsManager.KEY_STUDIO_PROXY_TUNNEL_ENABLED);
            if (proxyTogglePref != null) {
                proxyTogglePref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean enabled = Boolean.TRUE.equals(newValue);
                    StudioPrefsManager.getSharedPreferences(context).edit()
                        .putBoolean(StudioPrefsManager.KEY_STUDIO_PROXY_TUNNEL_ENABLED, enabled).apply();
                    com.termux.app.custom.StudioProtectiveProxyServer.ensureRunningIfEnabledAsync(context, () -> {
                        android.app.Activity act = getActivity();
                        if (act == null || act.isFinishing() || act.isDestroyed()) return;
                        act.runOnUiThread(() -> {
                            com.termux.app.custom.StudioProtectiveProxyServer proxy =
                                com.termux.app.custom.StudioProtectiveProxyServer.getInstance(act);
                            if (proxyDashPref != null) updateProxyDashboardSummary(proxyDashPref, act);
                            Toast.makeText(act,
                                enabled ? "Protective Anonymising Proxy active on " + proxy.getLocalEndpoint()
                                    : "Protective Anonymising Proxy stopped",
                                Toast.LENGTH_SHORT).show();
                        });
                    });
                    return true;
                });
            }

            EditTextPreference proxyEndpoint = findPreference(StudioPrefsManager.KEY_STUDIO_PROXY_ENDPOINT);
            if (proxyEndpoint != null) {
                proxyEndpoint.setOnPreferenceChangeListener((preference, newValue) -> {
                    String endpoint = newValue == null ? "" : newValue.toString().trim();
                    if (!StudioSessionEnvironment.isValidProxyEndpoint(endpoint)) {
                        Toast.makeText(context, "Invalid proxy endpoint. Use e.g. http://127.0.0.1:18118", Toast.LENGTH_LONG).show();
                        return false;
                    }
                    StudioPrefsManager.getSharedPreferences(context).edit()
                        .putString(StudioPrefsManager.KEY_STUDIO_PROXY_ENDPOINT, endpoint).apply();
                    com.termux.app.custom.StudioProtectiveProxyServer.ensureRunningIfEnabledAsync(context);
                    return true;
                });
            }

            SwitchPreferenceCompat wakeLockPref = findPreference(StudioPrefsManager.KEY_STUDIO_TURBO_WAKELOCK);
            if (wakeLockPref != null) {
                wakeLockPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean on = Boolean.TRUE.equals(newValue);
                    Toast.makeText(context,
                        on ? "Turbo CPU Wake-Lock enabled for active terminal sessions"
                            : "Turbo CPU Wake-Lock disabled",
                        Toast.LENGTH_SHORT).show();
                    return true;
                });
            }

            SwitchPreferenceCompat altReposPref = findPreference(StudioPrefsManager.KEY_STUDIO_ENABLE_ALT_REPOS);
            if (altReposPref != null) {
                altReposPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean on = Boolean.TRUE.equals(newValue);
                    StudioPrefsManager.getSharedPreferences(context).edit()
                        .putBoolean(StudioPrefsManager.KEY_STUDIO_ENABLE_ALT_REPOS, on).apply();
                    if (on) StudioBootstrapProvisioner.ensureProvisionedAsync(context);
                    Toast.makeText(context,
                        on ? "Alternative repositories synced" : "Alternative repositories disabled",
                        Toast.LENGTH_SHORT).show();
                    return true;
                });
            }

            SwitchPreferenceCompat hooksPref = findPreference(StudioPrefsManager.KEY_STUDIO_EVENT_HOOKS_ENABLED);
            if (hooksPref != null) {
                hooksPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean on = Boolean.TRUE.equals(newValue);
                    if (on) com.termux.app.custom.StudioSuiteProvisioner.ensureAllScriptsAndHooksAsync(context);
                    Toast.makeText(context,
                        on ? "Termux event hooks enabled" : "Termux event hooks disabled",
                        Toast.LENGTH_SHORT).show();
                    return true;
                });
            }

            SwitchPreferenceCompat phantomPref = findPreference(StudioPhantomKillerManager.KEY_DISABLE_PHANTOM_KILLER);
            if (phantomPref != null) {
                boolean liveDisabled = StudioPhantomKillerManager.isPhantomKillerDisabled(context);
                phantomPref.setChecked(liveDisabled);
                phantomPref.setSummary(StudioPhantomKillerManager.getLiveStatusSummary(context));
                phantomPref.setOnPreferenceChangeListener((preference, newValue) -> {
                    boolean disableKiller = Boolean.TRUE.equals(newValue);
                    phantomPref.setEnabled(false);
                    phantomPref.setSummary(disableKiller ? "Disabling Android phantom process killer…" : "Restoring default phantom process limit…");
                    StudioPhantomKillerManager.togglePhantomKiller(context, disableKiller, (success, disabledNow, summary) -> {
                        phantomPref.setEnabled(true);
                        phantomPref.setChecked(disabledNow);
                        phantomPref.setSummary(summary);
                        StudioPrefsManager.getSharedPreferences(context).edit()
                            .putBoolean(StudioPhantomKillerManager.KEY_DISABLE_PHANTOM_KILLER, disabledNow)
                            .apply();
                    });
                    return false;
                });
            }

            SwitchPreferenceCompat shizukuBridgePref = findPreference("studio_enable_shizuku_bridge");
            if (shizukuBridgePref != null) {
                shizukuBridgePref.setOnPreferenceChangeListener((preference, newValue) -> {
                    if ((Boolean) newValue) com.termux.app.custom.ShizukuAutoBootstrapper.ensureShizukuActiveOrLaunchApp(getActivity());
                    return true;
                });
            }

            Preference launchGuiPref = findPreference("studio_launch_x11_btn");
            if (launchGuiPref != null) {
                launchGuiPref.setOnPreferenceClickListener(p -> {
                    Activity activity = getActivity();
                    if (activity != null) {
                        launchNativeX11Menu(activity);
                    }
                    return true;
                });
            }
        }

        private void launchNativeX11Menu(@NonNull Activity activity) {
            final String[] items = new String[] {
                "Start XFCE4 Desktop (Native X11)",
                "Open Native X11 Display",
                "Native X11 Display Preferences"
            };
            StudioDialogs.show(activity, StudioDialogs.builder(activity)
                .setTitle("Built-In Native X11")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        com.termux.app.custom.StudioSuiteProvisioner.ensureAllScriptsAndHooks(activity);
                        StudioPrefsManager.sPendingNativeX11Launch = true;
                        activity.finish();
                    } else if (which == 1) {
                        com.termux.app.custom.StudioSuiteProvisioner.ensureAllScriptsAndHooks(activity);
                        Intent x11 = new Intent(activity, com.termux.x11.MainActivity.class);
                        x11.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        activity.startActivity(x11);
                    } else if (which == 2) {
                        Intent prefs = new Intent(activity, com.termux.x11.LoriePreferences.class);
                        activity.startActivity(prefs);
                    }
                })
                .setNegativeButton("Cancel", null));
        }

        private void updateOneTapAdminSummary(@NonNull Preference pref, @NonNull Context context) {
            boolean active = com.termux.app.custom.StudioAdminPrivilegeController.isAdminActive(context);
            pref.setSummary(active
                ? "Active · Tap to inspect or revoke Admin privileges inside Termux Studio"
                : "Inactive · Tap once to grant Device Admin authority (can be revoked in-app anytime)");
        }

        private void updateUsbOtgSummary(@NonNull Preference pref, @NonNull Context context) {
            com.termux.app.custom.StudioUsbOtgBridge bridge =
                com.termux.app.custom.StudioUsbOtgBridge.getInstance(context);
            com.termux.app.custom.StudioUsbOtgBridge.CollectionSummary sum = bridge.getQuickSummary();
            if (sum.usbCableConnected || sum.otgDeviceCount > 0) {
                pref.setSummary("CONNECTED · " + sum.role.badge
                    + (sum.otgDeviceCount > 0 ? " · OTG: " + sum.otgDeviceCount : "")
                    + (sum.activeSerialBridges > 0 ? " · Serial: " + sum.activeSerialBridges : ""));
            } else {
                pref.setSummary("NOT CONNECTED · Plug in USB cable or OTG device · SD/USB Formatter");
            }
        }

        private void updateWirelessAdbSummary(@NonNull Preference pref, @NonNull Context context) {
            boolean enabled = WirelessAdbEngine.isToggleEnabled(context);
            if (pref instanceof SwitchPreferenceCompat) {
                ((SwitchPreferenceCompat) pref).setChecked(enabled);
            }
            pref.setSummary(WirelessAdbEngine.getHumanStatus(context));
        }

        private void launchTerminalCommand(@NonNull Activity activity, @NonNull String exec, @NonNull String[] args) {
            Intent intent = new Intent(activity, TermuxService.class);
            intent.setAction(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_SERVICE_EXECUTE);
            intent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_ARGUMENTS, args);
            intent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_WORKDIR, TermuxConstants.TERMUX_HOME_DIR_PATH);
            activity.startService(intent);
            activity.startActivity(TermuxActivity.newInstance(activity));
            activity.finish();
        }

        private void updateSafSummary(@NonNull Preference preference, @NonNull Context context) {
            int count = StudioPrefsManager.getSafMounts(context).size();
            preference.setSummary(count == 0
                ? "Pick a folder to expose under ~/saf-mounts/ via saf-bridge"
                : count + (count == 1 ? " folder" : " folders") + " mounted under ~/saf-mounts/");
        }

        private void launchSafPicker() {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Android/data"));
            }
            try {
                mSafPickerLauncher.launch(intent);
            } catch (ActivityNotFoundException e) {
                Toast.makeText(requireContext(), "No folder picker is available on this device", Toast.LENGTH_LONG).show();
            }
        }

        private void onSafPickerResult(@NonNull ActivityResult result) {
            Activity activity = getActivity();
            Intent data = result.getData();
            if (activity == null || activity.isFinishing() || result.getResultCode() != Activity.RESULT_OK || data == null) return;
            Uri tree = data.getData();
            if (tree == null) return;

            try {
                activity.getContentResolver().takePersistableUriPermission(tree,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (SecurityException | IllegalArgumentException e) {
                Toast.makeText(activity, "Could not keep access to that folder: " + e.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            promptSafAlias(activity, tree, defaultSafAlias(activity, tree));
        }

        @NonNull
        private String defaultSafAlias(@NonNull Context context, @NonNull Uri tree) {
            String base = "mount";
            try {
                String docId = DocumentsContract.getTreeDocumentId(tree);
                int cut = Math.max(docId.lastIndexOf('/'), docId.lastIndexOf(':'));
                String leaf = docId.substring(cut + 1).toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
                if (!leaf.isEmpty()) base = leaf.length() > 24 ? leaf.substring(0, 24) : leaf;
            } catch (Exception ignored) {}
            if (!Character.isLetterOrDigit(base.charAt(0))) base = "m" + base;
            java.util.Map<String, String> existing = StudioPrefsManager.getSafMounts(context);
            String alias = base;
            for (int i = 2; existing.containsKey(alias); i++) alias = base + "_" + i;
            return alias;
        }

        private void promptSafAlias(@NonNull Activity activity, @NonNull Uri tree, @NonNull String suggestion) {
            EditText input = new EditText(activity);
            input.setSingleLine(true);
            input.setText(suggestion);
            input.setSelection(input.getText().length());
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            LinearLayout container = new LinearLayout(activity);
            container.setPadding(StudioThemeEngine.dpToPx(activity, 24), StudioThemeEngine.dpToPx(activity, 8),
                StudioThemeEngine.dpToPx(activity, 24), 0);
            container.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

            StudioDialogs.show(activity, StudioDialogs.builder(activity)
                .setTitle("Name this folder")
                .setMessage("It will appear as ~/saf-mounts/<name> (a-z, 0-9, _ and -).")
                .setView(container)
                .setPositiveButton("Mount", (dialog, which) -> {
                    String alias = input.getText().toString().trim();
                    if (!StudioPrefsManager.isValidSafAlias(alias)) {
                        Toast.makeText(activity, "Invalid name", Toast.LENGTH_SHORT).show();
                        promptSafAlias(activity, tree, alias);
                        return;
                    }
                    if (StudioPrefsManager.putSafMount(activity, alias, tree.toString())) {
                        Toast.makeText(activity, "Mounted as ~/saf-mounts/" + alias + " (use saf-bridge)", Toast.LENGTH_LONG).show();
                        Preference pref = findPreference("studio_saf_mount_picker");
                        if (pref != null) updateSafSummary(pref, activity);
                    } else {
                        Toast.makeText(activity, "Failed to save the mount", Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Cancel", null));
        }

        private void showSafMountsDialog() {
            Activity activity = getActivity();
            if (activity == null || activity.isFinishing()) return;

            java.util.Map<String, String> mounts = StudioPrefsManager.getSafMounts(activity);
            final String[] aliases = mounts.keySet().toArray(new String[0]);

            StudioDialogs.show(activity, StudioDialogs.builder(activity)
                .setTitle("Folder mounts (tap to remove)")
                .setItems(aliases, (dialog, which) -> confirmRemoveSafMount(activity, aliases[which]))
                .setPositiveButton("Add folder", (dialog, which) -> launchSafPicker())
                .setNegativeButton("Close", null));
        }

        private void confirmRemoveSafMount(@NonNull Activity activity, @NonNull String alias) {
            StudioDialogs.show(activity, StudioDialogs.builder(activity)
                .setTitle("Remove " + alias + "?")
                .setMessage("The folder is unmounted from ~/saf-mounts/. Its files are not deleted.")
                .setPositiveButton("Remove", (dialog, which) -> {
                    String uriString = StudioPrefsManager.getSafMounts(activity).get(alias);
                    StudioPrefsManager.removeSafMount(activity, alias);
                    if (uriString != null && !StudioPrefsManager.getSafMounts(activity).containsValue(uriString)) {
                        try {
                            activity.getContentResolver().releasePersistableUriPermission(Uri.parse(uriString),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                        } catch (Exception ignored) {}
                    }
                    Preference pref = findPreference("studio_saf_mount_picker");
                    if (pref != null) updateSafSummary(pref, activity);
                })
                .setNegativeButton("Cancel", null));
        }
    }

}
