package com.termux.app.custom;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import rikka.shizuku.Shizuku;

/**
 * Orchestrates the Charcoal &amp; Teal customizations inside {@link TermuxActivity}:
 * <ul>
 *   <li>The borderless Welcome HUD and its live Wi-Fi / ADB / Shizuku / VPN status icons.</li>
 *   <li>Applying {@link CharcoalPreferences} on create, on resume and immediately on change via an
 *   {@link SharedPreferences.OnSharedPreferenceChangeListener} registered on the Termux-owned
 *   {@link SharedPreferences} instance.</li>
 *   <li>Biometric lock, Shizuku bridge, default proot-distro launcher and extra keys styling.</li>
 * </ul>
 */
public class NativeUpgradeController {

    private static final String LOG_TAG = "NativeUpgradeController";

    public static final int SHIZUKU_REQUEST_CODE = 8821;

    private static final long HUD_FADE_DURATION_MS = 180L;
    private static final float ICON_ALPHA_ACTIVE = 1.0f;
    private static final float ICON_ALPHA_INACTIVE = 0.75f;

    private final TermuxActivity mActivity;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    // HUD views
    private View mWelcomeHud;
    private View mStatusIconsRow;
    private ImageView mIconWifi;
    private ImageView mIconAdb;
    private ImageView mIconUsb;
    private ImageView mIconNfc;
    private ImageView mIconShizuku;
    private ImageView mIconVpn;
    private ImageView mIconServer;
    private ImageView mIconDistroUser;
    private View mErrorLogContainer;
    private ImageView mIconErrorLog;
    private View mIconErrorLogDot;
    private View mAiIconContainer;
    private ImageView mIconAi;
    private View mIconAiDot;
    private View mBlankAdminBtn;
    private View mBlankAdminPill;
    private final android.content.BroadcastReceiver mAdminStateReceiver = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, Intent intent) {
            refreshStatusIcons();
        }
    };
    private boolean mAdminReceiverRegistered = false;
    private StudioAiPanelController mAiPanelController;
    private StudioAiCopilotEngine mAiCopilotEngine;
    private StudioCodePreviewEngine mCodePreviewEngine;
    private final TerminalSession.InputObserver mStudioInputObserver = (session, data, offset, count) -> {
        if (mCodePreviewEngine != null) mCodePreviewEngine.onSessionInput(session, data, offset, count);
        if (mAiCopilotEngine != null) mAiCopilotEngine.onSessionInput(session, data, offset, count);
    };
    private final TerminalSession.OutputInterceptor mStudioOutputInterceptor = (session, data, length) -> {
        return mCodePreviewEngine != null && mCodePreviewEngine.onSessionOutput(session, data, length);
    };
    private StudioErrorLogPanel mErrorLogPanel;
    private StudioLoadingOverlay mLoadingOverlay;
    private FloatingServerPill mServerPill;
    private final RemoteServerManager.Listener mServerListener = this::onConnectedServersChanged;
    private final StudioErrorLogManager.Listener mErrorLogListener = this::refreshErrorLogIcon;
    private final StudioUsbOtgBridge.StateListener mUsbBridgeListener = () -> mMainHandler.post(this::refreshStatusIcons);
    private TextView mTvTerminalFact;

    // Cached preference state
    private String mHudMode = CharcoalPreferences.DEFAULT_WELCOME_HUD_MODE;
    @Nullable private Boolean mAppliedCharcoalTheme = null;
    @Nullable private android.os.PowerManager.WakeLock mTurboWakeLock;

    // Runtime state
    private boolean mHudAutoHidden = false;
    private boolean mBiometricAuthenticated = false;
    private boolean mShizukuPermissionRequested = false;

    // Top-edge swipe gesture tracking for summoning/dismissing the Welcome HUD & interactive AI sidebar / HUD
    private boolean mTrackingTopEdgeSwipe = false;
    private boolean mTrackingHudDismissSwipe = false;
    private boolean mTrackingHeaderBottomSwipe = false;
    private boolean mTrackingRightEdgeSwipe = false;
    private boolean mTrackingSidebarCloseSwipe = false;
    private boolean mDraggingAiSidebar = false;
    private boolean mTrackingAiHudSwipeUp = false;
    private boolean mDraggingAiHudDismiss = false;
    private float mSwipeStartX = 0f;
    private float mSwipeStartY = 0f;
    @Nullable private android.view.VelocityTracker mVelocityTracker = null;

    // Listeners (strong references: SharedPreferences only keeps weak references to listeners)
    private final SharedPreferences.OnSharedPreferenceChangeListener mPreferenceChangeListener =
        (sharedPreferences, key) -> onPreferenceChanged(key);
    private final Runnable mRefreshStatusIconsRunnable = this::refreshStatusIconsNow;

    // Proxy injector reachability & live PRoot distro detection (probed off the main thread).
    private volatile boolean mProxyReachable = false;
    @Nullable private volatile String mLiveActiveDistro = null;
    private final AtomicBoolean mProxyProbeRunning = new AtomicBoolean(false);
    private final AtomicBoolean mDistroProbeRunning = new AtomicBoolean(false);
    private final ExecutorService mProxyProbeExecutor = Executors.newSingleThreadExecutor();
    private static final int PROXY_PROBE_TIMEOUT_MS = 350;
    private static final long DISTRO_WATCH_INTERVAL_MS = 1500L;
    private final Runnable mDistroSyncRunnable = this::syncActiveDistroStateAsync;
    private final Runnable mPeriodicDistroWatchRunnable = new Runnable() {
        @Override
        public void run() {
            syncActiveDistroStateAsync();
            mMainHandler.postDelayed(this, DISTRO_WATCH_INTERVAL_MS);
        }
    };
    private ConnectivityManager.NetworkCallback mDefaultNetworkCallback;
    private ConnectivityManager.NetworkCallback mWifiNetworkCallback;
    private ContentObserver mAdbSettingsObserver;
    private Shizuku.OnRequestPermissionResultListener mShizukuPermissionListener;
    private Shizuku.OnBinderReceivedListener mShizukuBinderReceivedListener;
    private Shizuku.OnBinderDeadListener mShizukuBinderDeadListener;

    public NativeUpgradeController(@NonNull TermuxActivity activity) {
        this.mActivity = activity;
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Lifecycle                                                                                */
    /* ---------------------------------------------------------------------------------------- */

    /** Called from {@code TermuxActivity.onCreate()}, after the terminal view and clients are set. */
    public void onCreate() {
        // Ensure ~/.hushlogin and the built-in Protective Anonymising Proxy start off the UI thread.
        StudioProtectiveProxyServer.ensureRunningIfEnabledAsync(mActivity, this::refreshStatusIcons);

        initHudViews();
        initRemoteServers();
        initErrorLogAndLoading();
        mAiPanelController = new StudioAiPanelController(mActivity, () -> {
            if (mAiCopilotEngine != null && mAiPanelController != null && mAiPanelController.isOpen()) {
                mAiCopilotEngine.onAiPanelOpened();
            }
            refreshStatusIcons();
        });
        mAiPanelController.attach();
        mCodePreviewEngine = new StudioCodePreviewEngine(mActivity);
        mAiCopilotEngine = new StudioAiCopilotEngine(mActivity, mAiPanelController, this::refreshStatusIcons);
        mAiCopilotEngine.attach();
        TerminalSession.addInputObserver(mStudioInputObserver);
        TerminalSession.setOutputInterceptor(mStudioOutputInterceptor);
        registerPreferenceListener();
        registerNetworkCallbacks();
        registerAdbSettingsObserver();
        registerShizukuListeners();
        StudioUsbOtgBridge.getInstance(mActivity).addListener(mUsbBridgeListener);
        try {
            android.content.IntentFilter adminFilter =
                new android.content.IntentFilter(StudioAdminPrivilegeController.ACTION_ADMIN_STATE_CHANGED);
            androidx.core.content.ContextCompat.registerReceiver(
                mActivity, mAdminStateReceiver, adminFilter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
            mAdminReceiverRegistered = true;
        } catch (Throwable ignored) {}

        // The terminal colors were already loaded by TermuxTerminalSessionActivityClient.onCreate()
        // using the current preference value, so just record it.
        mAppliedCharcoalTheme = CharcoalPreferences.isCharcoalTerminalThemeEnabled(getSharedPreferences());

        checkBiometricLock();
        applyHudPreferences();
        applyTurboWakeLock();
        refreshStatusIcons();
        View rootForGesture = mActivity.findViewById(R.id.activity_termux_root_relative_layout);
        if (rootForGesture != null) {
            rootForGesture.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateRightEdgeGestureExclusion());
        }
    }

    /** Called from {@code TermuxActivity.onResume()}: re-apply every customization. */
    public void onResume() {
        StudioProtectiveProxyServer.ensureRunningIfEnabledAsync(mActivity, this::refreshStatusIcons);
        applyAllPreferences();
        applyTurboWakeLock();
        syncActiveDistroStateAsync();
        refreshStatusIcons();
        mMainHandler.removeCallbacks(mPeriodicDistroWatchRunnable);
        mMainHandler.postDelayed(mPeriodicDistroWatchRunnable, DISTRO_WATCH_INTERVAL_MS);

        if (mServerPill != null) mServerPill.applyTheme();
        if (mLoadingOverlay != null) mLoadingOverlay.applyTheme();
        if (mAiPanelController != null) mAiPanelController.onResume();
        if (mAiCopilotEngine != null) mAiCopilotEngine.refreshState();
        TerminalSession.addInputObserver(mStudioInputObserver);
        TerminalSession.setOutputInterceptor(mStudioOutputInterceptor);
        RemoteServerManager.getInstance(mActivity).startPolling();
        StudioErrorLogManager.getInstance(mActivity).startWatching();
        NativeSecretSafeMonitor.getInstance().attach(mActivity);
    }

    /** Called from {@code TermuxActivity.onStop()}: no need to poll the servers while invisible. */
    public void onStop() {
        mMainHandler.removeCallbacks(mPeriodicDistroWatchRunnable);
        mMainHandler.removeCallbacks(mDistroSyncRunnable);
        RemoteServerManager.getInstance(mActivity).stopPolling();
        StudioErrorLogManager.getInstance(mActivity).stopWatching();
        if (mAiPanelController != null) mAiPanelController.onStop();
    }

    /** Called from {@code TermuxActivity.onDestroy()}. */
    public void onDestroy() {
        mMainHandler.removeCallbacksAndMessages(null);
        unregisterPreferenceListener();
        unregisterNetworkCallbacks();
        unregisterAdbSettingsObserver();
        unregisterShizukuListeners();
        releaseTurboWakeLock();
        RemoteServerManager.getInstance(mActivity).stopPolling();
        RemoteServerManager.getInstance(mActivity).removeListener(mServerListener);
        StudioErrorLogManager.getInstance(mActivity).stopWatching();
        StudioErrorLogManager.getInstance(mActivity).removeListener(mErrorLogListener);
        StudioUsbOtgBridge.getInstance(mActivity).removeListener(mUsbBridgeListener);
        if (mAdminReceiverRegistered) {
            try { mActivity.unregisterReceiver(mAdminStateReceiver); } catch (Throwable ignored) {}
            mAdminReceiverRegistered = false;
        }
        NativeSecretSafeMonitor.getInstance().detach(mActivity);
        if (mErrorLogPanel != null) mErrorLogPanel.detach();
        if (mLoadingOverlay != null) mLoadingOverlay.destroy();
        if (mServerPill != null) mServerPill.detach();
        if (mAiPanelController != null) mAiPanelController.onDestroy();
        if (mAiCopilotEngine != null) mAiCopilotEngine.onDestroy();
        if (mCodePreviewEngine != null) mCodePreviewEngine.onDestroy();
        TerminalSession.removeInputObserver(mStudioInputObserver);
        TerminalSession.setOutputInterceptor(null);
        mProxyProbeExecutor.shutdownNow();
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Preferences                                                                              */
    /* ---------------------------------------------------------------------------------------- */

    @NonNull
    private SharedPreferences getSharedPreferences() {
        return StudioPrefsManager.getSharedPreferences(mActivity);
    }

    private void registerPreferenceListener() {
        getSharedPreferences().registerOnSharedPreferenceChangeListener(mPreferenceChangeListener);
    }

    private void unregisterPreferenceListener() {
        getSharedPreferences().unregisterOnSharedPreferenceChangeListener(mPreferenceChangeListener);
    }

    /** Invoked on the main thread whenever a value in the Termux preferences file changes. */
    private void onPreferenceChanged(@Nullable String key) {
        if (key == null) { // Preferences cleared (API 30+)
            applyAllPreferences();
            return;
        }

        switch (key) {
            case CharcoalPreferences.KEY_WELCOME_HUD_MODE:
            case CharcoalPreferences.KEY_SHOW_STATUS_ICONS:
                applyHudPreferences();
                refreshStatusIcons();
                break;
            case CharcoalPreferences.KEY_ENABLE_SHIZUKU_BRIDGE:
                mShizukuPermissionRequested = false;
                checkShizukuBridge();
                refreshStatusIcons();
                break;
            case CharcoalPreferences.KEY_CHARCOAL_TERMINAL_THEME:
                applyCharcoalTerminalThemeIfChanged();
                break;
            case StudioPrefsManager.KEY_STUDIO_TURBO_WAKELOCK:
                applyTurboWakeLock();
                break;
            case StudioPrefsManager.KEY_STUDIO_INFINITE_SCROLLBACK:
                if (mActivity.getTermuxTerminalSessionClient() != null) {
                    mActivity.getTermuxTerminalSessionClient().applyInfiniteScrollbackPreference();
                }
                break;
            case StudioPrefsManager.KEY_STUDIO_PROXY_TUNNEL_ENABLED:
            case StudioPrefsManager.KEY_STUDIO_PROXY_ENDPOINT:
                StudioProtectiveProxyServer.ensureRunningIfEnabledAsync(mActivity, this::refreshStatusIcons);
                refreshStatusIcons();
                break;
            case "active_distro_name":
                mLiveActiveDistro = getSharedPreferences().getString("active_distro_name", null);
                refreshStatusIcons();
                break;
            case StudioAiConfig.PREF_AI_FEATURES_ENABLED:
            case "studio_ai_copilot_enabled":
                // Keep AI chat panels, llama-server, and HUD AI icon intact; only refresh Copilot/predictions & dot
                if (mAiCopilotEngine != null) mAiCopilotEngine.refreshState();
                refreshStatusIcons();
                break;
            case CharcoalPreferences.KEY_DEFAULT_DISTRO_ENV:
                // Applied when the next session is created.
            case CharcoalPreferences.KEY_BIOMETRIC_LOCK_ELEVATED:
                // Enforced on the next app launch.
            default:
                break;
        }
    }

    private void applyAllPreferences() {
        applyHudPreferences();
        applyCharcoalTerminalThemeIfChanged();
        if (mActivity.getTermuxTerminalSessionClient() != null) {
            mActivity.getTermuxTerminalSessionClient().applyInfiniteScrollbackPreference();
        }
        checkShizukuBridge();
    }

    private void applyCharcoalTerminalThemeIfChanged() {
        boolean enabled = CharcoalPreferences.isCharcoalTerminalThemeEnabled(getSharedPreferences());
        if (mAppliedCharcoalTheme != null && mAppliedCharcoalTheme == enabled) return;
        mAppliedCharcoalTheme = enabled;

        if (mActivity.getTermuxTerminalSessionClient() != null)
            mActivity.getTermuxTerminalSessionClient().checkForFontAndColors();
        if (mActivity.getTerminalView() != null)
            mActivity.getTerminalView().invalidate();
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Welcome HUD                                                                              */
    /* ---------------------------------------------------------------------------------------- */

    private void initHudViews() {
        mWelcomeHud = mActivity.findViewById(R.id.welcome_hud_container);
        if (mWelcomeHud == null) return;

        mStatusIconsRow = mWelcomeHud.findViewById(R.id.layout_status_icons);
        mIconWifi = mWelcomeHud.findViewById(R.id.iv_status_wifi);
        mIconAdb = mWelcomeHud.findViewById(R.id.iv_status_adb);
        mIconUsb = mWelcomeHud.findViewById(R.id.iv_status_usb);
        mIconNfc = mWelcomeHud.findViewById(R.id.iv_status_nfc);
        mIconShizuku = mWelcomeHud.findViewById(R.id.iv_status_shizuku);
        mIconVpn = mWelcomeHud.findViewById(R.id.iv_status_vpn);
        mIconServer = mWelcomeHud.findViewById(R.id.icon_status_server);
        mIconDistroUser = mWelcomeHud.findViewById(R.id.icon_welcome_distro_user);
        mErrorLogContainer = mWelcomeHud.findViewById(R.id.icon_status_error_log_container);
        mIconErrorLog = mWelcomeHud.findViewById(R.id.icon_status_error_log);
        mIconErrorLogDot = mWelcomeHud.findViewById(R.id.icon_status_error_log_dot);
        mAiIconContainer = mWelcomeHud.findViewById(R.id.icon_status_ai_container);
        mIconAi = mWelcomeHud.findViewById(R.id.icon_status_ai);
        mIconAiDot = mWelcomeHud.findViewById(R.id.icon_status_ai_dot);
        mBlankAdminBtn = mWelcomeHud.findViewById(R.id.btn_hud_blank_admin);
        mBlankAdminPill = mWelcomeHud.findViewById(R.id.view_hud_blank_admin_pill);
        mTvTerminalFact = mWelcomeHud.findViewById(R.id.tv_terminal_fact);
        TextView welcomeTitle = mWelcomeHud.findViewById(R.id.tv_welcome_title);
        if (welcomeTitle != null) {
            welcomeTitle.setTextColor(0xFFFFFFFF);
        }

        if (mIconWifi != null) {
            mIconWifi.setOnClickListener(v -> onWifiIconClicked());
            mIconWifi.setOnLongClickListener(v -> {
                mActivity.startActivity(new android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS));
                return true;
            });
        }
        if (mIconAdb != null) {
            mIconAdb.setOnClickListener(v -> onAdbIconClicked());
            mIconAdb.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                WirelessAdbEngine.openWirelessDebuggingSettings(mActivity);
                refreshAdbStatusIcon();
                return true;
            });
        }
        if (mIconUsb != null) {
            mIconUsb.setOnClickListener(v -> onUsbIconClicked());
        }
        if (mIconNfc != null) {
            mIconNfc.setOnClickListener(v -> onNfcIconClicked());
        }
        if (mIconShizuku != null) mIconShizuku.setOnClickListener(v -> onShizukuIconClicked());
        if (mIconVpn != null) {
            mIconVpn.setOnClickListener(v -> onVpnIconClicked());
            mIconVpn.setOnLongClickListener(v -> {
                boolean enabled = !StudioPrefsManager.isProxyTunnelEnabled(mActivity);
                StudioPrefsManager.getSharedPreferences(mActivity).edit()
                    .putBoolean(StudioPrefsManager.KEY_STUDIO_PROXY_TUNNEL_ENABLED, enabled).apply();
                StudioProtectiveProxyServer.ensureRunningIfEnabledAsync(mActivity, this::refreshStatusIcons);
                mActivity.showToast("Protective Anonymising Proxy " + (enabled ? "enabled" : "disabled"), false);
                refreshStatusIcons();
                return true;
            });
        }
        if (mIconServer != null) mIconServer.setOnClickListener(v -> RemoteServerSheet.show(mActivity, false));
        if (mIconDistroUser != null) {
            mIconDistroUser.setOnClickListener(v -> onDistroIconClicked());
            mIconDistroUser.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                NativeX11Launcher.launchXfceDesktop(mActivity);
                return true;
            });
        }
        View aiTapTarget = mAiIconContainer != null ? mAiIconContainer : mIconAi;
        if (aiTapTarget != null) {
            aiTapTarget.setOnClickListener(v -> {
                if (mAiPanelController != null) {
                    mAiPanelController.toggleSidebar();
                    if (mAiPanelController.isOpen() && mAiCopilotEngine != null) {
                        mAiCopilotEngine.onAiPanelOpened();
                    }
                }
            });
            aiTapTarget.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                if (mAiPanelController != null) mAiPanelController.openSettingsDialog();
                return true;
            });
        }
        if (mErrorLogContainer != null) {
            // Single click opens/closes the live Error Log interface
            mErrorLogContainer.setOnClickListener(v -> {
                if (mErrorLogPanel != null) {
                    if (mErrorLogPanel.isOpen()) mErrorLogPanel.hide();
                    else mErrorLogPanel.show();
                }
            });
            // Press and hold turns error log recording OFF / ON
            mErrorLogContainer.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                boolean nowOn = StudioErrorLogManager.getInstance(mActivity).toggleEnabled();
                mActivity.showToast(nowOn ? "Error log recording on" : "Error log recording off", true);
                refreshErrorLogIcon();
                return true;
            });
        }
        if (mBlankAdminBtn != null) {
            mBlankAdminBtn.setOnClickListener(v ->
                StudioAdminPrivilegeController.onBlankAdminButtonClicked(mActivity, this::refreshStatusIcons));
            mBlankAdminBtn.setOnLongClickListener(v -> {
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                StudioAdminPrivilegeController.showAdminControlDialog(mActivity, this::refreshStatusIcons);
                return true;
            });
        }
        View repoRefreshBtn = mWelcomeHud.findViewById(R.id.hud_repo_refresh_btn);
        if (repoRefreshBtn != null) {
            repoRefreshBtn.setOnClickListener(v -> {
                Intent intent = new Intent("com.termux.action.CHANGE_REPO");
                intent.setPackage(mActivity.getPackageName());
                mActivity.sendBroadcast(intent);
            });
        }

        if (mTvTerminalFact != null) {
            mTvTerminalFact.setOnClickListener(v -> refreshTerminalFact());
        }
        refreshTerminalFact();
    }

    public void refreshTerminalFact() {
        if (mTvTerminalFact != null) {
            mTvTerminalFact.setText(TerminalFactHelper.getRandomFactSpannable(mActivity, () -> {
                if (mTvTerminalFact != null && !mActivity.isFinishing() && !mActivity.isDestroyed()) {
                    mTvTerminalFact.setText(TerminalFactHelper.getRandomFactSpannable(mActivity));
                }
            }));
        }
    }

    /** Apply {@link CharcoalPreferences#KEY_WELCOME_HUD_MODE} and {@link CharcoalPreferences#KEY_SHOW_STATUS_ICONS}. */
    private void applyHudPreferences() {
        if (mWelcomeHud == null) return;

        SharedPreferences sp = getSharedPreferences();
        mHudMode = CharcoalPreferences.getWelcomeHudMode(sp);

        if (mStatusIconsRow != null)
            mStatusIconsRow.setVisibility(CharcoalPreferences.shouldShowStatusIcons(sp) ? View.VISIBLE : View.GONE);

        switch (mHudMode) {
            case CharcoalPreferences.HUD_MODE_HIDDEN:
                hideHudImmediately();
                break;
            case CharcoalPreferences.HUD_MODE_PINNED:
                mHudAutoHidden = false;
                showHud();
                break;
            case CharcoalPreferences.HUD_MODE_AUTOHIDE:
            default:
                if (mHudAutoHidden) hideHudImmediately();
                else showHud();
                break;
        }
    }

    private void showHud() {
        mWelcomeHud.animate().cancel();
        mWelcomeHud.setTranslationY(0f);
        mWelcomeHud.setAlpha(1f);
        mWelcomeHud.setVisibility(View.VISIBLE);
    }

    private void hideHudImmediately() {
        mWelcomeHud.animate().cancel();
        mWelcomeHud.setVisibility(View.GONE);
        mWelcomeHud.setTranslationY(0f);
        mWelcomeHud.setAlpha(1f);
    }

    private void fadeOutHud() {
        mWelcomeHud.animate().cancel();
        mWelcomeHud.animate()
            .alpha(0f)
            .setDuration(HUD_FADE_DURATION_MS)
            .withEndAction(() -> {
                mWelcomeHud.setVisibility(View.GONE);
                mWelcomeHud.setTranslationY(0f);
                mWelcomeHud.setAlpha(1f);
            })
            .start();
    }

    /** Summons the Welcome header smoothly when the user swipes down from the top edge of the screen. */
    public void summonHudFromTopEdge() {
        if (mWelcomeHud == null || mWelcomeHud.getVisibility() == View.VISIBLE) return;
        mHudAutoHidden = false;
        refreshTerminalFact();
        refreshStatusIcons();
        mWelcomeHud.animate().cancel();
        mWelcomeHud.setAlpha(0f);
        mWelcomeHud.setTranslationY(-StudioThemeEngine.dpToPx(mActivity, 28));
        mWelcomeHud.setVisibility(View.VISIBLE);
        mWelcomeHud.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(200L)
            .start();
    }

    /** Dismisses the Welcome header smoothly when the user swipes up on it. */
    public void dismissHudBySwipe() {
        if (mWelcomeHud == null || mWelcomeHud.getVisibility() != View.VISIBLE) return;
        mHudAutoHidden = true;
        mWelcomeHud.animate().cancel();
        mWelcomeHud.animate()
            .alpha(0f)
            .translationY(-StudioThemeEngine.dpToPx(mActivity, 24))
            .setDuration(170L)
            .withEndAction(() -> {
                mWelcomeHud.setVisibility(View.GONE);
                mWelcomeHud.setTranslationY(0f);
                mWelcomeHud.setAlpha(1f);
            })
            .start();
    }

    /**
     * Handles top-edge downward swipe to summon the header by default, and upward swipe on the
     * visible header to dismiss it, interactively drag the side-by-side AI sidebar like a drawer,
     * and swipe up to dismiss the Transparent AI HUD drop-down.
     *
     * @return {@code true} while actively consuming an interactive AI sidebar or HUD dismiss drag.
     */
    public boolean onActivityTouchEvent(@NonNull android.view.MotionEvent ev) {
        if (mWelcomeHud == null || isLoadingOverlayShowing() || isErrorLogPanelOpen()) return false;
        if (mActivity.getDrawer() != null && mActivity.getDrawer().isDrawerOpen(android.view.Gravity.LEFT)) return false;

        int action = ev.getActionMasked();
        float x = ev.getRawX();
        float y = ev.getRawY();
        int touchSlop = android.view.ViewConfiguration.get(mActivity).getScaledTouchSlop();

        boolean aiActivated = StudioAiConfig.isAiUiAvailable(mActivity);

        if (action == android.view.MotionEvent.ACTION_DOWN) {
            mTrackingTopEdgeSwipe = false;
            mTrackingHudDismissSwipe = false;
            mTrackingHeaderBottomSwipe = false;
            mTrackingRightEdgeSwipe = false;
            mTrackingSidebarCloseSwipe = false;
            mDraggingAiSidebar = false;
            mTrackingAiHudSwipeUp = false;
            mDraggingAiHudDismiss = false;
            mSwipeStartX = x;
            mSwipeStartY = y;

            if (mVelocityTracker != null) {
                mVelocityTracker.recycle();
            }
            mVelocityTracker = android.view.VelocityTracker.obtain();
            mVelocityTracker.addMovement(ev);

            // Track swipe-up dismissal on the Transparent AI HUD drop-down
            if (aiActivated && mAiPanelController != null && mAiPanelController.isHudOpen()
                && mAiPanelController.canHudSwipeUpDismiss(x, y)) {
                mTrackingAiHudSwipeUp = true;
            }

            int screenW = mActivity.getResources().getDisplayMetrics().widthPixels;
            int rightEdgeSlopPx = StudioThemeEngine.dpToPx(mActivity, 120);
            boolean aboveToolbar = true;
            View toolbar = mActivity.findViewById(R.id.terminal_toolbar_container);
            if (toolbar != null && toolbar.getVisibility() == View.VISIBLE && toolbar.getHeight() > 0) {
                int[] tbLoc = new int[2];
                toolbar.getLocationOnScreen(tbLoc);
                if (y >= tbLoc[1]) aboveToolbar = false;
            }
            if (aiActivated && aboveToolbar && mAiPanelController != null) {
                StudioAiPanelController.Mode aiMode = mAiPanelController.getMode();
                if (!mAiPanelController.isOpen() && x >= screenW - rightEdgeSlopPx) {
                    mTrackingRightEdgeSwipe = true;
                } else if ((aiMode == StudioAiPanelController.Mode.SIDEBAR
                    || aiMode == StudioAiPanelController.Mode.FULLVIEW)
                    && mAiPanelController.isPointInsideSidebar(x, y)) {
                    mTrackingSidebarCloseSwipe = true;
                }
            }

            View root = mActivity.findViewById(R.id.activity_termux_root_relative_layout);
            if (root != null && !mTrackingAiHudSwipeUp) {
                int[] loc = new int[2];
                root.getLocationOnScreen(loc);
                float relY = y - loc[1];
                int topEdgeSlopPx = StudioThemeEngine.dpToPx(mActivity, 84);

                if (mWelcomeHud.getVisibility() != View.VISIBLE) {
                    if (relY >= -StudioThemeEngine.dpToPx(mActivity, 12) && relY <= topEdgeSlopPx) {
                        mTrackingTopEdgeSwipe = true;
                    }
                } else {
                    int[] hudLoc = new int[2];
                    mWelcomeHud.getLocationOnScreen(hudLoc);
                    float hudTop = hudLoc[1];
                    float hudBottom = hudLoc[1] + mWelcomeHud.getHeight();
                    if (y >= hudTop && y <= hudBottom) {
                        mTrackingHudDismissSwipe = true;
                    }
                    // Swipe down from the bottom strip of the header drops down the Transparent AI HUD (when activated)
                    if (aiActivated) {
                        int bottomBandUp = StudioThemeEngine.dpToPx(mActivity, 44);
                        int bottomBandDown = StudioThemeEngine.dpToPx(mActivity, 28);
                        if (y >= hudBottom - bottomBandUp && y <= hudBottom + bottomBandDown) {
                            mTrackingHeaderBottomSwipe = true;
                        }
                    }
                }
            }
            return false;
        } else if (action == android.view.MotionEvent.ACTION_MOVE) {
            if (mVelocityTracker != null) {
                mVelocityTracker.addMovement(ev);
            }
            float dx = x - mSwipeStartX;
            float dy = y - mSwipeStartY;
            int triggerPx = StudioThemeEngine.dpToPx(mActivity, 32);

            // Active interactive AI sidebar drag (tracks finger live just like DrawerLayout)
            if (mDraggingAiSidebar && mAiPanelController != null) {
                mAiPanelController.updateInteractiveSidebarDrag(dx);
                return true;
            }
            // Active interactive Transparent AI HUD swipe-up dismiss
            if (mDraggingAiHudDismiss && mAiPanelController != null) {
                mAiPanelController.updateInteractiveHudDismiss(dy);
                return true;
            }

            // Engage interactive AI sidebar open drag from right inner zone
            if (mTrackingRightEdgeSwipe && dx <= -touchSlop && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                mTrackingRightEdgeSwipe = false;
                mTrackingTopEdgeSwipe = false;
                mTrackingHudDismissSwipe = false;
                mTrackingHeaderBottomSwipe = false;
                mDraggingAiSidebar = true;
                mSwipeStartX = x;
                if (mAiPanelController != null) {
                    mAiPanelController.beginInteractiveSidebarDrag();
                    mAiPanelController.updateInteractiveSidebarDrag(0f);
                }
                return true;
            }

            // Engage interactive AI panel resize/close drag:
            // - From SIDEBAR (half screen): drag left to expand to full screen, or drag right to close
            // - From FULLVIEW (full screen): drag right to shrink to half screen or close
            if (mTrackingSidebarCloseSwipe && mAiPanelController != null
                && Math.abs(dx) >= touchSlop && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                StudioAiPanelController.Mode aiMode = mAiPanelController.getMode();
                boolean canDrag = (aiMode == StudioAiPanelController.Mode.SIDEBAR)
                    || (aiMode == StudioAiPanelController.Mode.FULLVIEW && dx > 0f);
                if (canDrag) {
                    mTrackingSidebarCloseSwipe = false;
                    mTrackingTopEdgeSwipe = false;
                    mTrackingHudDismissSwipe = false;
                    mTrackingHeaderBottomSwipe = false;
                    mDraggingAiSidebar = true;
                    mSwipeStartX = x;
                    mAiPanelController.beginInteractiveSidebarDrag();
                    mAiPanelController.updateInteractiveSidebarDrag(0f);
                    return true;
                }
            }

            // Engage interactive Transparent AI HUD swipe-up dismiss
            if (mTrackingAiHudSwipeUp && dy <= -touchSlop && Math.abs(dy) > Math.abs(dx) * 1.15f) {
                mTrackingAiHudSwipeUp = false;
                mDraggingAiHudDismiss = true;
                mSwipeStartY = y;
                if (mAiPanelController != null) {
                    mAiPanelController.updateInteractiveHudDismiss(0f);
                }
                return true;
            }

            if (mTrackingTopEdgeSwipe && dy >= triggerPx && dy > Math.abs(dx) * 1.2f) {
                mTrackingTopEdgeSwipe = false;
                summonHudFromTopEdge();
            } else if (mTrackingHeaderBottomSwipe && dy >= triggerPx && dy > Math.abs(dx) * 1.2f) {
                mTrackingHeaderBottomSwipe = false;
                mTrackingHudDismissSwipe = false;
                if (mAiPanelController != null) mAiPanelController.openTransparentHudDropDown();
            } else if (mTrackingHudDismissSwipe && dy <= -triggerPx && Math.abs(dy) > Math.abs(dx) * 1.2f) {
                mTrackingHudDismissSwipe = false;
                mTrackingHeaderBottomSwipe = false;
                dismissHudBySwipe();
            }
            return false;
        } else if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) {
            boolean wasDraggingSidebar = mDraggingAiSidebar;
            boolean wasDraggingHud = mDraggingAiHudDismiss;
            float vx = 0f;
            float vy = 0f;
            if (mVelocityTracker != null) {
                mVelocityTracker.addMovement(ev);
                mVelocityTracker.computeCurrentVelocity(1000);
                vx = mVelocityTracker.getXVelocity();
                vy = mVelocityTracker.getYVelocity();
                mVelocityTracker.recycle();
                mVelocityTracker = null;
            }

            mTrackingTopEdgeSwipe = false;
            mTrackingHudDismissSwipe = false;
            mTrackingHeaderBottomSwipe = false;
            mTrackingRightEdgeSwipe = false;
            mTrackingSidebarCloseSwipe = false;
            mDraggingAiSidebar = false;
            mTrackingAiHudSwipeUp = false;
            mDraggingAiHudDismiss = false;

            if (wasDraggingSidebar && mAiPanelController != null) {
                mAiPanelController.finishInteractiveSidebarDrag(vx);
                return true;
            }
            if (wasDraggingHud && mAiPanelController != null) {
                mAiPanelController.finishInteractiveHudDismiss(y - mSwipeStartY, vy);
                return true;
            }
            return false;
        }
        return false;
    }

    /** Called by TermuxTerminalViewClient on key / code point input. */
    public void onTerminalInputStarted() {
        maybeAutoHideHud();
    }

    /** Called by TermuxTerminalSessionActivityClient when the current session's screen changes. */
    public void onTerminalOutput(@Nullable TerminalSession session) {
        if (session != null) {
            StudioErrorLogManager.getInstance(mActivity).inspectSessionOutput(session);
            NativeSecretSafeMonitor.getInstance().onTerminalOutput(session);
            if (mAiCopilotEngine != null) mAiCopilotEngine.onTerminalOutput(session);
            // Dismiss boot / proot global loading overlay as soon as the active session renders visible shell output.
            // Never dismiss REASON_PROOT while background distro installation (REASON_PROOT_SETUP) is still running.
            if (mLoadingOverlay != null && session == mActivity.getCurrentSession()
                && (mLoadingOverlay.hasReason(StudioLoadingOverlay.REASON_BOOT)
                || (mLoadingOverlay.hasReason(StudioLoadingOverlay.REASON_PROOT)
                    && !mLoadingOverlay.hasReason(StudioLoadingOverlay.REASON_PROOT_SETUP)))) {
                TerminalEmulator em = session.getEmulator();
                if (em != null && em.getScreen() != null) {
                    String text = em.getScreen().getTranscriptTextWithoutJoinedLines();
                    if (text != null && !text.trim().isEmpty()) {
                        mLoadingOverlay.hide(StudioLoadingOverlay.REASON_BOOT);
                        if (!mLoadingOverlay.hasReason(StudioLoadingOverlay.REASON_PROOT_SETUP)) {
                            mLoadingOverlay.hide(StudioLoadingOverlay.REASON_PROOT);
                        }
                    }
                }
            }
        }
        if (session == mActivity.getCurrentSession()) {
            scheduleDistroSyncDebounced(350L);
        }
        if (mHudAutoHidden || mWelcomeHud == null || mWelcomeHud.getVisibility() != View.VISIBLE) return;
        if (!CharcoalPreferences.HUD_MODE_AUTOHIDE.equals(mHudMode)) return;
        if (session == null) return;

        TerminalEmulator emulator = session.getEmulator();
        // Output has scrolled once lines move into the transcript (scrollback) buffer.
        if (emulator != null && emulator.getScreen().getActiveTranscriptRows() > 0)
            maybeAutoHideHud();
    }

    public void onShellPromptReady(@NonNull TerminalSession session) {
        if (mAiCopilotEngine != null) mAiCopilotEngine.onShellPromptReady(session);
        if (session == mActivity.getCurrentSession()) syncActiveDistroStateAsync();
    }

    public void onShellCommandStarted(@NonNull TerminalSession session) {
        if (mCodePreviewEngine != null) mCodePreviewEngine.onShellCommandStarted(session);
        if (mAiCopilotEngine != null) mAiCopilotEngine.onShellCommandStarted(session);
        if (session == mActivity.getCurrentSession()) scheduleDistroSyncDebounced(250L);
    }

    public void onShellCommandFinished(@NonNull TerminalSession session, int exitCode) {
        if (mCodePreviewEngine != null) mCodePreviewEngine.onShellCommandFinished(session);
        if (mAiCopilotEngine != null) mAiCopilotEngine.onShellCommandFinished(session, exitCode);
        if (session == mActivity.getCurrentSession()) syncActiveDistroStateAsync();
    }

    public void onCurrentSessionChanged(@Nullable TerminalSession session) {
        syncActiveDistroStateAsync();
    }

    public void setImmediateActiveDistro(@Nullable String distro) {
        mLiveActiveDistro = distro;
        refreshStatusIcons();
    }

    private void scheduleDistroSyncDebounced(long delayMs) {
        mMainHandler.removeCallbacks(mDistroSyncRunnable);
        mMainHandler.postDelayed(mDistroSyncRunnable, delayMs);
    }

    /**
     * Inspects the foreground {@link TerminalSession}'s live {@code /proc} process tree off the UI
     * thread so {@code mIconDistroUser} always lights up whenever Debian, Ubuntu, or Alpine is active
     * (whether entered via HUD, Settings, boot script, tab switch, or manual {@code proot-distro login})
     * and turns off immediately upon exiting back to Native Termux.
     */
    public void syncActiveDistroStateAsync() {
        if (EnvironmentLoginDialog.isSetupInProgress()) {
            String pending = getSharedPreferences().getString("active_distro_name", null);
            if (isSupportedDistroId(pending)) {
                mLiveActiveDistro = pending;
                refreshStatusIcons();
            }
            return;
        }
        if (!mDistroProbeRunning.compareAndSet(false, true)) return;
        final TerminalSession session = mActivity.getCurrentSession();
        try {
            mProxyProbeExecutor.execute(() -> {
                String detected = null;
                try {
                    detected = StudioEnvironmentBridge.detectActiveDistroForSession(session);
                    // Within 2.5s of a fresh distro session launch, keep the newly requested distro lit while bash forks proot.
                    if (detected == null && session != null && session.isRunning()
                        && (android.os.SystemClock.elapsedRealtime() - StudioPrefsManager.sLastDistroLaunchMs) < 2500L) {
                        String sessionName = session.mSessionName != null
                            ? session.mSessionName.trim().toLowerCase(java.util.Locale.ROOT) : "";
                        if (isSupportedDistroId(sessionName)) {
                            detected = sessionName;
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    mDistroProbeRunning.set(false);
                }

                String prev = mLiveActiveDistro;
                String stored = getSharedPreferences().getString("active_distro_name", null);
                mLiveActiveDistro = detected;
                if (!java.util.Objects.equals(detected, stored)) {
                    SharedPreferences.Editor ed = getSharedPreferences().edit();
                    if (detected != null) ed.putString("active_distro_name", detected);
                    else ed.remove("active_distro_name");
                    ed.apply();
                }
                if (!java.util.Objects.equals(detected, prev) || !java.util.Objects.equals(detected, stored)) {
                    refreshStatusIcons();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            mDistroProbeRunning.set(false);
        }
    }

    private static boolean isSupportedDistroId(@Nullable String id) {
        return "debian".equalsIgnoreCase(id) || "ubuntu".equalsIgnoreCase(id) || "alpine".equalsIgnoreCase(id);
    }

    /** Accepts active inline ghost text (Tab / Right Arrow at EOL). Returns true if consumed. */
    public boolean acceptGhostSuggestion() {
        return mAiCopilotEngine != null && mAiCopilotEngine.acceptGhostSuggestion();
    }

    public boolean hasActiveGhostSuggestion() {
        return mAiCopilotEngine != null && mAiCopilotEngine.hasActiveGhostSuggestion();
    }

    private void maybeAutoHideHud() {
        if (mHudAutoHidden || mWelcomeHud == null) return;
        if (!CharcoalPreferences.HUD_MODE_AUTOHIDE.equals(mHudMode)) return;

        mHudAutoHidden = true;
        if (mWelcomeHud.getVisibility() == View.VISIBLE)
            fadeOutHud();
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Status icons                                                                             */
    /* ---------------------------------------------------------------------------------------- */

    /** Coalesce refresh requests (which may arrive from binder / connectivity threads) onto the main thread. */
    public void refreshStatusIcons() {
        mMainHandler.removeCallbacks(mRefreshStatusIconsRunnable);
        mMainHandler.post(mRefreshStatusIconsRunnable);
    }

    private void refreshStatusIconsNow() {
        if (mWelcomeHud == null) return;
        tintStatusIcon(mIconWifi, SystemTelemetryHelper.isWifiActive(mActivity));
        refreshAdbStatusIcon();
        tintStatusIcon(mIconShizuku, SystemTelemetryHelper.isShizukuActive());
        tintStatusIcon(mIconVpn, isTunnelActive());
        tintStatusIcon(mIconServer, !RemoteServerManager.getInstance(mActivity).getConnected().isEmpty());
        String activeDistro = mLiveActiveDistro != null
            ? mLiveActiveDistro
            : StudioPrefsManager.getSharedPreferences(mActivity).getString("active_distro_name", null);
        boolean distroActive = isSupportedDistroId(activeDistro);
        tintStatusIcon(mIconDistroUser, distroActive);
        boolean aiActivated = StudioAiConfig.isAiUiAvailable(mActivity);
        View aiVisTarget = mAiIconContainer != null ? mAiIconContainer : mIconAi;
        if (aiVisTarget != null) {
            aiVisTarget.setVisibility(aiActivated ? View.VISIBLE : View.GONE);
        }
        if (mIconAi != null && aiActivated) {
            // Light up the AI icon in the active accent color as soon as the AI module is activated!
            tintStatusIcon(mIconAi, true);
        }
        if (mIconAiDot != null) {
            boolean showDot = aiActivated && mAiCopilotEngine != null && mAiCopilotEngine.hasPendingNotification();
            if (showDot) {
                android.graphics.drawable.GradientDrawable dotBg = new android.graphics.drawable.GradientDrawable();
                dotBg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                dotBg.setColor(0xFFFFB74D); // Warm glowing notification dot next to the AI icon
                mIconAiDot.setBackground(dotBg);
                mIconAiDot.setVisibility(View.VISIBLE);
            } else {
                mIconAiDot.setVisibility(View.GONE);
            }
        }
        if (!aiActivated && mAiPanelController != null && mAiPanelController.isOpen()) {
            mAiPanelController.setMode(StudioAiPanelController.Mode.CLOSED);
        }
        refreshBlankAdminPill();
        StudioUsbOtgBridge.CollectionSummary usbSummary = StudioUsbOtgBridge.getInstance(mActivity).getQuickSummary();
        boolean usbActive = usbSummary.role != StudioUsbOtgBridge.ConnectionRole.IDLE_STANDALONE
            || usbSummary.otgDeviceCount > 0 || usbSummary.activeSerialBridges > 0;
        tintStatusIcon(mIconUsb, usbActive);
        boolean nfcActive = StudioNfcHardwareEngine.getInstance(mActivity).isNfcEnabled();
        tintStatusIcon(mIconNfc, nfcActive);
        updateRightEdgeGestureExclusion();
        refreshErrorLogIcon();
    }

    private void refreshBlankAdminPill() {
        if (mBlankAdminPill == null) return;
        boolean adminActive = StudioAdminPrivilegeController.isAdminActive(mActivity);
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        bg.setCornerRadius(StudioThemeEngine.dpToPx(mActivity, 999));
        if (adminActive) {
            bg.setColor(palette.primary);
            bg.setStroke(StudioThemeEngine.dpToPx(mActivity, 1), 0xFFFFFFFF);
            mBlankAdminPill.setAlpha(1.0f);
        } else {
            bg.setColor(0xFF1F242B);
            bg.setStroke(StudioThemeEngine.dpToPx(mActivity, 1.2f), 0xFF7B8594);
            mBlankAdminPill.setAlpha(0.90f);
        }
        mBlankAdminPill.setBackground(bg);
    }

    /**
     * Reserves a 200dp vertical strip along the right edge from Android's system Back gesture
     * (API 29+) while the AI Suite Plugin is installed, so swiping in from the right-hand side
     * opens the AI Chat UI cleanly instead of triggering system Back.
     */
    private void updateRightEdgeGestureExclusion() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return;
        View root = mActivity.findViewById(R.id.activity_termux_root_relative_layout);
        if (root == null) return;
        int w = root.getWidth();
        int h = root.getHeight();
        if (w <= 0 || h <= 0) return;

        if (!StudioAiConfig.isAiUiAvailable(mActivity)) {
            root.setSystemGestureExclusionRects(java.util.Collections.emptyList());
            return;
        }
        int edgeWidth = StudioThemeEngine.dpToPx(mActivity, 64);
        int maxBandHeight = StudioThemeEngine.dpToPx(mActivity, 200);
        int centerY = h / 2;
        int top = Math.max(0, centerY - maxBandHeight / 2);
        int bottom = Math.min(h, top + maxBandHeight);
        android.graphics.Rect rightStrip = new android.graphics.Rect(Math.max(0, w - edgeWidth), top, w, bottom);
        root.setSystemGestureExclusionRects(java.util.Collections.singletonList(rightStrip));
    }

    private void refreshAdbStatusIcon() {
        if (mIconAdb == null) return;
        WirelessAdbEngine.State wirelessState = WirelessAdbEngine.getState();
        boolean toggleEnabled = WirelessAdbEngine.isToggleEnabled(mActivity);
        boolean isWirelessConnected = wirelessState == WirelessAdbEngine.State.CONNECTED;
        boolean isWirelessBusy = toggleEnabled && (wirelessState == WirelessAdbEngine.State.SCANNING_BEACONS
            || wirelessState == WirelessAdbEngine.State.PAIRING_CODE_NEEDED
            || wirelessState == WirelessAdbEngine.State.PAIRING
            || wirelessState == WirelessAdbEngine.State.CONNECTING);
        boolean isWirelessError = toggleEnabled && wirelessState == WirelessAdbEngine.State.ERROR;
        boolean isWired = false;
        try {
            android.content.IntentFilter filter = new android.content.IntentFilter("android.hardware.usb.action.USB_STATE");
            android.content.Intent usbState = mActivity.registerReceiver(null, filter);
            int enabled = android.provider.Settings.Global.getInt(mActivity.getContentResolver(), android.provider.Settings.Global.ADB_ENABLED, 0);
            if (usbState != null && (usbState.getBooleanExtra("connected", false) || usbState.getBooleanExtra("adb", false)) && enabled == 1) {
                isWired = true;
            }
        } catch (Throwable ignored) {}
        boolean hasOtg = StudioUsbOtgBridge.getInstance(mActivity).hasActiveOtgOrBridgeActivity();
        int whiteColor = android.graphics.Color.parseColor("#FFFFFF");
        int inactiveColor = android.graphics.Color.parseColor("#888888");
        if ((isWired || hasOtg) && isWirelessConnected) {
            mIconAdb.setImageResource(R.drawable.ic_status_adb);
            androidx.core.widget.ImageViewCompat.setImageTintList(mIconAdb, android.content.res.ColorStateList.valueOf(whiteColor));
            mIconAdb.setAlpha(1.0f);
        } else if (isWired || hasOtg) {
            mIconAdb.setImageResource(R.drawable.ic_adb_usb);
            androidx.core.widget.ImageViewCompat.setImageTintList(mIconAdb, android.content.res.ColorStateList.valueOf(whiteColor));
            mIconAdb.setAlpha(1.0f);
        } else if (isWirelessConnected) {
            mIconAdb.setImageResource(R.drawable.ic_adb_wifi);
            androidx.core.widget.ImageViewCompat.setImageTintList(mIconAdb, android.content.res.ColorStateList.valueOf(whiteColor));
            mIconAdb.setAlpha(1.0f);
        } else if (isWirelessBusy) {
            mIconAdb.setImageResource(R.drawable.ic_adb_wifi);
            androidx.core.widget.ImageViewCompat.setImageTintList(mIconAdb, android.content.res.ColorStateList.valueOf(whiteColor));
            mIconAdb.setAlpha(0.70f);
        } else if (isWirelessError) {
            mIconAdb.setImageResource(R.drawable.ic_adb_wifi);
            androidx.core.widget.ImageViewCompat.setImageTintList(mIconAdb, android.content.res.ColorStateList.valueOf(inactiveColor));
            mIconAdb.setAlpha(0.45f);
        } else {
            mIconAdb.setImageResource(R.drawable.ic_status_adb);
            androidx.core.widget.ImageViewCompat.setImageTintList(mIconAdb, android.content.res.ColorStateList.valueOf(inactiveColor));
            mIconAdb.setAlpha(0.40f);
        }
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Remote servers (5th HUD icon + floating pill)                                            */
    /* ---------------------------------------------------------------------------------------- */

    private void initRemoteServers() {
        mServerPill = new FloatingServerPill(mActivity);
        mServerPill.attach();
        // Delivers the current state immediately and every connect / disconnect afterwards.
        RemoteServerManager.getInstance(mActivity).addListener(mServerListener);
    }

    private void onConnectedServersChanged(@NonNull List<RemoteServerManager.Server> connected) {
        // White icon when 1+ servers are connected, dark charcoal otherwise.
        tintStatusIcon(mIconServer, !connected.isEmpty());
        if (mServerPill != null) mServerPill.update(connected);
    }

    private void initErrorLogAndLoading() {
        mLoadingOverlay = new StudioLoadingOverlay(mActivity);
        mLoadingOverlay.attach();
        mErrorLogPanel = new StudioErrorLogPanel(mActivity);
        mErrorLogPanel.attach();
        StudioErrorLogManager.getInstance(mActivity).addListener(mErrorLogListener);
        refreshErrorLogIcon();
    }

    public void showLoadingOverlay() {
        if (mLoadingOverlay != null) mLoadingOverlay.show(StudioLoadingOverlay.REASON_REMOTE);
    }

    public void showLoadingOverlay(@NonNull String reason) {
        if (mLoadingOverlay != null) mLoadingOverlay.show(reason);
    }

    public void hideLoadingOverlay() {
        if (mLoadingOverlay != null) mLoadingOverlay.hide(StudioLoadingOverlay.REASON_REMOTE);
    }

    public void hideLoadingOverlay(@NonNull String reason) {
        if (mLoadingOverlay != null) mLoadingOverlay.hide(reason);
    }

    public void hideAllLoadingOverlays() {
        if (mLoadingOverlay != null) mLoadingOverlay.forceHideAll();
    }

    public boolean isLoadingOverlayShowing() {
        return mLoadingOverlay != null && mLoadingOverlay.isShowing();
    }

    public boolean isErrorLogPanelOpen() {
        return mErrorLogPanel != null && mErrorLogPanel.isOpen();
    }

    public void hideErrorLogPanel() {
        if (mErrorLogPanel != null) mErrorLogPanel.hide();
    }

    private void refreshErrorLogIcon() {
        if (mIconErrorLog == null) return;
        StudioErrorLogManager manager = StudioErrorLogManager.getInstance(mActivity);
        boolean enabled = manager.isEnabled();
        StudioErrorLogManager.UnreadLevel unread = manager.getUnreadLevel();

        if (!enabled) {
            androidx.core.widget.ImageViewCompat.setImageTintList(
                mIconErrorLog, android.content.res.ColorStateList.valueOf(0xFF888888));
            mIconErrorLog.setAlpha(0.45f);
        } else {
            androidx.core.widget.ImageViewCompat.setImageTintList(
                mIconErrorLog, android.content.res.ColorStateList.valueOf(0xFFFFFFFF));
            mIconErrorLog.setAlpha(1.0f);
        }

        if (mIconErrorLogDot != null) {
            if (unread == StudioErrorLogManager.UnreadLevel.NONE) {
                mIconErrorLogDot.setVisibility(View.GONE);
            } else {
                android.graphics.drawable.GradientDrawable dot = new android.graphics.drawable.GradientDrawable();
                dot.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                int dotColor = (unread == StudioErrorLogManager.UnreadLevel.RED) ? 0xFFFF3B30 : 0xFFFF9800;
                dot.setColor(dotColor);
                mIconErrorLogDot.setBackground(dot);
                mIconErrorLogDot.setVisibility(View.VISIBLE);
            }
        }
    }

    /**
     * A session about to be created programmatically (for example by the SFTP / FTP connector) must not
     * auto-run the default distro launcher.
     */
    public void suppressDistroLaunchForNextSession(boolean suppress) {
    }

    /** A system VPN is up, or the proxy tunnel is enabled and its endpoint accepts connections. */
    private boolean isTunnelActive() {
        if (SystemTelemetryHelper.isVpnActive(mActivity)) return true;
        if (!StudioPrefsManager.isProxyTunnelEnabled(mActivity)) {
            mProxyReachable = false;
            return false;
        }
        probeProxyAsync();
        return mProxyReachable;
    }

    private void probeProxyAsync() {
        if (!mProxyProbeRunning.compareAndSet(false, true)) return;
        final android.content.Context context = mActivity.getApplicationContext();
        try {
            mProxyProbeExecutor.execute(() -> {
                boolean reachable = false;
                try {
                    reachable = StudioSessionEnvironment.isProxyReachable(context, PROXY_PROBE_TIMEOUT_MS);
                } catch (Throwable ignored) {
                } finally {
                    mProxyProbeRunning.set(false);
                }
                if (reachable != mProxyReachable) {
                    mProxyReachable = reachable;
                    refreshStatusIcons();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            mProxyProbeRunning.set(false);
        }
    }

    /** Active: pure white #FFFFFF at alpha 1.0. Inactive: dark charcoal-gray #3A414A at alpha 0.75. */
    private void tintStatusIcon(@Nullable ImageView icon, boolean active) {
        if (icon == null) return;
        int color = ContextCompat.getColor(mActivity, active ? R.color.hud_icon_active : R.color.hud_icon_inactive);
        ImageViewCompat.setImageTintList(icon, ColorStateList.valueOf(color));
        icon.setAlpha(active ? ICON_ALPHA_ACTIVE : ICON_ALPHA_INACTIVE);
    }

    private void onWifiIconClicked() {
        boolean active = SystemTelemetryHelper.isWifiActive(mActivity);
        String ip = "";
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) mActivity.getApplicationContext().getSystemService(android.content.Context.WIFI_SERVICE);
            if (wm != null) {
                int ipAddress = wm.getConnectionInfo().getIpAddress();
                ip = String.format(java.util.Locale.US, "%d.%d.%d.%d", (ipAddress & 0xff), (ipAddress >> 8 & 0xff), (ipAddress >> 16 & 0xff), (ipAddress >> 24 & 0xff));
            }
        } catch (Throwable ignored) {}
        mActivity.showToast("Wi-Fi: " + (active ? "Connected (" + ip + ")" : "Not connected"), false);
        refreshStatusIcons();
    }

    private void onAdbIconClicked() {
        StudioUsbAdbDialog.showAdb(mActivity);
        refreshStatusIcons();
    }

    private void onUsbIconClicked() {
        StudioUsbAdbDialog.showUsbOtg(mActivity);
        refreshStatusIcons();
    }

    private void onNfcIconClicked() {
        StudioHardwareSuiteDialog.show(mActivity);
        refreshStatusIcons();
    }

    private void onShizukuIconClicked() {
        ShizukuAutoBootstrapper.ensureShizukuActiveOrLaunchApp(mActivity);
        refreshStatusIcons();
    }

    private void onVpnIconClicked() {
        StudioProxyDialog.show(mActivity);
        refreshStatusIcons();
    }

    private void onDistroIconClicked() {
        String detectedNow = StudioEnvironmentBridge.detectActiveDistroForSession(mActivity.getCurrentSession());
        String active = detectedNow != null ? detectedNow : (mLiveActiveDistro != null ? mLiveActiveDistro : getSharedPreferences().getString("active_distro_name", null));
        if (!isSupportedDistroId(active)) active = null;
        String currentLabel = active == null
            ? "Native Termux"
            : (active.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + active.substring(1));
        final String[] options = {
            "Native Termux" + (active == null ? "  ✓" : ""),
            "Debian Linux" + ("debian".equalsIgnoreCase(active) ? "  ✓" : ""),
            "Ubuntu Linux" + ("ubuntu".equalsIgnoreCase(active) ? "  ✓" : ""),
            "Alpine Linux" + ("alpine".equalsIgnoreCase(active) ? "  ✓" : ""),
            "Launch Native X11 Desktop"
        };
        com.google.android.material.dialog.MaterialAlertDialogBuilder builder =
            StudioDialogHelper.newThemedBuilder(mActivity);
        builder.setIcon(R.drawable.ic_distro_user);
        builder.setTitle("Environments  ·  " + currentLabel)
            .setItems(options, (dialog, which) -> {
                switch (which) {
                    case 0:
                        getSharedPreferences().edit()
                            .putString("studio_default_distro_env", "native")
                            .remove("active_distro_name")
                            .apply();
                        mActivity.onEnvironmentSelected("native");
                        refreshStatusIcons();
                        break;
                    case 1:
                        mActivity.onEnvironmentSelected("debian");
                        break;
                    case 2:
                        mActivity.onEnvironmentSelected("ubuntu");
                        break;
                    case 3:
                        mActivity.onEnvironmentSelected("alpine");
                        break;
                    case 4:
                        NativeX11Launcher.launchXfceDesktop(mActivity);
                        break;
                }
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(builder);
    }

    /* ---------------------------------------------------------------------------------------- */
    /* AI Suite & Turbo WakeLock forwarding                                                     */
    /* ---------------------------------------------------------------------------------------- */

    public boolean handleAiBackPress() {
        return mAiPanelController != null && mAiPanelController.handleBackPress();
    }

    public boolean handleAiActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        return mAiPanelController != null && mAiPanelController.handleActivityResult(requestCode, resultCode, data);
    }

    public void syncAiDrawerLockState() {
        if (mAiPanelController != null) {
            mAiPanelController.syncDrawerLockState();
        }
    }

    public void toggleAiDrawer() {
        if (mAiPanelController == null) return;
        if (!StudioAiConfig.isModuleActivated(mActivity)) {
            mAiPanelController.openSettingsDialog();
            return;
        }
        mAiPanelController.toggleSidebar();
    }

    public void openAiHud() {
        if (mAiPanelController == null) return;
        if (!StudioAiConfig.isModuleActivated(mActivity)) {
            mAiPanelController.openSettingsDialog();
            return;
        }
        mAiPanelController.openTransparentHudDropDown();
    }

    public void toggleWelcomeHud() {
        if (mWelcomeHud == null) return;
        if (mWelcomeHud.getVisibility() == View.VISIBLE) {
            dismissHudBySwipe();
        } else {
            summonHudFromTopEdge();
        }
    }

    public void toggleErrorLogPanel() {
        if (mErrorLogPanel == null) return;
        if (isErrorLogPanelOpen()) {
            hideErrorLogPanel();
        } else {
            mErrorLogPanel.show();
        }
    }

    private void applyTurboWakeLock() {
        boolean enabled = StudioPrefsManager.isTurboWakeLockEnabled(mActivity);
        if (enabled) {
            try {
                mActivity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                if (mTurboWakeLock == null) {
                    android.os.PowerManager pm = (android.os.PowerManager) mActivity.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        mTurboWakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "TermuxStudio:TurboWakeLock");
                        mTurboWakeLock.setReferenceCounted(false);
                    }
                }
                if (mTurboWakeLock != null && !mTurboWakeLock.isHeld()) {
                    mTurboWakeLock.acquire(10 * 60 * 60 * 1000L);
                }
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Failed acquiring Turbo WakeLock: " + t.getMessage());
            }
        } else {
            releaseTurboWakeLock();
        }
    }

    private void releaseTurboWakeLock() {
        try {
            mActivity.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Throwable ignored) {}
        if (mTurboWakeLock != null) {
            try {
                if (mTurboWakeLock.isHeld()) mTurboWakeLock.release();
            } catch (Throwable ignored) {}
            mTurboWakeLock = null;
        }
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Shizuku bridge                                                                           */
    /* ---------------------------------------------------------------------------------------- */

    /** If {@link CharcoalPreferences#KEY_ENABLE_SHIZUKU_BRIDGE} is on, request permission once per launch. */
    private void checkShizukuBridge() {
        if (!CharcoalPreferences.isShizukuBridgeEnabled(getSharedPreferences())) return;
        if (mShizukuPermissionRequested) return;
        if (SystemTelemetryHelper.getShizukuState() != SystemTelemetryHelper.ShizukuState.PERMISSION_NEEDED) return;

        if (requestShizukuPermission())
            mShizukuPermissionRequested = true;
    }

    /**
     * Request Shizuku permission if the binder is alive and the user has not permanently denied it.
     *
     * @return {@code true} if a request was sent.
     */
    private boolean requestShizukuPermission() {
        try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false;
            if (Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED) return false;
            if (Shizuku.shouldShowRequestPermissionRationale()) return false; // "Deny and don't ask again"
            Shizuku.requestPermission(SHIZUKU_REQUEST_CODE);
            return true;
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "Shizuku permission request failed: " + t.getMessage());
            return false;
        }
    }

    private void registerShizukuListeners() {
        try {
            mShizukuPermissionListener = (requestCode, grantResult) -> {
                if (requestCode == SHIZUKU_REQUEST_CODE || requestCode == 2026) {
                    mMainHandler.post(this::refreshStatusIcons);
                }
            };
            mShizukuBinderReceivedListener = () -> mMainHandler.post(() -> {
                checkShizukuBridge();
                refreshStatusIcons();
            });
            mShizukuBinderDeadListener = () -> mMainHandler.post(this::refreshStatusIcons);

            Shizuku.addRequestPermissionResultListener(mShizukuPermissionListener);
            // Sticky: invoked immediately if the binder has already been received.
            Shizuku.addBinderReceivedListenerSticky(mShizukuBinderReceivedListener);
            Shizuku.addBinderDeadListener(mShizukuBinderDeadListener);
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "Shizuku listeners registration failed: " + t.getMessage());
        }
    }

    private void unregisterShizukuListeners() {
        try {
            if (mShizukuPermissionListener != null) {
                Shizuku.removeRequestPermissionResultListener(mShizukuPermissionListener);
                mShizukuPermissionListener = null;
            }
            if (mShizukuBinderReceivedListener != null) {
                Shizuku.removeBinderReceivedListener(mShizukuBinderReceivedListener);
                mShizukuBinderReceivedListener = null;
            }
            if (mShizukuBinderDeadListener != null) {
                Shizuku.removeBinderDeadListener(mShizukuBinderDeadListener);
                mShizukuBinderDeadListener = null;
            }
        } catch (Throwable ignored) {}
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Biometric lock                                                                           */
    /* ---------------------------------------------------------------------------------------- */

    /** Enforce BiometricPrompt before revealing the terminal if {@link CharcoalPreferences#KEY_BIOMETRIC_LOCK_ELEVATED} is on. */
    private void checkBiometricLock() {
        if (!CharcoalPreferences.isBiometricLockEnabled(getSharedPreferences()) || mBiometricAuthenticated) {
            revealTerminal();
            return;
        }

        concealTerminal();

        // BIOMETRIC_STRONG | DEVICE_CREDENTIAL is the requested combination, but it is not supported by
        // androidx.biometric on API 28-29, so fall back to BIOMETRIC_WEAK | DEVICE_CREDENTIAL there.
        final int authenticators = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
            ? BiometricManager.Authenticators.BIOMETRIC_STRONG | BiometricManager.Authenticators.DEVICE_CREDENTIAL
            : BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL;

        try {
            int canAuthenticate = BiometricManager.from(mActivity).canAuthenticate(authenticators);
            if (canAuthenticate != BiometricManager.BIOMETRIC_SUCCESS) {
                // No biometric hardware / credential enrolled: do not lock the user out of their terminal.
                Logger.logWarn(LOG_TAG, "Biometric lock enabled but authentication unavailable: " + canAuthenticate);
                mActivity.showToast("Biometric lock unavailable: no biometric or device credential enrolled", true);
                mBiometricAuthenticated = true;
                revealTerminal();
                return;
            }

            BiometricPrompt.PromptInfo promptInfo = new BiometricPrompt.PromptInfo.Builder()
                .setTitle("Unlock Termux")
                .setSubtitle("Elevated session protection")
                .setAllowedAuthenticators(authenticators)
                .build();

            BiometricPrompt prompt = new BiometricPrompt(mActivity,
                ContextCompat.getMainExecutor(mActivity),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                        mBiometricAuthenticated = true;
                        revealTerminal();
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                        // Never reveal the terminal on error; close it so the next launch re-prompts.
                        Logger.logDebug(LOG_TAG, "Biometric authentication error " + errorCode + ": " + errString);
                        mActivity.finishActivityIfNotFinishing();
                    }
                });

            prompt.authenticate(promptInfo);
        } catch (Throwable t) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Biometric authentication failed to start", t);
            mActivity.finishActivityIfNotFinishing();
        }
    }

    private void concealTerminal() {
        View root = mActivity.findViewById(R.id.activity_termux_root_relative_layout);
        if (root != null) root.setVisibility(View.INVISIBLE);
    }

    private void revealTerminal() {
        View root = mActivity.findViewById(R.id.activity_termux_root_relative_layout);
        if (root != null) root.setVisibility(View.VISIBLE);
        if (mActivity.getTerminalView() != null) mActivity.getTerminalView().requestFocus();
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Default distro environment                                                               */
    /* ---------------------------------------------------------------------------------------- */

    /**
     * Called when a NEW session is created (not when re-attaching to existing sessions), including the
     * session opened right after a distro is selected in Settings. If a non-native default distro is
     * configured, immediately runs the smart setup-and-launch script in that session: no
     * "Install now? [Y/n]" question is asked.
     */
    public void onTerminalSessionCreated(@Nullable TerminalSession session, boolean isFailSafe) {
        if (session == null || isFailSafe) return;
        refreshTerminalFact();
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Extra keys                                                                               */
    /* ---------------------------------------------------------------------------------------- */

    /**
     * Material 3 extra keys: #252A30 rounded key caps on the #1B1E23 bar, #ECEFF1 text, palette container
     * press feedback and a palette primary fill while CTRL / ALT / SHIFT / FN are toggled active.
     * Must be called before {@link ExtraKeysView#reload}.
     */
    public static void applyExtraKeysStyle(@NonNull Context context, @Nullable ExtraKeysView extraKeysView) {
        if (extraKeysView == null) return;
        float density = context.getResources().getDisplayMetrics().density;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(context);

        extraKeysView.setButtonColors(
            ContextCompat.getColor(context, R.color.text_primary_charcoal),
            ContextCompat.getColor(context, R.color.charcoal_bg),
            ContextCompat.getColor(context, R.color.charcoal_surface_high),
            palette.container);
        extraKeysView.setButtonSpecialActiveBackgroundColor(palette.primary);
        extraKeysView.setButtonShape(8f * density, Math.round(2.5f * density));
    }



    /* ---------------------------------------------------------------------------------------- */
    /* System listeners                                                                         */
    /* ---------------------------------------------------------------------------------------- */

    private ConnectivityManager.NetworkCallback newRefreshingNetworkCallback() {
        return new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                refreshStatusIcons();
            }

            @Override
            public void onLost(@NonNull Network network) {
                refreshStatusIcons();
            }

            @Override
            public void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities networkCapabilities) {
                refreshStatusIcons();
            }
        };
    }

    private void registerNetworkCallbacks() {
        try {
            ConnectivityManager cm = (ConnectivityManager) mActivity.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;

            // Default network: tracks VPN connect/disconnect and default transport changes.
            mDefaultNetworkCallback = newRefreshingNetworkCallback();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(mDefaultNetworkCallback);
            } else {
                cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(), mDefaultNetworkCallback);
            }

            // Wi-Fi specifically: still tracked while a VPN is the default network.
            mWifiNetworkCallback = newRefreshingNetworkCallback();
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build(), mWifiNetworkCallback);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed registering NetworkCallback: " + t.getMessage());
        }
    }

    private void unregisterNetworkCallbacks() {
        ConnectivityManager cm = (ConnectivityManager) mActivity.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        for (ConnectivityManager.NetworkCallback callback : new ConnectivityManager.NetworkCallback[]{mDefaultNetworkCallback, mWifiNetworkCallback}) {
            if (callback == null) continue;
            try {
                cm.unregisterNetworkCallback(callback);
            } catch (Throwable ignored) {}
        }
        mDefaultNetworkCallback = null;
        mWifiNetworkCallback = null;
    }

    private void registerAdbSettingsObserver() {
        try {
            ContentResolver cr = mActivity.getContentResolver();
            mAdbSettingsObserver = new ContentObserver(mMainHandler) {
                @Override
                public void onChange(boolean selfChange) {
                    refreshStatusIcons();
                }
            };
            cr.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ADB_ENABLED), false, mAdbSettingsObserver);
            cr.registerContentObserver(Settings.Global.getUriFor(SystemTelemetryHelper.SETTINGS_GLOBAL_ADB_WIFI_ENABLED), false, mAdbSettingsObserver);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed registering ADB settings observer: " + t.getMessage());
        }
    }

    private void unregisterAdbSettingsObserver() {
        if (mAdbSettingsObserver == null) return;
        try {
            mActivity.getContentResolver().unregisterContentObserver(mAdbSettingsObserver);
        } catch (Throwable ignored) {}
        mAdbSettingsObserver = null;
    }
}
