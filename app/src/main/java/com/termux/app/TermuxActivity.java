package com.termux.app;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.net.Uri;
import android.content.res.Configuration;
import android.os.Bundle;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import android.os.IBinder;
import android.view.ContextMenu;
import android.view.ContextMenu.ContextMenuInfo;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RelativeLayout;
import android.widget.Toast;

import com.termux.R;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.app.custom.EnvironmentLoginDialog;
import com.termux.app.custom.NativeUpgradeController;
import com.termux.app.custom.WirelessAdbEngine;
import com.termux.app.custom.StudioBootstrapProvisioner;
import com.termux.app.custom.StudioFontHelper;
import com.termux.app.custom.StudioPhantomKillerManager;
import com.termux.app.custom.StudioPermissionWizard;
import com.termux.app.custom.StudioPrefsManager;
import com.termux.app.custom.StudioSuiteProvisioner;
import com.termux.app.custom.StudioThemeEngine;
import com.termux.app.custom.TerminalFactHelper;
import com.termux.app.api.file.FileReceiverActivity;
import com.termux.app.terminal.TermuxActivityRootView;
import com.termux.app.terminal.TermuxTerminalSessionActivityClient;
import com.termux.app.terminal.io.TermuxTerminalExtraKeys;
import com.termux.shared.activities.ReportActivity;
import com.termux.shared.activity.ActivityUtils;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.android.PermissionUtils;
import com.termux.shared.data.DataUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY;
import com.termux.app.activities.HelpActivity;
import com.termux.app.activities.SettingsActivity;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;
import com.termux.app.terminal.TermuxSessionsListViewController;
import com.termux.app.terminal.io.TerminalToolbarViewPager;
import com.termux.app.terminal.TermuxTerminalViewClient;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.interact.TextInputDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.theme.TermuxThemeUtils;
import com.termux.shared.theme.NightMode;
import com.termux.shared.view.ViewUtils;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.viewpager.widget.ViewPager;

import java.util.Arrays;

/**
 * A terminal emulator activity.
 * <p/>
 * See
 * <ul>
 * <li>http://www.mongrel-phones.com.au/default/how_to_make_a_local_service_and_bind_to_it_in_android</li>
 * <li>https://code.google.com/p/android/issues/detail?id=6426</li>
 * </ul>
 * about memory leaks.
 */
public final class TermuxActivity extends AppCompatActivity implements ServiceConnection {

    /**
     * The connection to the {@link TermuxService}. Requested in {@link #onCreate(Bundle)} with a call to
     * {@link #bindService(Intent, ServiceConnection, int)}, and obtained and stored in
     * {@link #onServiceConnected(ComponentName, IBinder)}.
     */
    TermuxService mTermuxService;

    /**
     * The {@link TerminalView} shown in  {@link TermuxActivity} that displays the terminal.
     */
    TerminalView mTerminalView;

    /**
     *  The {@link TerminalViewClient} interface implementation to allow for communication between
     *  {@link TerminalView} and {@link TermuxActivity}.
     */
    TermuxTerminalViewClient mTermuxTerminalViewClient;

    /**
     *  The {@link TerminalSessionClient} interface implementation to allow for communication between
     *  {@link TerminalSession} and {@link TermuxActivity}.
     */
    TermuxTerminalSessionActivityClient mTermuxTerminalSessionActivityClient;

    /**
     * Termux app shared preferences manager.
     */
    private TermuxAppSharedPreferences mPreferences;

    /**
     * Termux app SharedProperties loaded from termux.properties
     */
    private TermuxAppSharedProperties mProperties;

    /**
     * The root view of the {@link TermuxActivity}.
     */
    TermuxActivityRootView mTermuxActivityRootView;

    /**
     * The space at the bottom of {@link @mTermuxActivityRootView} of the {@link TermuxActivity}.
     */
    View mTermuxActivityBottomSpaceView;

    /**
     * The terminal extra keys view.
     */
    ExtraKeysView mExtraKeysView;

    /**
     * The native upgrades and telemetry controller.
     */
    private NativeUpgradeController mNativeUpgradeController;

    /**
     * Module 3: Toggleable Hint Mode controller (`hint` command).
     */
    private com.termux.app.custom.StudioHintModeController mHintModeController;

    public NativeUpgradeController getNativeUpgradeController() {
        return mNativeUpgradeController;
    }

    public com.termux.app.custom.StudioHintModeController getHintModeController() {
        return mHintModeController;
    }

    public void onGraphicsPayloadReceived(@NonNull com.termux.terminal.TerminalGraphicsPayload payload) {
        com.termux.app.custom.StudioGraphicsViewerDialog.showChoiceDialog(this, payload);
    }

    public void onHintModeCommand(@NonNull String argument) {
        if (mHintModeController != null) {
            mHintModeController.handleCommand(argument);
        }
    }

    /**
     * The client for the {@link #mExtraKeysView}.
     */
    TermuxTerminalExtraKeys mTermuxTerminalExtraKeys;

    /**
     * The termux sessions list controller.
     */
    TermuxSessionsListViewController mTermuxSessionListViewController;

    /**
     * The {@link TermuxActivity} broadcast receiver for various things like terminal style configuration changes.
     */
    private final BroadcastReceiver mTermuxActivityBroadcastReceiver = new TermuxActivityBroadcastReceiver();

    /**
     * The last toast shown, used cancel current toast before showing new in {@link #showToast(String, boolean)}.
     */
    Toast mLastToast;

    /**
     * If between onResume() and onStop(). Note that only one session is in the foreground of the terminal view at the
     * time, so if the session causing a change is not in the foreground it should probably be treated as background.
     */
    private boolean mIsVisible;

    /**
     * If onResume() was called after onCreate().
     */
    private boolean mIsOnResumeAfterOnCreate = false;

    /**
     * If activity was restarted like due to call to {@link #recreate()} after receiving
     * {@link TERMUX_ACTIVITY#ACTION_RELOAD_STYLE}, system dark night mode was changed or activity
     * was killed by android.
     */
    private boolean mIsActivityRecreated = false;

    /**
     * The {@link TermuxActivity} is in an invalid state and must not be run.
     */
    private boolean mIsInvalidState;

    private int mNavBarHeight;

    private float mTerminalToolbarDefaultHeight;

    private String mAppliedAccentPalette;
    private String mAppliedUiFont;
    private boolean mIsUnlocked = false;


    private static final int CONTEXT_MENU_SELECT_URL_ID = 0;
    private static final int CONTEXT_MENU_SHARE_TRANSCRIPT_ID = 1;
    private static final int CONTEXT_MENU_SHARE_SELECTED_TEXT = 10;
    private static final int CONTEXT_MENU_AUTOFILL_USERNAME = 11;
    private static final int CONTEXT_MENU_AUTOFILL_PASSWORD = 2;
    private static final int CONTEXT_MENU_RESET_TERMINAL_ID = 3;
    private static final int CONTEXT_MENU_KILL_PROCESS_ID = 4;
    private static final int CONTEXT_MENU_STYLING_ID = 5;
    private static final int CONTEXT_MENU_TOGGLE_KEEP_SCREEN_ON = 6;
    private static final int CONTEXT_MENU_HELP_ID = 7;
    private static final int CONTEXT_MENU_SETTINGS_ID = 8;
    private static final int CONTEXT_MENU_REPORT_ID = 9;

    private static final String ARG_TERMINAL_TOOLBAR_TEXT_INPUT = "terminal_toolbar_text_input";
    private static final String ARG_ACTIVITY_RECREATED = "activity_recreated";

    private static final String LOG_TAG = "TermuxActivity";

    @Override
    public void onCreate(Bundle savedInstanceState) {
        Logger.logDebug(LOG_TAG, "onCreate");
        mIsOnResumeAfterOnCreate = true;

        // Must run before super.onCreate() so every inflated view picks up the accent overlay.
        StudioThemeEngine.applyThemeOverlay(this);
        mAppliedAccentPalette = StudioPrefsManager.getAccentPalette(this);
        mAppliedUiFont = StudioPrefsManager.getUiFont(this);

        if (savedInstanceState != null)
            mIsActivityRecreated = savedInstanceState.getBoolean(ARG_ACTIVITY_RECREATED, false);

        StudioPhantomKillerManager.applyOnStartupAsync(this);
        StudioBootstrapProvisioner.ensureProvisionedAsync(this);

        // Delete ReportInfo serialized object files from cache older than 14 days
        ReportActivity.deleteReportInfoFilesOlderThanXDays(this, 14, false);

        // Load Termux app SharedProperties from disk
        mProperties = TermuxAppSharedProperties.getProperties();
        reloadProperties();

        setActivityTheme();

        super.onCreate(savedInstanceState);

        setContentView(R.layout.activity_termux);
        StudioThemeEngine.applySystemBars(this, StudioThemeEngine.CHARCOAL_BG);
        // Welcome HUD, fun fact, side drawer and unified split pill all live inside the DrawerLayout.
        StudioFontHelper.applyGlobalFont(this, getDrawer());

        // Load termux shared preferences
        // This will also fail if TermuxConstants.TERMUX_PACKAGE_NAME does not equal applicationId
        mPreferences = TermuxAppSharedPreferences.build(this, true);
        if (mPreferences == null) {
            // An AlertDialog should have shown to kill the app, so we don't continue running activity code
            mIsInvalidState = true;
            return;
        }

        setMargins();

        mTermuxActivityRootView = findViewById(R.id.activity_termux_root_view);
        mTermuxActivityRootView.setActivity(this);
        mTermuxActivityBottomSpaceView = findViewById(R.id.activity_termux_bottom_space_view);
        mTermuxActivityRootView.setOnApplyWindowInsetsListener(new TermuxActivityRootView.WindowInsetsListener());

        View content = findViewById(android.R.id.content);
        content.setOnApplyWindowInsetsListener((v, insets) -> {
            mNavBarHeight = insets.getSystemWindowInsetBottom();
            return insets;
        });

        if (mProperties.isUsingFullScreen()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        }

        setTermuxTerminalViewAndClients();

        mNativeUpgradeController = new NativeUpgradeController(this);
        mNativeUpgradeController.onCreate();
        mHintModeController = new com.termux.app.custom.StudioHintModeController(this);
        com.termux.app.custom.StudioDynamicShortcuts.syncDynamicShortcuts(this);
        com.termux.app.custom.StudioClipboardManager.getInstance(this).startMonitoring();
        com.termux.app.custom.StudioAiAppOptimizer.autoTuneLocalAiForDevice(this, false);
        com.termux.app.custom.StudioAiHealthMonitor.schedulePeriodicAudit(this);
        com.termux.app.custom.StudioAiHealthMonitor.scheduleStartupAuditIfDue(this);

        // Global boot loading overlay: show loading screen on cold boot, then drop into shell prompt once ready.
        if (!mIsActivityRecreated) {
            mNativeUpgradeController.showLoadingOverlay(com.termux.app.custom.StudioLoadingOverlay.REASON_BOOT);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                if (!isFinishing() && !isDestroyed() && mNativeUpgradeController != null) {
                    mNativeUpgradeController.hideLoadingOverlay(com.termux.app.custom.StudioLoadingOverlay.REASON_BOOT);
                }
            }, 3500L);
        }
        
        applyCursorColor();

        setTerminalToolbarView(savedInstanceState);

        setSettingsButtonView();

        setNewSessionButtonView();

        setToggleKeyboardView();

        registerForContextMenu(mTerminalView);

        FileReceiverActivity.updateFileReceiverActivityComponentsState(this);

        try {
            // Start the {@link TermuxService} and make it run regardless of who is bound to it
            Intent serviceIntent = new Intent(this, TermuxService.class);
            startService(serviceIntent);

            // Attempt to bind to the service, this will call the {@link #onServiceConnected(ComponentName, IBinder)}
            // callback if it succeeds.
            if (!bindService(serviceIntent, this, 0))
                throw new RuntimeException("bindService() failed");
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG,"TermuxActivity failed to start TermuxService", e);
            Logger.showToast(this,
                getString(e.getMessage() != null && e.getMessage().contains("app is in background") ?
                    R.string.error_termux_service_start_failed_bg : R.string.error_termux_service_start_failed_general),
                true);
            mIsInvalidState = true;
            return;
        }

        // Send the {@link TermuxConstants#BROADCAST_TERMUX_OPENED} broadcast to notify apps that Termux
        // app has been opened.
        TermuxUtils.sendTermuxOpenedBroadcast(this);
        checkTestDistroIntent(getIntent());
    }

    private boolean mCancelSentForUpgradeDrag = false;

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (mNativeUpgradeController != null && ev != null) {
            int action = ev.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                mCancelSentForUpgradeDrag = false;
            }
            if (mNativeUpgradeController.onActivityTouchEvent(ev)) {
                if (!mCancelSentForUpgradeDrag && action == android.view.MotionEvent.ACTION_MOVE) {
                    mCancelSentForUpgradeDrag = true;
                    android.view.MotionEvent cancel = android.view.MotionEvent.obtain(ev);
                    cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                }
                if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
                    mCancelSentForUpgradeDrag = false;
                }
                return true;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    public void hideTerminalStatusOverlay() {
        runOnUiThread(() -> {
            android.widget.TextView overlay = findViewById(R.id.terminal_env_status_overlay);
            if (overlay != null) overlay.setVisibility(View.GONE);
            if (mNativeUpgradeController != null) {
                mNativeUpgradeController.hideLoadingOverlay(com.termux.app.custom.StudioLoadingOverlay.REASON_PROOT);
                mNativeUpgradeController.hideLoadingOverlay(com.termux.app.custom.StudioLoadingOverlay.REASON_PROOT_SETUP);
            }
        });
    }

    public void onEnvironmentSelected(@NonNull String distroId) {
        android.util.Log.d("EnvironmentLoginDialog", "ENV_SELECTED: " + distroId);
        if ("native".equalsIgnoreCase(distroId) || "termux".equalsIgnoreCase(distroId)) {
            hideTerminalStatusOverlay();
            StudioPrefsManager.getSharedPreferences(this).edit().remove("active_distro_name").apply();
            if (mTermuxTerminalSessionActivityClient != null && mTermuxService != null) {
                com.termux.terminal.TerminalSession nativeSession = null;
                for (com.termux.shared.termux.shell.command.runner.terminal.TermuxSession ts : mTermuxService.getTermuxSessions()) {
                    com.termux.terminal.TerminalSession s = ts != null ? ts.getTerminalSession() : null;
                    if (s != null && s.isRunning()
                        && com.termux.app.custom.StudioEnvironmentBridge.detectActiveDistroForSession(s) == null) {
                        nativeSession = s;
                        break;
                    }
                }
                if (nativeSession != null) {
                    mTermuxTerminalSessionActivityClient.setCurrentSession(nativeSession);
                } else {
                    mTermuxTerminalSessionActivityClient.addNewSession(false, "TERMUX");
                }
            }
            if (mNativeUpgradeController != null) {
                mNativeUpgradeController.syncActiveDistroStateAsync();
                mNativeUpgradeController.refreshStatusIcons();
            }
            return;
        }
        EnvironmentLoginDialog.show(this, distroId, () -> {});
    }

    /**
     * Opens a single new terminal session registered with {@link TermuxService} that runs
     * {@code studio-distro-boot DISTRO USER login|create} and drops straight into the distro shell.
     * Keeps {@link com.termux.app.custom.StudioLoadingOverlay#REASON_PROOT} visible until the new
     * session renders its first prompt (with a 4s safety fallback).
     */
    public boolean startDistroSession(@NonNull String distro, @NonNull String user, boolean createUser) {
        if (mTermuxService == null || mTermuxTerminalSessionActivityClient == null) {
            hideTerminalStatusOverlay();
            showToast("Terminal service is not ready yet, please try again.", false);
            return false;
        }
        final String cleanDistro = distro.trim().toLowerCase(java.util.Locale.ROOT);
        String[] args = {
            com.termux.app.custom.DistroLaunchScript.getScriptFile().getAbsolutePath(),
            cleanDistro, user, createUser ? "create" : "login"
        };
        com.termux.shared.termux.shell.command.runner.terminal.TermuxSession termuxSession =
            mTermuxService.createTermuxSession(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash", args, null,
                TermuxConstants.TERMUX_HOME_DIR_PATH, false, cleanDistro.toUpperCase(java.util.Locale.ROOT));
        if (termuxSession == null) {
            hideTerminalStatusOverlay();
            showToast("Failed to start the " + distro + " session.", true);
            return false;
        }
        StudioPrefsManager.sLastDistroLaunchMs = android.os.SystemClock.elapsedRealtime();
        StudioPrefsManager.getSharedPreferences(this).edit().putString("active_distro_name", cleanDistro).apply();
        mTermuxTerminalSessionActivityClient.setCurrentSession(termuxSession.getTerminalSession());
        if (mNativeUpgradeController != null) {
            mNativeUpgradeController.setImmediateActiveDistro(cleanDistro);
            mNativeUpgradeController.refreshStatusIcons();
        }
        // Safety fallback so REASON_PROOT can never get stuck even if the shell starts silently.
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            if (mNativeUpgradeController != null) {
                mNativeUpgradeController.hideLoadingOverlay(com.termux.app.custom.StudioLoadingOverlay.REASON_PROOT);
                mNativeUpgradeController.syncActiveDistroStateAsync();
            }
        }, 4000L);
        return true;
    }

    public void onNewSessionClicked() {
        String distro = StudioPrefsManager.getSharedPreferences(this).getString("active_distro_name", null);
        if (distro == null || "native".equalsIgnoreCase(distro) || "termux".equalsIgnoreCase(distro)) {
            hideTerminalStatusOverlay();
            mTermuxTerminalSessionActivityClient.addNewSession(false, "TERMUX");
            return;
        }

        hideTerminalStatusOverlay();
        // Debounce rapid double taps so they don't spawn two distro sessions.
        long currentMs = android.os.SystemClock.elapsedRealtime();
        if (currentMs - StudioPrefsManager.sLastDistroLaunchMs < 1500L) return;
        StudioPrefsManager.sLastDistroLaunchMs = currentMs;

        final String distroId = distro.toLowerCase(java.util.Locale.ROOT);
        final String savedUser = StudioPrefsManager.getSharedPreferences(this).getString("studio_proot_user_" + distroId, null);
        if (savedUser != null && EnvironmentLoginDialog.isInstalled(distroId)) {
            EnvironmentLoginDialog.launchUserSessionDirect(this, distroId, savedUser);
        } else {
            EnvironmentLoginDialog.show(this, distroId, () -> {});
        }
    }

    private void checkTestDistroIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra(com.termux.app.custom.StudioMassSyncEngine.EXTRA_SHOW_SYNC_REPORT, false)) {
            intent.removeExtra(com.termux.app.custom.StudioMassSyncEngine.EXTRA_SHOW_SYNC_REPORT);
            com.termux.app.custom.StudioMassSyncEngine.showLatestAuditDialog(this);
        }
        if (com.termux.BuildConfig.DEBUG && intent != null && intent.hasExtra("test_select_distro")) {
            String testDistro = intent.getStringExtra("test_select_distro");
            intent.removeExtra("test_select_distro");
            if (testDistro != null && !testDistro.isEmpty()) {
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> onEnvironmentSelected(testDistro), 400);
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        checkTestDistroIntent(intent);
        handleStudioQuickActionIntent(intent);
    }

    private void handleStudioQuickActionIntent(@Nullable Intent intent) {
        if (intent == null || isFinishing() || isDestroyed()) return;
        String action = intent.getStringExtra(com.termux.app.custom.StudioQuickSettingsTiles.EXTRA_STUDIO_QUICK_ACTION);
        if (action == null || action.isEmpty()) return;
        intent.removeExtra(com.termux.app.custom.StudioQuickSettingsTiles.EXTRA_STUDIO_QUICK_ACTION);
        com.termux.app.custom.StudioDynamicShortcuts.reportQuickActionUsed(this, action);

        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            if (isFinishing() || isDestroyed()) return;
            switch (action) {
                case com.termux.app.custom.StudioQuickSettingsTiles.ACTION_LAUNCH_X11:
                    com.termux.app.custom.NativeX11Launcher.launchXfceDesktop(this);
                    break;
                case com.termux.app.custom.StudioQuickSettingsTiles.ACTION_OPEN_PRIVILEGE:
                    com.termux.app.custom.StudioNativeAuthority.showAuthorityDashboardDialog(this);
                    break;
                case com.termux.app.custom.StudioQuickSettingsTiles.ACTION_OPEN_TUNNELS:
                    com.termux.app.custom.StudioTunnelManager.showTunnelManagerDialog(this);
                    break;
                case com.termux.app.custom.StudioQuickSettingsTiles.ACTION_OPEN_CLIPBOARD:
                    com.termux.app.custom.StudioClipboardManager.showClipboardHistoryDialog(this, text -> {
                        TerminalSession current = getCurrentSession();
                        if (current != null) current.write(text);
                    });
                    break;
                case com.termux.app.custom.StudioQuickSettingsTiles.ACTION_OPEN_VAULT:
                    com.termux.app.custom.StudioVaultActivity.launch(this);
                    break;
                default:
                    break;
            }
        });
    }

    @Override
    public void onStart() {
        super.onStart();

        Logger.logDebug(LOG_TAG, "onStart");

        if (mIsInvalidState) return;

        mIsVisible = true;
        
        applyCursorColor();

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onStart();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onStart();

        if (mPreferences.isTerminalMarginAdjustmentEnabled())
            addTermuxActivityRootViewGlobalLayoutListener();

        registerTermuxActivityBroadcastReceiver();
    }

    @Override
    public void onResume() {
        super.onResume();

        Logger.logVerbose(LOG_TAG, "onResume");

        if (mIsInvalidState) return;

        // Recreate only when theme palette or UI font changed (which must apply before super.onCreate()).
        // All other preferences apply live below without tearing down active dialogs or sessions.
        if (!StudioPrefsManager.getAccentPalette(this).equals(mAppliedAccentPalette)
            || !StudioPrefsManager.getUiFont(this).equals(mAppliedUiFont)) {
            recreate();
            return;
        }

        StudioThemeEngine.tintDynamicViews(this);
        StudioThemeEngine.tintExtraKeysView(this, mExtraKeysView);
        StudioThemeEngine.syncTerminalThemeColors(this, mTermuxService != null ? mTermuxService.getTermuxSessions() : null, mTerminalView);
        StudioFontHelper.applyGlobalFont(this, getDrawer());
        StudioFontHelper.applyTerminalFont(this, mTerminalView);

        boolean incognito = StudioPrefsManager.getSharedPreferences(this).getBoolean("studio_incognito_hardened_mode", false);
        if (incognito) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }

        checkAppLock();

        if (mNativeUpgradeController != null)
            mNativeUpgradeController.onResume();

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onResume();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onResume();

        if (mTerminalView != null)
            mTerminalView.onScreenUpdated();

        // Service already bound (no recreate happened): honour a distro just selected in Settings.
        // On first launch / recreate this is handled in onServiceConnected() instead.
        StudioSuiteProvisioner.ensureAllScriptsAndHooksAsync(this);
        WirelessAdbEngine.autoConnectIfPossible(this);
        StudioThemeEngine.applySystemBars(this, StudioThemeEngine.CHARCOAL_BG);
        com.termux.app.custom.StudioNativeAuthority.refreshActiveDashboardIfOpen(this);
        if (StudioPermissionWizard.sWizardActive) {
            StudioPermissionWizard.onActivityResumed(this);
        }

        String pendingDistro = StudioPrefsManager.getSharedPreferences(this).getString("pending_env_login_distro", null);
        if (pendingDistro != null) {
            StudioPrefsManager.getSharedPreferences(this).edit().remove("pending_env_login_distro").apply();
            EnvironmentLoginDialog.show(this, pendingDistro, () -> {});
        }
        if (StudioPrefsManager.sPendingNativeX11Launch) {
            StudioPrefsManager.sPendingNativeX11Launch = false;
            com.termux.app.custom.NativeX11Launcher.launchXfceDesktop(this);
        }
        handleStudioQuickActionIntent(getIntent());
        if (mTermuxService != null)
            launchPendingDistroSession();

        // Check if a crash happened on last run of the app or if a plugin crashed and show a
        // notification with the crash details if it did
        TermuxCrashUtils.notifyAppCrashFromCrashLogFile(this, LOG_TAG);

        mIsOnResumeAfterOnCreate = false;
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mNativeUpgradeController != null) {
            mNativeUpgradeController.onConfigurationChanged(newConfig);
        }
        if (mTermuxActivityRootView != null) {
            androidx.core.view.ViewCompat.requestApplyInsets(mTermuxActivityRootView);
        }
        if (mTerminalView != null) {
            mTerminalView.post(() -> {
                if (mTerminalView != null) {
                    mTerminalView.updateSize();
                    mTerminalView.onScreenUpdated();
                }
            });
        }
    }

    @Override
    protected void onStop() {
        super.onStop();

        Logger.logDebug(LOG_TAG, "onStop");

        if (mIsInvalidState) return;

        mIsVisible = false;

        if (mNativeUpgradeController != null)
            mNativeUpgradeController.onStop();

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onStop();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onStop();

        removeTermuxActivityRootViewGlobalLayoutListener();

        unregisterTermuxActivityBroadcastReceiver();
        getDrawer().closeDrawers();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();

        Logger.logDebug(LOG_TAG, "onDestroy");

        if (mHintModeController != null) {
            mHintModeController.shutdown();
        }
        if (mNativeUpgradeController != null) {
            mNativeUpgradeController.onDestroy();
        }

        if (mIsInvalidState) return;

        if (mTermuxService != null) {
            // Do not leave service and session clients with references to activity.
            mTermuxService.unsetTermuxTerminalSessionClient();
            mTermuxService = null;
        }

        try {
            unbindService(this);
        } catch (Exception e) {
            // ignore.
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle savedInstanceState) {
        Logger.logVerbose(LOG_TAG, "onSaveInstanceState");

        super.onSaveInstanceState(savedInstanceState);
        saveTerminalToolbarTextInput(savedInstanceState);
        savedInstanceState.putBoolean(ARG_ACTIVITY_RECREATED, true);
    }





    /**
     * Part of the {@link ServiceConnection} interface. The service is bound with
     * {@link #bindService(Intent, ServiceConnection, int)} in {@link #onCreate(Bundle)} which will cause a call to this
     * callback method.
     */
    @Override
    public void onServiceConnected(ComponentName componentName, IBinder service) {
        Logger.logDebug(LOG_TAG, "onServiceConnected");

        mTermuxService = ((TermuxService.LocalBinder) service).service;

        setTermuxSessionsListView();

        final Intent intent = getIntent();
        setIntent(null);

        if (mTermuxService.isTermuxSessionsEmpty()) {
            // The first session created below already runs the default distro launcher, so a pending
            // request from Settings is satisfied by it.
            StudioPrefsManager.consumePendingDistroLaunch(this);
            if (mIsVisible) {
                TermuxInstaller.setupBootstrapIfNeeded(TermuxActivity.this, () -> {
                    if (mTermuxService == null) return; // Activity might have been destroyed.
                    try {
                        boolean launchFailsafe = false;
                        if (intent != null && intent.getExtras() != null) {
                            launchFailsafe = intent.getExtras().getBoolean(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false);
                        }
                        mTermuxTerminalSessionActivityClient.addNewSession(launchFailsafe, null);
                    } catch (WindowManager.BadTokenException e) {
                        // Activity finished - ignore.
                    }
                });
            } else {
                // The service connected while not in foreground - just bail out.
                finishActivityIfNotFinishing();
            }
        } else {
            // If termux was started from launcher "New session" shortcut and activity is recreated,
            // then the original intent will be re-delivered, resulting in a new session being re-added
            // each time.
            if (!mIsActivityRecreated && intent != null && Intent.ACTION_RUN.equals(intent.getAction())) {
                // Android 7.1 app shortcut from res/xml/shortcuts.xml.
                boolean isFailSafe = intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, false);
                mTermuxTerminalSessionActivityClient.addNewSession(isFailSafe, null);
            } else {
                TerminalSession session = mTermuxTerminalSessionActivityClient.getCurrentStoredSessionOrLast();
                mTermuxTerminalSessionActivityClient.setCurrentSession(session);
                if (mNativeUpgradeController != null) {
                    mNativeUpgradeController.hideLoadingOverlay(com.termux.app.custom.StudioLoadingOverlay.REASON_BOOT);
                }
                // Note: re-attaching to an existing session must NOT trigger the default distro
                // launcher, otherwise the login command would be typed into a running shell/program.
                // A distro freshly selected in Settings instead gets its own brand new session.
                launchPendingDistroSession();
            }
        }

        // Update the {@link TerminalSession} and {@link TerminalEmulator} clients.
        mTermuxService.setTermuxTerminalSessionClient(mTermuxTerminalSessionActivityClient);
    }

    private void applyCursorColor() {
        int accent = com.termux.app.custom.StudioThemeEngine.getActivePalette(this).primary;
        if (mTermuxService != null) {
            for (com.termux.shared.termux.shell.command.runner.terminal.TermuxSession ts : mTermuxService.getTermuxSessions()) {
                if (ts.getTerminalSession() != null && ts.getTerminalSession().getEmulator() != null) {
                    ts.getTerminalSession().getEmulator().mColors.mCurrentColors[com.termux.terminal.TextStyle.COLOR_INDEX_CURSOR] = accent;
                    ts.getTerminalSession().getEmulator().mColors.mCurrentColors[254] = accent;
                }
            }
        }
        if (mTerminalView != null && mTerminalView.mEmulator != null) {
            mTerminalView.mEmulator.mColors.mCurrentColors[com.termux.terminal.TextStyle.COLOR_INDEX_CURSOR] = accent;
            mTerminalView.mEmulator.mColors.mCurrentColors[254] = accent;
            mTerminalView.onScreenUpdated();
        }
    }

    /**
     * If a non-native environment was just selected in Settings, immediately open a new session and
     * switch to it. {@link NativeUpgradeController#onTerminalSessionCreated} then runs the smart
     * setup-and-launch script in it (no "Install now? [Y/n]" question).
     */
    private void launchPendingDistroSession() {
        if (mTermuxService == null || mTermuxTerminalSessionActivityClient == null) return;
        if (StudioPrefsManager.sPendingNativeX11Launch) {
            StudioPrefsManager.sPendingNativeX11Launch = false;
            com.termux.app.custom.NativeX11Launcher.launchXfceDesktop(this);
        }
        if (StudioPrefsManager.sPendingTerminalCommand != null) {
            String label = "Termux";
            mTermuxTerminalSessionActivityClient.addNewSession(false, label);
            StudioPrefsManager.sPendingTerminalCommand = null;
            return;
        }
        String distro = StudioPrefsManager.consumePendingDistroLaunch(this);
        if (distro != null && !"native".equals(distro) && !"termux".equals(distro)) {
            boolean isFinishingForEnv = StudioPrefsManager.getSharedPreferences(this).getBoolean("pending_env_launch_trigger", false);
            StudioPrefsManager.getSharedPreferences(this).edit().remove("pending_env_launch_trigger").apply();
            if (isFinishingForEnv) {
                onEnvironmentSelected(distro);
            }
        }
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        Logger.logDebug(LOG_TAG, "onServiceDisconnected");

        // Respect being stopped from the {@link TermuxService} notification action.
        finishActivityIfNotFinishing();
    }






    private void reloadProperties() {
        mProperties.loadTermuxPropertiesFromDisk();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onReloadProperties();
    }



    private void setActivityTheme() {
        // Update NightMode.APP_NIGHT_MODE
        TermuxThemeUtils.setAppNightMode(mProperties.getNightMode());

        // Set activity night mode. If NightMode.SYSTEM is set, then android will automatically
        // trigger recreation of activity when uiMode/dark mode configuration is changed so that
        // day or night theme takes affect.
        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);
    }

    private void setMargins() {
        RelativeLayout relativeLayout = findViewById(R.id.activity_termux_root_relative_layout);
        int marginHorizontal = mProperties.getTerminalMarginHorizontal();
        int marginVertical = mProperties.getTerminalMarginVertical();
        ViewUtils.setLayoutMarginsInDp(relativeLayout, marginHorizontal, marginVertical, marginHorizontal, marginVertical);
    }



    public void addTermuxActivityRootViewGlobalLayoutListener() {
        getTermuxActivityRootView().getViewTreeObserver().addOnGlobalLayoutListener(getTermuxActivityRootView());
    }

    public void removeTermuxActivityRootViewGlobalLayoutListener() {
        if (getTermuxActivityRootView() != null)
            getTermuxActivityRootView().getViewTreeObserver().removeOnGlobalLayoutListener(getTermuxActivityRootView());
    }



    private void setTermuxTerminalViewAndClients() {
        // Set termux terminal view and session clients
        mTermuxTerminalSessionActivityClient = new TermuxTerminalSessionActivityClient(this);
        mTermuxTerminalViewClient = new TermuxTerminalViewClient(this, mTermuxTerminalSessionActivityClient);

        // Set termux terminal view
        mTerminalView = findViewById(R.id.terminal_view);
        if (mTerminalView != null) {
            mTerminalView.setBackgroundColor(0xFF121417);
            setupTerminalViewInsets();
        }
        mTerminalView.setTerminalViewClient(mTermuxTerminalViewClient);

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onCreate();

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onCreate();
    }

    private void setupTerminalViewInsets() {
        int leftPx = StudioThemeEngine.dpToPx(this, 8);
        int topPx = StudioThemeEngine.dpToPx(this, 4);
        mTerminalView.setPadding(leftPx, topPx, leftPx, topPx);
        ViewCompat.setOnApplyWindowInsetsListener(mTerminalView, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            v.setPadding(Math.max(leftPx, sys.left), Math.max(topPx, sys.top), Math.max(leftPx, sys.right), Math.max(topPx, sys.bottom));
            mTerminalView.post(() -> mTerminalView.onScreenUpdated());
            return insets;
        });
        mTerminalView.getViewTreeObserver().addOnGlobalLayoutListener(() -> mTerminalView.onScreenUpdated());
    }

    private void setTermuxSessionsListView() {
        ListView termuxSessionsListView = findViewById(R.id.terminal_sessions_list);
        mTermuxSessionListViewController = new TermuxSessionsListViewController(this, mTermuxService.getTermuxSessions());
        termuxSessionsListView.setAdapter(mTermuxSessionListViewController);
        termuxSessionsListView.setOnItemClickListener(mTermuxSessionListViewController);
        termuxSessionsListView.setOnItemLongClickListener(mTermuxSessionListViewController);
    }



    private void setTerminalToolbarView(Bundle savedInstanceState) {
        mTermuxTerminalExtraKeys = new TermuxTerminalExtraKeys(this, mTerminalView,
            mTermuxTerminalViewClient, mTermuxTerminalSessionActivityClient);

        final ViewPager terminalToolbarViewPager = getTerminalToolbarViewPager();
        if (mPreferences.shouldShowTerminalToolbar()) terminalToolbarViewPager.setVisibility(View.VISIBLE);

        ViewGroup.LayoutParams layoutParams = terminalToolbarViewPager.getLayoutParams();
        mTerminalToolbarDefaultHeight = layoutParams.height;

        setTerminalToolbarHeight();

        String savedTextInput = null;
        if (savedInstanceState != null)
            savedTextInput = savedInstanceState.getString(ARG_TERMINAL_TOOLBAR_TEXT_INPUT);

        terminalToolbarViewPager.setAdapter(new TerminalToolbarViewPager.PageAdapter(this, savedTextInput));
        terminalToolbarViewPager.addOnPageChangeListener(new TerminalToolbarViewPager.OnPageChangeListener(this, terminalToolbarViewPager));
    }

    private void setTerminalToolbarHeight() {
        final ViewPager terminalToolbarViewPager = getTerminalToolbarViewPager();
        if (terminalToolbarViewPager == null) return;

        ViewGroup.LayoutParams layoutParams = terminalToolbarViewPager.getLayoutParams();
        layoutParams.height = Math.round(mTerminalToolbarDefaultHeight *
            (mTermuxTerminalExtraKeys.getExtraKeysInfo() == null ? 0 : mTermuxTerminalExtraKeys.getExtraKeysInfo().getMatrix().length) *
            mProperties.getTerminalToolbarHeightScaleFactor());
        terminalToolbarViewPager.setLayoutParams(layoutParams);
    }

    public void toggleTerminalToolbar() {
        final ViewPager terminalToolbarViewPager = getTerminalToolbarViewPager();
        if (terminalToolbarViewPager == null) return;

        final boolean showNow = mPreferences.toogleShowTerminalToolbar();
        Logger.showToast(this, (showNow ? getString(R.string.msg_enabling_terminal_toolbar) : getString(R.string.msg_disabling_terminal_toolbar)), true);
        terminalToolbarViewPager.setVisibility(showNow ? View.VISIBLE : View.GONE);
        if (showNow && isTerminalToolbarTextInputViewSelected()) {
            // Focus the text input view if just revealed.
            findViewById(R.id.terminal_toolbar_text_input).requestFocus();
        }
    }

    private void saveTerminalToolbarTextInput(Bundle savedInstanceState) {
        if (savedInstanceState == null) return;

        final EditText textInputView = findViewById(R.id.terminal_toolbar_text_input);
        if (textInputView != null) {
            String textInput = textInputView.getText().toString();
            if (!textInput.isEmpty()) savedInstanceState.putString(ARG_TERMINAL_TOOLBAR_TEXT_INPUT, textInput);
        }
    }



    private void setSettingsButtonView() {
        ImageButton quickCommandsButton = findViewById(R.id.drawer_quick_commands_info_button);
        if (quickCommandsButton != null) {
            quickCommandsButton.setOnClickListener(v -> {
                boolean haptics = StudioPrefsManager.getSharedPreferences(this).getBoolean("studio_visual_bell_and_haptics", true);
                if (haptics) v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                getDrawer().closeDrawers();
                com.termux.app.custom.StudioQuickCommandsDialog.show(this);
            });
        }

        ImageButton settingsButton = findViewById(R.id.settings_button);
        if (settingsButton != null) {
            settingsButton.setOnClickListener(v -> {
                boolean haptics = StudioPrefsManager.getSharedPreferences(this).getBoolean("studio_visual_bell_and_haptics", true);
                if (haptics) v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                ActivityUtils.startActivity(this, new Intent(this, SettingsActivity.class));
            });
        }
    }

    private void setNewSessionButtonView() {
        View newSessionButton = findViewById(R.id.btn_drawer_new_session);
        if (newSessionButton != null) {
            newSessionButton.setOnClickListener(v -> {
                boolean haptics = StudioPrefsManager.getSharedPreferences(this).getBoolean("studio_visual_bell_and_haptics", true);
                if (haptics) v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                onNewSessionClicked();
            });
            newSessionButton.setOnLongClickListener(v -> {
                boolean haptics = StudioPrefsManager.getSharedPreferences(this).getBoolean("studio_visual_bell_and_haptics", true);
                if (haptics) v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                TextInputDialogUtils.textInput(TermuxActivity.this, R.string.title_create_named_session, null,
                    R.string.action_create_named_session_confirm, text -> mTermuxTerminalSessionActivityClient.addNewSession(false, text),
                    R.string.action_new_session_failsafe, text -> mTermuxTerminalSessionActivityClient.addNewSession(true, text),
                    -1, null, null);
                return true;
            });
        }
    }

    private void setToggleKeyboardView() {
        View toggleKbBtn = findViewById(R.id.btn_drawer_toggle_keyboard);
        if (toggleKbBtn != null) {
            toggleKbBtn.setOnClickListener(v -> {
                boolean haptics = StudioPrefsManager.getSharedPreferences(this).getBoolean("studio_visual_bell_and_haptics", true);
                if (haptics) v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                mTermuxTerminalViewClient.onToggleSoftKeyboardRequest();
                getDrawer().closeDrawers();
            });

            toggleKbBtn.setOnLongClickListener(v -> {
                boolean haptics = StudioPrefsManager.getSharedPreferences(this).getBoolean("studio_visual_bell_and_haptics", true);
                if (haptics) v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
                toggleTerminalToolbar();
                return true;
            });
        }
    }

    @SuppressLint("NewApi")
    private void checkAppLock() {
        if (mIsUnlocked) return;
        if (!StudioPrefsManager.isAppLockEnabled(this) || !StudioPrefsManager.hasPinSet(this)) {
            mIsUnlocked = true;
            return;
        }
        
        applyLockScreenBlur();

        if (StudioPrefsManager.isAppLockUseBiometrics(this)) {
            final int authenticators = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
                ? androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG | androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
                : androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK | androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL;

            try {
                int canAuthenticate = androidx.biometric.BiometricManager.from(this).canAuthenticate(authenticators);
                if (canAuthenticate == androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS) {
                    androidx.biometric.BiometricPrompt.PromptInfo promptInfo = new androidx.biometric.BiometricPrompt.PromptInfo.Builder()
                        .setTitle("Unlock Termux")
                        .setSubtitle("Elevated session protection")
                        .setAllowedAuthenticators(authenticators)
                        .build();
        
                    androidx.biometric.BiometricPrompt prompt = new androidx.biometric.BiometricPrompt(this,
                        androidx.core.content.ContextCompat.getMainExecutor(this),
                        new androidx.biometric.BiometricPrompt.AuthenticationCallback() {
                            @Override
                            public void onAuthenticationSucceeded(@NonNull androidx.biometric.BiometricPrompt.AuthenticationResult result) {
                                unlockApp();
                            }
        
                            @Override
                            public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                                showUnlockDialog();
                            }
                            
                            @Override
                            public void onAuthenticationFailed() {
                                // wait for success or error
                            }
                        });
        
                    prompt.authenticate(promptInfo);
                    return;
                }
            } catch (Throwable ignored) {}
        }

        showUnlockDialog();
    }
    
    @SuppressLint("NewApi")
    private void applyLockScreenBlur() {
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            View root = findViewById(R.id.drawer_layout);
            if (root == null) root = getWindow().getDecorView();
            root.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(45f, 45f, android.graphics.Shader.TileMode.CLAMP));
        }
    }
    
    @SuppressLint("NewApi")
    private void unlockApp() {
        mIsUnlocked = true;
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            View root = findViewById(R.id.drawer_layout);
            if (root == null) root = getWindow().getDecorView();
            root.setRenderEffect(null);
        }
    }

    @SuppressLint("NewApi")
    private void showUnlockDialog() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(48, 24, 48, 24);

        EditText pinInput = new EditText(this);
        pinInput.setHint("Enter Terminal PIN");
        pinInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        container.addView(pinInput);

        MaterialAlertDialogBuilder builder = com.termux.app.custom.StudioDialogHelper.newThemedBuilder(this)
            .setTitle("Terminal Locked")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("Unlock", null);

        androidx.appcompat.app.AlertDialog dialog = builder.create();
        dialog.show();
        com.termux.app.custom.StudioDialogHelper.styleCreatedDialog(this, dialog);
        if (dialog.getWindow() != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
            dialog.getWindow().setBackgroundBlurRadius(50);
        }

        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String pin = pinInput.getText().toString().trim();
            if (StudioPrefsManager.verifyPin(this, pin)) {
                unlockApp();
                dialog.dismiss();
            } else {
                Toast.makeText(this, "Incorrect PIN", Toast.LENGTH_SHORT).show();
                pinInput.setText("");
            }
        });
    }





    @SuppressLint("RtlHardcoded")
    @Override
    public void onBackPressed() {
        if (mHintModeController != null && mHintModeController.isActive()) {
            mHintModeController.exit();
        } else if (mNativeUpgradeController != null && mNativeUpgradeController.isErrorLogPanelOpen()) {
            mNativeUpgradeController.hideErrorLogPanel();
        } else if (mNativeUpgradeController != null && mNativeUpgradeController.handleAiBackPress()) {
            return;
        } else if (getDrawer().isDrawerOpen(Gravity.LEFT)) {
            getDrawer().closeDrawers();
        } else {
            finishActivityIfNotFinishing();
            super.onBackPressed();
        }
    }

    public void finishActivityIfNotFinishing() {
        if (!TermuxActivity.this.isFinishing()) {
            try {
                android.content.SharedPreferences.Editor ed = StudioPrefsManager.getSharedPreferences(this)
                    .edit()
                    .putString("studio_default_distro_env", "native");
                if (mTermuxService == null || mTermuxService.getTermuxSessionsSize() == 0) {
                    ed.remove("active_distro_name");
                }
                ed.apply();
                StudioPrefsManager.sPendingTerminalCommand = null;
            } catch (Throwable ignored) {}
            finishAndRemoveTask();
        }
    }

    /** Show a toast and dismiss the last one if still visible. */
    public void showToast(String text, boolean longDuration) {
        if (text == null || text.isEmpty()) return;
        if (mLastToast != null) mLastToast.cancel();
        mLastToast = Toast.makeText(TermuxActivity.this, text, longDuration ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT);
        mLastToast.setGravity(Gravity.TOP, 0, 0);
        mLastToast.show();
    }



    @Override
    public void onCreateContextMenu(ContextMenu menu, View v, ContextMenuInfo menuInfo) {
        TerminalSession currentSession = getCurrentSession();
        if (currentSession == null) return;

        boolean autoFillEnabled = mTerminalView.isAutoFillEnabled();

        menu.add(Menu.NONE, CONTEXT_MENU_SELECT_URL_ID, Menu.NONE, R.string.action_select_url);
        menu.add(Menu.NONE, CONTEXT_MENU_SHARE_TRANSCRIPT_ID, Menu.NONE, R.string.action_share_transcript);
        if (!DataUtils.isNullOrEmpty(mTerminalView.getStoredSelectedText()))
            menu.add(Menu.NONE, CONTEXT_MENU_SHARE_SELECTED_TEXT, Menu.NONE, R.string.action_share_selected_text);
        if (autoFillEnabled)
            menu.add(Menu.NONE, CONTEXT_MENU_AUTOFILL_USERNAME, Menu.NONE, R.string.action_autofill_username);
        if (autoFillEnabled)
            menu.add(Menu.NONE, CONTEXT_MENU_AUTOFILL_PASSWORD, Menu.NONE, R.string.action_autofill_password);
        menu.add(Menu.NONE, CONTEXT_MENU_RESET_TERMINAL_ID, Menu.NONE, R.string.action_reset_terminal);
        menu.add(Menu.NONE, CONTEXT_MENU_KILL_PROCESS_ID, Menu.NONE, getResources().getString(R.string.action_kill_process, getCurrentSession().getPid())).setEnabled(currentSession.isRunning());
        menu.add(Menu.NONE, CONTEXT_MENU_STYLING_ID, Menu.NONE, R.string.action_style_terminal);
        menu.add(Menu.NONE, CONTEXT_MENU_TOGGLE_KEEP_SCREEN_ON, Menu.NONE, R.string.action_toggle_keep_screen_on).setCheckable(true).setChecked(mPreferences.shouldKeepScreenOn());
        menu.add(Menu.NONE, CONTEXT_MENU_HELP_ID, Menu.NONE, R.string.action_open_help);
        menu.add(Menu.NONE, CONTEXT_MENU_SETTINGS_ID, Menu.NONE, R.string.action_open_settings);
        menu.add(Menu.NONE, CONTEXT_MENU_REPORT_ID, Menu.NONE, R.string.action_report_issue);
    }

    /** Hook system menu to show themed context menu instead. */
    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        showThemedMoreContextMenu();
        return false;
    }

    /**
     * Displays a Charcoal / Material 3 / active-accent popup dialog replacing Android's legacy
     * platform {@code ContextMenuBuilder.showDialog} (which crashes on Samsung One UI due to
     * {@code sem_alert_dialog_material} CheckBox inflation under MaterialComponents).
     */
    public boolean showThemedMoreContextMenu() {
        final TerminalSession currentSession = getCurrentSession();
        if (currentSession == null || isFinishing() || isDestroyed()) return true;

        float d = getResources().getDisplayMetrics().density;
        com.termux.app.custom.StudioThemeEngine.Palette palette =
            com.termux.app.custom.StudioThemeEngine.getActivePalette(this);

        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setPadding((int) (18 * d), (int) (16 * d), (int) (18 * d), (int) (14 * d));

        android.graphics.drawable.GradientDrawable rootBg = new android.graphics.drawable.GradientDrawable();
        rootBg.setColor(0xFF161B22);
        rootBg.setCornerRadius(22f * d);
        rootBg.setStroke((int) (1.5f * d), palette.primary);
        root.setBackground(rootBg);

        android.widget.TextView header = new android.widget.TextView(this);
        header.setText("Terminal Actions");
        header.setTextSize(16.5f);
        header.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        header.setTextColor(palette.primary);
        header.setPadding((int) (4 * d), 0, (int) (4 * d), (int) (10 * d));
        root.addView(header);

        android.widget.LinearLayout listContainer = new android.widget.LinearLayout(this);
        listContainer.setOrientation(android.widget.LinearLayout.VERTICAL);

        final androidx.appcompat.app.AlertDialog[] dialogRef = new androidx.appcompat.app.AlertDialog[1];

        final java.util.List<android.util.Pair<String, Runnable>> actions = new java.util.ArrayList<>();
        actions.add(new android.util.Pair<>(getString(R.string.action_select_url),
            () -> mTermuxTerminalViewClient.showUrlSelection()));
        actions.add(new android.util.Pair<>(getString(R.string.action_share_transcript),
            () -> mTermuxTerminalViewClient.shareSessionTranscript()));
        if (!DataUtils.isNullOrEmpty(mTerminalView.getStoredSelectedText())) {
            actions.add(new android.util.Pair<>(getString(R.string.action_share_selected_text),
                () -> mTermuxTerminalViewClient.shareSelectedText()));
        }
        if (mTerminalView.isAutoFillEnabled()) {
            actions.add(new android.util.Pair<>(getString(R.string.action_autofill_username),
                () -> mTerminalView.requestAutoFillUsername()));
            actions.add(new android.util.Pair<>(getString(R.string.action_autofill_password),
                () -> mTerminalView.requestAutoFillPassword()));
        }
        boolean hintActive = mHintModeController != null && mHintModeController.isActive();
        actions.add(new android.util.Pair<>(hintActive ? "Hint Mode  ·  ON" : "Hint Mode  (Scan Links / IPs / Paths)",
            () -> { if (mHintModeController != null) mHintModeController.handleCommand("toggle"); }));
        actions.add(new android.util.Pair<>(getString(R.string.action_reset_terminal),
            () -> onResetTerminalSession(currentSession)));
        if (currentSession.isRunning()) {
            actions.add(new android.util.Pair<>(getResources().getString(R.string.action_kill_process, currentSession.getPid()),
                () -> showKillSessionDialog(currentSession)));
        }
        actions.add(new android.util.Pair<>(getString(R.string.action_style_terminal),
            this::showStylingDialog));
        boolean keepOn = mPreferences.shouldKeepScreenOn();
        actions.add(new android.util.Pair<>(getString(R.string.action_toggle_keep_screen_on) + (keepOn ? "  ✓" : ""),
            this::toggleKeepScreenOn));
        actions.add(new android.util.Pair<>(getString(R.string.action_open_help),
            () -> ActivityUtils.startActivity(this, new Intent(this, HelpActivity.class))));
        actions.add(new android.util.Pair<>(getString(R.string.action_open_settings),
            () -> ActivityUtils.startActivity(this, new Intent(this, SettingsActivity.class))));
        actions.add(new android.util.Pair<>(getString(R.string.action_report_issue),
            () -> mTermuxTerminalViewClient.reportIssueFromTranscript()));

        for (int i = 0; i < actions.size(); i++) {
            final android.util.Pair<String, Runnable> entry = actions.get(i);
            android.widget.TextView row = new android.widget.TextView(this);
            row.setText(entry.first);
            row.setTextSize(14f);
            row.setTextColor(0xFFECEFF1);
            row.setPadding((int) (14 * d), (int) (11 * d), (int) (14 * d), (int) (11 * d));

            android.graphics.drawable.GradientDrawable rowBg = new android.graphics.drawable.GradientDrawable();
            rowBg.setColor(0xFF1D232B);
            rowBg.setCornerRadius(12f * d);
            rowBg.setStroke((int) d, 0xFF28303A);
            row.setBackground(rowBg);

            android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = (int) (6 * d);
            row.setOnClickListener(v -> {
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                entry.second.run();
            });
            listContainer.addView(row, lp);
        }

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(listContainer);
        root.addView(scroll, new android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

        StudioFontHelper.applyGlobalFont(this, root);

        MaterialAlertDialogBuilder builder = com.termux.app.custom.StudioDialogHelper.newThemedBuilder(this);
        builder.setView(root);
        androidx.appcompat.app.AlertDialog dialog = builder.create();
        dialogRef[0] = dialog;
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        dialog.setOnDismissListener(dInterface -> {
            if (mTerminalView != null) {
                mTerminalView.onContextMenuClosed(null);
            }
        });
        dialog.show();
        return true;
    }

    @Override
    public boolean onContextItemSelected(MenuItem item) {
        TerminalSession session = getCurrentSession();

        switch (item.getItemId()) {
            case CONTEXT_MENU_SELECT_URL_ID:
                mTermuxTerminalViewClient.showUrlSelection();
                return true;
            case CONTEXT_MENU_SHARE_TRANSCRIPT_ID:
                mTermuxTerminalViewClient.shareSessionTranscript();
                return true;
            case CONTEXT_MENU_SHARE_SELECTED_TEXT:
                mTermuxTerminalViewClient.shareSelectedText();
                return true;
            case CONTEXT_MENU_AUTOFILL_USERNAME:
                mTerminalView.requestAutoFillUsername();
                return true;
            case CONTEXT_MENU_AUTOFILL_PASSWORD:
                mTerminalView.requestAutoFillPassword();
                return true;
            case CONTEXT_MENU_RESET_TERMINAL_ID:
                onResetTerminalSession(session);
                return true;
            case CONTEXT_MENU_KILL_PROCESS_ID:
                showKillSessionDialog(session);
                return true;
            case CONTEXT_MENU_STYLING_ID:
                showStylingDialog();
                return true;
            case CONTEXT_MENU_TOGGLE_KEEP_SCREEN_ON:
                toggleKeepScreenOn();
                return true;
            case CONTEXT_MENU_HELP_ID:
                ActivityUtils.startActivity(this, new Intent(this, HelpActivity.class));
                return true;
            case CONTEXT_MENU_SETTINGS_ID:
                ActivityUtils.startActivity(this, new Intent(this, SettingsActivity.class));
                return true;
            case CONTEXT_MENU_REPORT_ID:
                mTermuxTerminalViewClient.reportIssueFromTranscript();
                return true;
            default:
                return super.onContextItemSelected(item);
        }
    }

    @Override
    public void onContextMenuClosed(Menu menu) {
        super.onContextMenuClosed(menu);
        // onContextMenuClosed() is triggered twice if back button is pressed to dismiss instead of tap for some reason
        mTerminalView.onContextMenuClosed(menu);
    }

    private void showKillSessionDialog(TerminalSession session) {
        if (session == null) return;

        final MaterialAlertDialogBuilder b = com.termux.app.custom.StudioDialogHelper.newThemedBuilder(this);
        b.setIcon(android.R.drawable.ic_dialog_alert);
        b.setMessage(R.string.title_confirm_kill_process);
        b.setPositiveButton(android.R.string.yes, (dialog, id) -> {
            dialog.dismiss();
            session.finishIfRunning();
        });
        b.setNegativeButton(android.R.string.no, null);
        com.termux.app.custom.StudioDialogHelper.showThemedDialog(this, b);
    }

    private void onResetTerminalSession(TerminalSession session) {
        if (session != null) {
            session.reset();
            showToast(getResources().getString(R.string.msg_terminal_reset), true);

            if (mTermuxTerminalSessionActivityClient != null)
                mTermuxTerminalSessionActivityClient.onResetTerminalSession();
        }
    }

    private void showStylingDialog() {
        Intent stylingIntent = new Intent();
        stylingIntent.setClassName(TermuxConstants.TERMUX_STYLING_PACKAGE_NAME, TermuxConstants.TERMUX_STYLING_APP.TERMUX_STYLING_ACTIVITY_NAME);
        try {
            startActivity(stylingIntent);
        } catch (ActivityNotFoundException | IllegalArgumentException e) {
            com.termux.app.custom.StudioDialogHelper.showThemedDialog(this,
                com.termux.app.custom.StudioDialogHelper.newThemedBuilder(this)
                    .setMessage(getString(R.string.error_styling_not_installed))
                    .setPositiveButton(R.string.action_styling_install,
                        (dialog, which) -> ActivityUtils.startActivity(this, new Intent(Intent.ACTION_VIEW, Uri.parse(TermuxConstants.TERMUX_STYLING_FDROID_PACKAGE_URL))))
                    .setNegativeButton(android.R.string.cancel, null));
        }
    }
    private void toggleKeepScreenOn() {
        if (mTerminalView.getKeepScreenOn()) {
            mTerminalView.setKeepScreenOn(false);
            mPreferences.setKeepScreenOn(false);
        } else {
            mTerminalView.setKeepScreenOn(true);
            mPreferences.setKeepScreenOn(true);
        }
    }



    /**
     * For processes to access primary external storage (/sdcard, /storage/emulated/0, ~/storage/shared),
     * termux needs to be granted legacy WRITE_EXTERNAL_STORAGE or MANAGE_EXTERNAL_STORAGE permissions
     * if targeting targetSdkVersion 30 (android 11) and running on sdk 30 (android 11) and higher.
     */
    public void requestStoragePermission(boolean isPermissionCallback) {
        new Thread() {
            @Override
            public void run() {
                // Do not ask for permission again
                int requestCode = isPermissionCallback ? -1 : PermissionUtils.REQUEST_GRANT_STORAGE_PERMISSION;

                // If permission is granted, then also setup storage symlinks.
                if(PermissionUtils.checkAndRequestLegacyOrManageExternalStoragePermission(
                    TermuxActivity.this, requestCode, !isPermissionCallback)) {
                    if (isPermissionCallback)
                        Logger.logInfoAndShowToast(TermuxActivity.this, LOG_TAG,
                            getString(com.termux.shared.R.string.msg_storage_permission_granted_on_request));

                    TermuxInstaller.setupStorageSymlinks(TermuxActivity.this);
                } else {
                    if (isPermissionCallback)
                        Logger.logInfoAndShowToast(TermuxActivity.this, LOG_TAG,
                            getString(com.termux.shared.R.string.msg_storage_permission_not_granted_on_request));
                }
            }
        }.start();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Logger.logVerbose(LOG_TAG, "onActivityResult: requestCode: " + requestCode + ", resultCode: "  + resultCode + ", data: "  + IntentUtils.getIntentString(data));
        if (mNativeUpgradeController != null && mNativeUpgradeController.handleAiActivityResult(requestCode, resultCode, data)) {
            return;
        }
        if (requestCode == com.termux.app.custom.StudioAdminPrivilegeController.REQUEST_CODE_DEVICE_ADMIN) {
            com.termux.app.custom.StudioAdminPrivilegeController.broadcastAdminStateChanged(this);
            if (mNativeUpgradeController != null) {
                mNativeUpgradeController.refreshStatusIcons();
            }
            return;
        }
        if (requestCode == PermissionUtils.REQUEST_GRANT_STORAGE_PERMISSION) {
            requestStoragePermission(true);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        Logger.logVerbose(LOG_TAG, "onRequestPermissionsResult: requestCode: " + requestCode + ", permissions: "  + Arrays.toString(permissions) + ", grantResults: "  + Arrays.toString(grantResults));
        if (requestCode == PermissionUtils.REQUEST_GRANT_STORAGE_PERMISSION) {
            requestStoragePermission(true);
        } else if (requestCode == StudioPermissionWizard.REQUEST_CODE_QUICKSTART) {
            StudioPermissionWizard.onRuntimePermissionsResult(this, requestCode);
        }
    }



    public int getNavBarHeight() {
        return mNavBarHeight;
    }

    public TermuxActivityRootView getTermuxActivityRootView() {
        return mTermuxActivityRootView;
    }

    public View getTermuxActivityBottomSpaceView() {
        return mTermuxActivityBottomSpaceView;
    }

    public ExtraKeysView getExtraKeysView() {
        return mExtraKeysView;
    }

    public TermuxTerminalExtraKeys getTermuxTerminalExtraKeys() {
        return mTermuxTerminalExtraKeys;
    }

    public void setExtraKeysView(ExtraKeysView extraKeysView) {
        mExtraKeysView = extraKeysView;
        // Material 3 Charcoal & Teal key caps; applied before ExtraKeysView.reload() is called.
        NativeUpgradeController.applyExtraKeysStyle(this, mExtraKeysView);
    }

    public DrawerLayout getDrawer() {
        return (DrawerLayout) findViewById(R.id.drawer_layout);
    }


    public ViewPager getTerminalToolbarViewPager() {
        return (ViewPager) findViewById(R.id.terminal_toolbar_view_pager);
    }

    public float getTerminalToolbarDefaultHeight() {
        return mTerminalToolbarDefaultHeight;
    }

    public boolean isTerminalViewSelected() {
        return getTerminalToolbarViewPager().getCurrentItem() == 0;
    }

    public boolean isTerminalToolbarTextInputViewSelected() {
        return getTerminalToolbarViewPager().getCurrentItem() == 1;
    }


    public void termuxSessionListNotifyUpdated() {
        if (mTermuxSessionListViewController != null)
            mTermuxSessionListViewController.notifyDataSetChanged();
    }

    public boolean isVisible() {
        return mIsVisible;
    }

    public boolean isOnResumeAfterOnCreate() {
        return mIsOnResumeAfterOnCreate;
    }

    public boolean isActivityRecreated() {
        return mIsActivityRecreated;
    }



    public TermuxService getTermuxService() {
        return mTermuxService;
    }

    public TerminalView getTerminalView() {
        return mTerminalView;
    }

    public TermuxTerminalViewClient getTermuxTerminalViewClient() {
        return mTermuxTerminalViewClient;
    }

    public TermuxTerminalSessionActivityClient getTermuxTerminalSessionClient() {
        return mTermuxTerminalSessionActivityClient;
    }

    @Nullable
    public TerminalSession getCurrentSession() {
        if (mTerminalView != null)
            return mTerminalView.getCurrentSession();
        else
            return null;
    }

    public TermuxAppSharedPreferences getPreferences() {
        return mPreferences;
    }

    public TermuxAppSharedProperties getProperties() {
        return mProperties;
    }




    public static void updateTermuxActivityStyling(Context context, boolean recreateActivity) {
        // Make sure that terminal styling is always applied.
        Intent stylingIntent = new Intent(TERMUX_ACTIVITY.ACTION_RELOAD_STYLE);
        stylingIntent.setPackage(context.getPackageName());
        stylingIntent.putExtra(TERMUX_ACTIVITY.EXTRA_RECREATE_ACTIVITY, recreateActivity);
        context.sendBroadcast(stylingIntent);
    }

    private void registerTermuxActivityBroadcastReceiver() {
        IntentFilter intentFilter = new IntentFilter();
        intentFilter.addAction(TERMUX_ACTIVITY.ACTION_NOTIFY_APP_CRASH);
        intentFilter.addAction(TERMUX_ACTIVITY.ACTION_RELOAD_STYLE);
        intentFilter.addAction(TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS);
        intentFilter.addAction("com.termux.action.CHANGE_REPO");
        intentFilter.addAction(WirelessAdbEngine.ACTION_WIRELESS_ADB_STATE_CHANGED);

        androidx.core.content.ContextCompat.registerReceiver(
            this, mTermuxActivityBroadcastReceiver, intentFilter,
            androidx.core.content.ContextCompat.RECEIVER_EXPORTED);
    }

    private void unregisterTermuxActivityBroadcastReceiver() {
        try {
            unregisterReceiver(mTermuxActivityBroadcastReceiver);
        } catch (Throwable ignored) {}
    }

    private void fixTermuxActivityBroadcastReceiverIntent(Intent intent) {
        if (intent == null) return;

        String extraReloadStyle = intent.getStringExtra(TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE);
        if ("storage".equals(extraReloadStyle)) {
            intent.removeExtra(TERMUX_ACTIVITY.EXTRA_RELOAD_STYLE);
            intent.setAction(TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS);
        }
    }

    class TermuxActivityBroadcastReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;

            if (WirelessAdbEngine.ACTION_WIRELESS_ADB_STATE_CHANGED.equals(intent.getAction())) {
                if (mNativeUpgradeController != null) mNativeUpgradeController.refreshStatusIcons();
                return;
            }

            if (mIsVisible) {
                fixTermuxActivityBroadcastReceiverIntent(intent);

                switch (intent.getAction()) {
                    case "com.termux.action.CHANGE_REPO":
                        Logger.logDebug(LOG_TAG, "Received intent to open GUI repo changer");
                        com.termux.app.custom.StudioRepoChanger.show(TermuxActivity.this);
                        return;
                    case TERMUX_ACTIVITY.ACTION_NOTIFY_APP_CRASH:
                        Logger.logDebug(LOG_TAG, "Received intent to notify app crash");
                        TermuxCrashUtils.notifyAppCrashFromCrashLogFile(context, LOG_TAG);
                        return;
                    case TERMUX_ACTIVITY.ACTION_RELOAD_STYLE:
                        Logger.logDebug(LOG_TAG, "Received intent to reload styling");
                        reloadActivityStyling(intent.getBooleanExtra(TERMUX_ACTIVITY.EXTRA_RECREATE_ACTIVITY, true));
                        return;
                    case TERMUX_ACTIVITY.ACTION_REQUEST_PERMISSIONS:
                        Logger.logDebug(LOG_TAG, "Received intent to request storage permissions");
                        requestStoragePermission(false);
                        return;
                    default:
                }
            }
        }
    }

    private void reloadActivityStyling(boolean recreateActivity) {
        if (mProperties != null) {
            reloadProperties();

            if (mExtraKeysView != null) {
                mExtraKeysView.setButtonTextAllCaps(mProperties.shouldExtraKeysTextBeAllCaps());
                mExtraKeysView.reload(mTermuxTerminalExtraKeys.getExtraKeysInfo(), mTerminalToolbarDefaultHeight);
            }

            // Update NightMode.APP_NIGHT_MODE
            TermuxThemeUtils.setAppNightMode(mProperties.getNightMode());
        }

        setMargins();
        setTerminalToolbarHeight();

        FileReceiverActivity.updateFileReceiverActivityComponentsState(this);

        if (mTermuxTerminalSessionActivityClient != null)
            mTermuxTerminalSessionActivityClient.onReloadActivityStyling();

        if (mTermuxTerminalViewClient != null)
            mTermuxTerminalViewClient.onReloadActivityStyling();

        // To change the activity and drawer theme, activity needs to be recreated.
        // It will destroy the activity, including all stored variables and views, and onCreate()
        // will be called again. Extra keys input text, terminal sessions and transcripts will be preserved.
        if (recreateActivity) {
            Logger.logDebug(LOG_TAG, "Recreating activity");
            TermuxActivity.this.recreate();
        }
    }



    public static void startTermuxActivity(@NonNull final Context context) {
        ActivityUtils.startActivity(context, newInstance(context));
    }

    public static Intent newInstance(@NonNull final Context context) {
        Intent intent = new Intent(context, TermuxActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

}
