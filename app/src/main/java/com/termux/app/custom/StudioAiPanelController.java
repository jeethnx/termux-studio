package com.termux.app.custom;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.widget.ImageViewCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalSession;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Material 3 text-only AI Suite UI controller for the Termux Studio {@code llama.cpp} + Cloud AI plugin.
 *
 * <p>Implements three distinct, theme-adaptive interface modes:</p>
 * <ol>
 *   <li><b>Transparent Split Sidebar</b> ({@link Mode#SIDEBAR}): Slides smoothly in from the right
 *       side with interactive drawer-style finger-tracking physics while the terminal dynamically
 *       adapts and remains live side-by-side behind a bold fading theme-colored accent divider.</li>
 *   <li><b>Full-View Mode</b> ({@link Mode#FULLVIEW}): Expands into a solidified full interface
 *       blending into the charcoal Material 3 theme, while preserving the transparency toggle symbol
 *       so users can switch it transparent over the terminal anytime.</li>
 *   <li><b>Transparent HUD Drop-Down</b> ({@link Mode#HUD}): Summoned via the HUD option or by
 *       swiping down from the bottom of the header, and dismissed anytime by swiping up. Shows only
 *       a transparent prompt input box &rarr; switches to animated {@code Loading...} on submit &rarr;
 *       transforms into a transparent output box that grows dynamically with the AI response.</li>
 * </ol>
 */
public final class StudioAiPanelController {

    public static final int REQ_PICK_GGUF = 9415;

    public enum Mode {
        CLOSED,
        SIDEBAR,
        FULLVIEW,
        HUD
    }

    private enum HudStage {
        INPUT,
        LOADING,
        OUTPUT
    }

    private final TermuxActivity mActivity;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final List<StudioLlamaBackend.ChatMessage> mHistory = new ArrayList<>();

    private Mode mMode = Mode.CLOSED;
    private HudStage mHudStage = HudStage.INPUT;
    private boolean mSidebarTransparent = true; // Restores original transparent AI sidebar look by default
    private boolean mFullViewTransparent = false; // Solidified by default in Full-View
    private boolean mRequestInFlight = false;
    private long mActiveChatTurnId = 0L;
    private @Nullable StudioLlamaBackend.ChatMessage mActiveAssistantMsg = null;
    private @Nullable String mLastHudResponse = null;

    // Interactive drawer-style drag/animation state for side-by-side / full-screen AI panel
    // (0f = closed, 1f = half-screen split sidebar, 2f = full screen)
    private static final float PROGRESS_CLOSED = 0f;
    private static final float PROGRESS_HALF = 1f;
    private static final float PROGRESS_FULL = 2f;
    private float mSidebarProgress = 0f;
    private float mDragStartProgress = 0f;
    private int mDragStartWidthPx = 0;
    @Nullable private ValueAnimator mSidebarAnimator;

    // Split & overlay host containers from activity_termux.xml
    private LinearLayout mSplitContainer;
    private View mSplitDivider;
    private FrameLayout mSidebarHost;
    private FrameLayout mFullViewHost;
    private FrameLayout mHudHost;

    // Shared chat panel view (moved seamlessly between SidebarHost and FullViewHost)
    private LinearLayout mChatPanelRoot;
    private TextView mChatTitleTv;
    private TextView mChatSubtitleTv;
    private View mHeaderSep;
    private View mInputSep;
    private ImageView mBtnTransparent;
    private ImageView mBtnFullView;
    private ImageView mBtnHudMode;
    private ScrollView mChatScroll;
    private LinearLayout mChatMessagesContainer;
    private LinearLayout mCopilotBannerContainer;
    private EditText mChatInput;
    private TextView mChatSendBtn;

    public interface TerminalContextProvider {
        @Nullable String getLiveTerminalContext();
    }

    @Nullable private TerminalContextProvider mContextProvider;

    public void setTerminalContextProvider(@Nullable TerminalContextProvider provider) {
        mContextProvider = provider;
    }

    // Transparent HUD Drop-Down views
    private LinearLayout mHudCard;
    private View mHudTopLine;
    private View mHudBottomLine;
    private View mHudSwipeHandle;
    private LinearLayout mHudInputRow;
    private EditText mHudInput;
    private TextView mHudSendBtn;
    private LinearLayout mHudLoadingRow;
    private final TextView[] mHudLoadingDots = new TextView[3];
    private AnimatorSet mHudLoadingAnim;
    private boolean mHudLoadingAnimating = false;
    private LinearLayout mHudOutputBox;
    private ScrollView mHudOutputScroll;
    private TextView mHudOutputText;
    private TextView mHudRunBtn;
    private TextView mHudStopBtn;
    private TextView mHudLoadingStopBtn;

    // Optional callback to notify HUD icon tint refresh
    @Nullable private Runnable mOnStateChanged;

    public StudioAiPanelController(@NonNull TermuxActivity activity, @Nullable Runnable onStateChanged) {
        this.mActivity = activity;
        this.mOnStateChanged = onStateChanged;
    }

    public void attach() {
        mSplitContainer = mActivity.findViewById(R.id.studio_main_split_container);
        mSplitDivider = mActivity.findViewById(R.id.studio_ai_split_divider);
        mSidebarHost = mActivity.findViewById(R.id.studio_ai_sidebar_host);
        mFullViewHost = mActivity.findViewById(R.id.studio_ai_fullview_host);
        mHudHost = mActivity.findViewById(R.id.studio_ai_hud_host);

        buildChatPanel();
        buildHudDropDown();
        applyTheme();
    }

    private void attachChatPanelToSidebarHost() {
        if (mSidebarHost == null || mChatPanelRoot == null) return;
        if (mChatPanelRoot.getParent() != mSidebarHost) {
            if (mChatPanelRoot.getParent() instanceof ViewGroup) {
                ((ViewGroup) mChatPanelRoot.getParent()).removeView(mChatPanelRoot);
            }
            mSidebarHost.addView(mChatPanelRoot, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        applyChatSurfaceStyle();
    }

    public void syncDrawerLockState() {
        // AI Sidebar is hosted side-by-side in studio_main_split_container (no DrawerLayout lock needed).
    }

    public void onResume() {
        if (!StudioAiConfig.isAiUiAvailable(mActivity)) {
            if (mMode != Mode.CLOSED) setMode(Mode.CLOSED);
            return;
        }
        applyTheme();
        refreshHeaderLabels();
    }

    public void onStop() {
        stopHudLoadingAnimation();
    }

    public void onDestroy() {
        cancelSidebarAnimator();
        stopHudLoadingAnimation();
        mMain.removeCallbacksAndMessages(null);
    }

    public boolean isOpen() {
        return mMode != Mode.CLOSED || mSidebarProgress > 0.01f;
    }

    public boolean isHudOpen() {
        return mMode == Mode.HUD && mHudHost != null && mHudHost.getVisibility() == View.VISIBLE;
    }

    @NonNull
    public Mode getMode() {
        return mMode;
    }

    public boolean handleBackPress() {
        if (isOpen()) {
            setMode(Mode.CLOSED);
            return true;
        }
        return false;
    }

    public void openSidebar() {
        if (!StudioAiConfig.isAiUiAvailable(mActivity)) return;
        setMode(Mode.SIDEBAR);
    }

    public void closeSidebarAnimated() {
        setMode(Mode.CLOSED);
    }

    public void toggleSidebar() {
        if (!StudioAiConfig.isAiUiAvailable(mActivity)) return;
        if (isOpen()) {
            setMode(Mode.CLOSED);
        } else {
            setMode(Mode.SIDEBAR);
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* Drawer-Like Interactive Finger-Tracking Slide (Closed <-> Half Screen <-> Full)      */
    /* ------------------------------------------------------------------------------------ */

    private int getContainerWidth() {
        return (mSplitContainer != null && mSplitContainer.getWidth() > 0)
            ? mSplitContainer.getWidth()
            : mActivity.getResources().getDisplayMetrics().widthPixels;
    }

    private int getSidebarTargetWidth() {
        int containerW = getContainerWidth();
        float density = mActivity.getResources().getDisplayMetrics().density;
        boolean expanded = StudioFoldableSupport.isExpandedDisplay(mActivity);
        return StudioFoldableSupport.computeSidebarTargetWidthPx(containerW, density, expanded);
    }

    /** Re-adapts sidebar / split-pane dimensions cleanly on fold/unfold or rotation transitions. */
    public void onConfigurationChanged(@NonNull android.content.res.Configuration newConfig) {
        if (mSplitContainer != null) {
            mSplitContainer.post(() -> {
                if (mMode == Mode.SIDEBAR && mSidebarHost != null && mSidebarHost.getVisibility() == View.VISIBLE) {
                    applySidebarProgress(mSidebarProgress);
                }
            });
        }
    }

    private int widthForProgress(float p) {
        int halfW = getSidebarTargetWidth();
        int fullW = Math.max(halfW, getContainerWidth());
        if (p <= PROGRESS_HALF) {
            return Math.round(halfW * Math.max(PROGRESS_CLOSED, p));
        }
        float t = Math.min(1f, p - PROGRESS_HALF);
        return Math.round(halfW + (fullW - halfW) * t);
    }

    private float progressForWidth(int widthPx) {
        int halfW = Math.max(1, getSidebarTargetWidth());
        int fullW = Math.max(halfW + 1, getContainerWidth());
        int clamped = Math.max(0, Math.min(fullW, widthPx));
        if (clamped <= halfW) {
            return clamped / (float) halfW;
        }
        return PROGRESS_HALF + (clamped - halfW) / (float) (fullW - halfW);
    }

    private void cancelSidebarAnimator() {
        if (mSidebarAnimator != null) {
            mSidebarAnimator.cancel();
            mSidebarAnimator = null;
        }
    }

    /**
     * Returns true if the given raw screen coordinate lies within the open AI sidebar (including
     * the split divider grab zone) or full-screen AI panel, excluding the text input field so
     * horizontal text scrolling inside the input box is preserved.
     */
    public boolean isPointInsideSidebar(float rawX, float rawY) {
        View activeHost;
        int leftGrabSlopPx;
        if (mMode == Mode.SIDEBAR && mSidebarHost != null && mSidebarHost.getVisibility() == View.VISIBLE) {
            activeHost = mSidebarHost;
            leftGrabSlopPx = dp(24);
        } else if (mMode == Mode.FULLVIEW && mFullViewHost != null && mFullViewHost.getVisibility() == View.VISIBLE) {
            activeHost = mFullViewHost;
            leftGrabSlopPx = 0;
        } else {
            return false;
        }

        if (mChatInput != null && mChatInput.getVisibility() == View.VISIBLE && mChatInput.getWidth() > 0) {
            int[] inLoc = new int[2];
            mChatInput.getLocationOnScreen(inLoc);
            if (rawX >= inLoc[0] && rawX <= inLoc[0] + mChatInput.getWidth()
                && rawY >= inLoc[1] && rawY <= inLoc[1] + mChatInput.getHeight()) {
                return false;
            }
        }

        int[] loc = new int[2];
        activeHost.getLocationOnScreen(loc);
        return rawX >= loc[0] - leftGrabSlopPx && rawX <= loc[0] + activeHost.getWidth()
            && rawY >= loc[1] && rawY <= loc[1] + activeHost.getHeight();
    }

    /** Begins an interactive finger-tracking drag across Closed <-> Half Screen <-> Full Screen. */
    public void beginInteractiveSidebarDrag() {
        if (!StudioAiConfig.isAiUiAvailable(mActivity) || mSidebarHost == null) return;
        cancelSidebarAnimator();
        if (mMode == Mode.FULLVIEW) {
            mSidebarProgress = PROGRESS_FULL;
        }
        mDragStartProgress = mSidebarProgress;
        mDragStartWidthPx = widthForProgress(mSidebarProgress);
        if (mHudHost != null) mHudHost.setVisibility(View.GONE);
        mMode = Mode.SIDEBAR;
        attachChatPanelToSidebarHost();
        refreshHeaderLabels();
        mSidebarHost.setVisibility(View.VISIBLE);
        applySidebarProgress(Math.max(mSidebarProgress, 0.01f));
        if (mFullViewHost != null) mFullViewHost.setVisibility(View.GONE);
    }

    /** Updates the AI panel width 1:1 with the user's finger from 0px up to full screen width. */
    public void updateInteractiveSidebarDrag(float deltaX) {
        if (mSidebarHost == null) return;
        int nextW = mDragStartWidthPx + Math.round(-deltaX);
        applySidebarProgress(progressForWidth(nextW));
    }

    /** Settles the AI panel to Closed, Half Screen, or Full Screen based on progress & fling velocity. */
    public void finishInteractiveSidebarDrag(float velocityX) {
        float target;
        if (velocityX <= -350f) {
            // Fling left (open / expand)
            if (mDragStartProgress < 0.5f) {
                target = (mSidebarProgress >= 1.25f || (mSidebarProgress >= 0.85f && velocityX <= -2200f))
                    ? PROGRESS_FULL : PROGRESS_HALF;
            } else {
                target = PROGRESS_FULL;
            }
        } else if (velocityX >= 350f) {
            // Fling right (shrink / close)
            if (mDragStartProgress > 1.5f) {
                target = (mSidebarProgress <= 0.75f || (mSidebarProgress <= 1.15f && velocityX >= 2200f))
                    ? PROGRESS_CLOSED : PROGRESS_HALF;
            } else {
                target = PROGRESS_CLOSED;
            }
        } else {
            // Slow release: snap to nearest of Closed / Half Screen / Full Screen
            if (mSidebarProgress >= 1.45f) {
                target = PROGRESS_FULL;
            } else if (mSidebarProgress >= 0.35f) {
                target = PROGRESS_HALF;
            } else {
                target = PROGRESS_CLOSED;
            }
        }
        animateSidebarToProgress(target);
    }

    private void applySidebarProgress(float rawProgress) {
        if (mSidebarHost == null) return;
        float p = Math.max(PROGRESS_CLOSED, Math.min(PROGRESS_FULL, rawProgress));
        mSidebarProgress = p;
        int curW = widthForProgress(p);

        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) mSidebarHost.getLayoutParams();
        if (lp == null) {
            lp = new LinearLayout.LayoutParams(curW, ViewGroup.LayoutParams.MATCH_PARENT, 0f);
        } else {
            lp.width = curW;
            lp.weight = 0f;
        }
        mSidebarHost.setLayoutParams(lp);

        if (p <= PROGRESS_HALF) {
            mSidebarHost.setAlpha(0.25f + 0.75f * p);
            if (mChatPanelRoot != null) {
                mChatPanelRoot.setTranslationX((1f - p) * dp(24));
                mChatPanelRoot.setBackgroundColor(mSidebarTransparent ? 0x99121417 : 0xFF121417);
            }
            if (mSplitDivider != null) {
                mSplitDivider.setVisibility(p > 0.01f ? View.VISIBLE : View.GONE);
                mSplitDivider.setAlpha(p);
            }
        } else {
            float t = p - PROGRESS_HALF;
            mSidebarHost.setAlpha(1f);
            if (mChatPanelRoot != null) {
                mChatPanelRoot.setTranslationX(0f);
                int sideAlpha = mSidebarTransparent ? 0x99 : 0xFF;
                int fullAlpha = mFullViewTransparent ? 0xCC : 0xFF;
                int blendedAlpha = Math.round(sideAlpha + (fullAlpha - sideAlpha) * t);
                mChatPanelRoot.setBackgroundColor((blendedAlpha << 24) | 0x00121417);
            }
            if (mSplitDivider != null) {
                if (p >= 1.98f) {
                    mSplitDivider.setVisibility(View.GONE);
                } else {
                    mSplitDivider.setVisibility(View.VISIBLE);
                    mSplitDivider.setAlpha(1f - t);
                }
            }
        }
    }

    private void animateSidebarToProgress(float targetProgress) {
        if (mSidebarHost == null) return;
        cancelSidebarAnimator();
        float start = mSidebarProgress;
        float end = Math.max(PROGRESS_CLOSED, Math.min(PROGRESS_FULL, targetProgress));

        if (end > PROGRESS_CLOSED) {
            if (mFullViewHost != null) mFullViewHost.setVisibility(View.GONE);
            if (mHudHost != null) mHudHost.setVisibility(View.GONE);
            mMode = Mode.SIDEBAR;
            attachChatPanelToSidebarHost();
            refreshHeaderLabels();
            mSidebarHost.setVisibility(View.VISIBLE);
        }

        long duration = (long) Math.max(130f, Math.min(260f, Math.abs(end - start) * 230f));
        mSidebarAnimator = ValueAnimator.ofFloat(start, end);
        mSidebarAnimator.setDuration(duration);
        mSidebarAnimator.setInterpolator(new DecelerateInterpolator(1.6f));
        mSidebarAnimator.addUpdateListener(anim -> applySidebarProgress((Float) anim.getAnimatedValue()));
        mSidebarAnimator.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled = false;

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                mSidebarAnimator = null;
                if (cancelled) return;
                if (end >= 1.99f) {
                    enterFullViewImmediate();
                } else if (end >= 0.5f) {
                    applySidebarProgress(PROGRESS_HALF);
                    mMode = Mode.SIDEBAR;
                    applyChatSurfaceStyle();
                    refreshHeaderLabels();
                    scrollChatToBottom();
                } else {
                    applySidebarProgress(PROGRESS_CLOSED);
                    if (mSplitDivider != null) mSplitDivider.setVisibility(View.GONE);
                    mSidebarHost.setVisibility(View.GONE);
                    if (mMode == Mode.SIDEBAR) {
                        mMode = Mode.CLOSED;
                    }
                    hideKeyboard();
                    if (mActivity.getTerminalView() != null) mActivity.getTerminalView().requestFocus();
                }
                if (mOnStateChanged != null) mOnStateChanged.run();
            }
        });
        mSidebarAnimator.start();
    }

    private void enterFullViewImmediate() {
        if (mFullViewHost == null || mSidebarHost == null) return;
        mSidebarProgress = PROGRESS_FULL;
        if (mSplitDivider != null) mSplitDivider.setVisibility(View.GONE);
        mSidebarHost.setVisibility(View.GONE);
        if (mHudHost != null) mHudHost.setVisibility(View.GONE);
        mMode = Mode.FULLVIEW;
        if (mChatPanelRoot != null && mChatPanelRoot.getParent() instanceof ViewGroup) {
            ((ViewGroup) mChatPanelRoot.getParent()).removeView(mChatPanelRoot);
        }
        mFullViewHost.setVisibility(View.VISIBLE);
        if (mChatPanelRoot != null) {
            mChatPanelRoot.setTranslationX(0f);
            mFullViewHost.addView(mChatPanelRoot, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        applyChatSurfaceStyle();
        refreshHeaderLabels();
        scrollChatToBottom();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Interactive Swipe-Up Dismiss for Transparent HUD Drop-Down                           */
    /* ------------------------------------------------------------------------------------ */

    /**
     * Returns true if a touch at {@code (rawX, rawY)} lands inside the HUD card and may initiate
     * an upward swipe-to-dismiss (respecting vertical scrolling inside long AI outputs).
     */
    public boolean canHudSwipeUpDismiss(float rawX, float rawY) {
        if (!isHudOpen() || mHudCard == null) return false;
        int[] cardLoc = new int[2];
        mHudCard.getLocationOnScreen(cardLoc);
        boolean inCard = rawX >= cardLoc[0] && rawX <= cardLoc[0] + mHudCard.getWidth()
            && rawY >= cardLoc[1] && rawY <= cardLoc[1] + mHudCard.getHeight() + dp(16);
        if (!inCard) return false;

        // If touching inside a scrollable multi-line AI response that can still scroll down,
        // let the ScrollView scroll instead of dismissing; short responses & input box always swipe up.
        if (mHudStage == HudStage.OUTPUT && mHudOutputScroll != null && mHudOutputScroll.getVisibility() == View.VISIBLE) {
            int[] scLoc = new int[2];
            mHudOutputScroll.getLocationOnScreen(scLoc);
            boolean inScroll = rawX >= scLoc[0] && rawX <= scLoc[0] + mHudOutputScroll.getWidth()
                && rawY >= scLoc[1] && rawY <= scLoc[1] + mHudOutputScroll.getHeight();
            if (inScroll && mHudOutputScroll.canScrollVertically(1)) {
                return false;
            }
        }
        return true;
    }

    public void updateInteractiveHudDismiss(float dy) {
        if (mHudHost == null || !isHudOpen()) return;
        float clamped = Math.min(0f, dy);
        mHudHost.setTranslationY(clamped);
        float h = Math.max(dp(96), mHudHost.getHeight());
        float alpha = Math.max(0.15f, 1f - Math.abs(clamped) / h);
        mHudHost.setAlpha(alpha);
    }

    public void finishInteractiveHudDismiss(float dy, float velocityY) {
        if (mHudHost == null || !isHudOpen()) return;
        boolean shouldDismiss = dy <= -dp(36) || velocityY <= -420f;
        if (shouldDismiss) {
            float targetY = -Math.max(dp(120), mHudHost.getHeight() + dp(16));
            mHudHost.animate()
                .translationY(targetY)
                .alpha(0f)
                .setDuration(150L)
                .setInterpolator(new AccelerateInterpolator())
                .withEndAction(() -> {
                    mHudHost.setTranslationY(0f);
                    mHudHost.setAlpha(1f);
                    setMode(Mode.CLOSED);
                })
                .start();
        } else {
            mHudHost.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(150L)
                .setInterpolator(new DecelerateInterpolator())
                .start();
        }
    }

    /** Opens the transparent HUD drop-down directly below the header (e.g. via swipe-down from header bottom). */
    public void openTransparentHudDropDown() {
        if (!StudioAiConfig.isAiUiAvailable(mActivity)) return;
        mHudStage = HudStage.INPUT;
        setMode(Mode.HUD);
        updateHudStageViews();
        if (mHudInput != null) {
            mHudInput.setText("");
            mHudInput.requestFocus();
            showKeyboard(mHudInput);
        }
    }

    public void openSettingsDialog() {
        if (!StudioAiConfig.isModuleActivated(mActivity)) {
            showActivationPromptDialog(mActivity, () -> {
                refreshHeaderLabels();
                applyTheme();
                if (mOnStateChanged != null) mOnStateChanged.run();
            });
            return;
        }
        showAiSettingsDialog(mActivity, this::launchGgufPicker, () -> {
            if (!StudioAiConfig.isModuleActivated(mActivity)) {
                setMode(Mode.CLOSED);
            } else {
                refreshHeaderLabels();
                applyTheme();
            }
            if (mOnStateChanged != null) mOnStateChanged.run();
        });
    }

    public void launchGgufPicker() {
        launchGgufFilePickerIntent(mActivity);
    }

    public static void launchGgufFilePickerIntent(@NonNull Activity activity) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            activity.startActivityForResult(intent, REQ_PICK_GGUF);
        } catch (Throwable t) {
            Toast.makeText(activity, "No file picker available: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    public boolean handleActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        if (requestCode != REQ_PICK_GGUF) return false;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return true;
        importPickedGgufUri(mActivity, data.getData(), () -> {
            refreshHeaderLabels();
            if (mOnStateChanged != null) mOnStateChanged.run();
        });
        return true;
    }

    public static void importPickedGgufUri(@NonNull Activity activity, @NonNull Uri uri, @Nullable Runnable onDone) {
        String displayName = resolveDisplayName(activity, uri);
        StudioLoadingOverlay.showGlobal(activity, "ai_import");
        Toast.makeText(activity, "Importing " + displayName + " into ~/models/…", Toast.LENGTH_SHORT).show();
        StudioLlamaBackend.getInstance().importGgufFromUri(activity, uri, displayName, new StudioLlamaBackend.ProgressCallback() {
            @Override
            public void onProgress(@NonNull String statusText, int percent) {}

            @Override
            public void onFinished(boolean success, @NonNull String message) {
                StudioLoadingOverlay.hideGlobal(activity, "ai_import");
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
                if (success && StudioAiConfig.isLlamaBinaryInstalled()) {
                    String activePath = StudioAiConfig.getActiveGgufPath(activity);
                    if (!activePath.isEmpty()) {
                        StudioLlamaBackend.getInstance().startLocalServer(activity, activePath, new StudioLlamaBackend.ProgressCallback() {
                            @Override public void onProgress(@NonNull String statusText, int percent) {}
                            @Override public void onFinished(boolean ok, @NonNull String msg) {
                                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                                if (onDone != null) onDone.run();
                            }
                        });
                        return;
                    }
                }
                if (onDone != null) onDone.run();
            }
        });
    }

    /* ------------------------------------------------------------------------------------ */
    /* Mode Transitions (Side-by-Side Split Sidebar / Full-View / Transparent HUD)          */
    /* ------------------------------------------------------------------------------------ */

    public void setMode(@NonNull Mode newMode) {
        if (mSidebarHost == null || mFullViewHost == null || mHudHost == null) return;
        if (newMode != Mode.CLOSED && !StudioAiConfig.isAiUiAvailable(mActivity)) {
            newMode = Mode.CLOSED;
        }
        stopHudLoadingAnimation();

        switch (newMode) {
            case CLOSED:
                mHudHost.setVisibility(View.GONE);
                if (mMode == Mode.FULLVIEW) {
                    cancelSidebarAnimator();
                    mFullViewHost.setVisibility(View.GONE);
                    mSidebarProgress = PROGRESS_CLOSED;
                    mMode = Mode.CLOSED;
                    if (mSplitDivider != null) mSplitDivider.setVisibility(View.GONE);
                    mSidebarHost.setVisibility(View.GONE);
                    hideKeyboard();
                    if (mActivity.getTerminalView() != null) mActivity.getTerminalView().requestFocus();
                    if (mOnStateChanged != null) mOnStateChanged.run();
                } else if (mSidebarProgress > 0.01f || mSidebarHost.getVisibility() == View.VISIBLE) {
                    mFullViewHost.setVisibility(View.GONE);
                    animateSidebarToProgress(PROGRESS_CLOSED);
                } else {
                    cancelSidebarAnimator();
                    mFullViewHost.setVisibility(View.GONE);
                    mSidebarProgress = PROGRESS_CLOSED;
                    mMode = Mode.CLOSED;
                    if (mSplitDivider != null) mSplitDivider.setVisibility(View.GONE);
                    mSidebarHost.setVisibility(View.GONE);
                    hideKeyboard();
                    if (mActivity.getTerminalView() != null) mActivity.getTerminalView().requestFocus();
                    if (mOnStateChanged != null) mOnStateChanged.run();
                }
                return;

            case SIDEBAR:
                // Slides smoothly to half screen from either Closed or Full-View
                if (mMode == Mode.FULLVIEW) {
                    mSidebarProgress = PROGRESS_FULL;
                    attachChatPanelToSidebarHost();
                    mSidebarHost.setVisibility(View.VISIBLE);
                    applySidebarProgress(PROGRESS_FULL);
                    mFullViewHost.setVisibility(View.GONE);
                }
                mHudHost.setVisibility(View.GONE);
                animateSidebarToProgress(PROGRESS_HALF);
                return;

            case FULLVIEW:
                // Smoothly expands to full screen if already open in SIDEBAR, otherwise opens directly
                mFullViewTransparent = false;
                if (mMode == Mode.SIDEBAR && mSidebarProgress > 0.01f) {
                    animateSidebarToProgress(PROGRESS_FULL);
                    return;
                }
                cancelSidebarAnimator();
                enterFullViewImmediate();
                break;

            case HUD:
                cancelSidebarAnimator();
                applySidebarProgress(PROGRESS_CLOSED);
                if (mSplitDivider != null) mSplitDivider.setVisibility(View.GONE);
                mSidebarHost.setVisibility(View.GONE);
                mFullViewHost.setVisibility(View.GONE);
                mMode = Mode.HUD;
                mHudHost.setVisibility(View.VISIBLE);
                mHudHost.setAlpha(0f);
                mHudHost.setTranslationY(-dp(16));
                mHudHost.animate().alpha(1f).translationY(0f).setDuration(170L).start();
                updateHudStageViews();
                break;
        }

        if (mOnStateChanged != null) mOnStateChanged.run();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Build Chat Panel (Sidebar & Full-View — strictly text-based Material 3 UI)           */
    /* ------------------------------------------------------------------------------------ */

    private void buildChatPanel() {
        mChatPanelRoot = new LinearLayout(mActivity);
        mChatPanelRoot.setOrientation(LinearLayout.VERTICAL);
        mChatPanelRoot.setClickable(true);

        // Header bar
        LinearLayout header = new LinearLayout(mActivity);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(12), dp(10), dp(10), dp(8));

        LinearLayout topRow = new LinearLayout(mActivity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(mActivity);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        mChatTitleTv = new TextView(mActivity);
        mChatTitleTv.setTextSize(15f);
        mChatTitleTv.setTypeface(Typeface.DEFAULT_BOLD);
        mChatTitleTv.setSingleLine(true);
        titleCol.addView(mChatTitleTv);

        mChatSubtitleTv = new TextView(mActivity);
        mChatSubtitleTv.setTextSize(10.5f);
        mChatSubtitleTv.setTextColor(0xFF9AA4B2);
        mChatSubtitleTv.setSingleLine(true);
        titleCol.addView(mChatSubtitleTv);

        topRow.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Action symbols: Transparency toggle, Full-View toggle, HUD drop-down
        mBtnTransparent = makeHeaderIcon(R.drawable.ic_ai_transparent, "Toggle Transparent / Solid", v -> {
            if (mMode == Mode.FULLVIEW) {
                mFullViewTransparent = !mFullViewTransparent;
                Toast.makeText(mActivity, mFullViewTransparent ? "AI View: Transparent" : "AI View: Solidified", Toast.LENGTH_SHORT).show();
            } else {
                mSidebarTransparent = !mSidebarTransparent;
                Toast.makeText(mActivity, mSidebarTransparent ? "AI Drawer: Transparent" : "AI Drawer: Solidified", Toast.LENGTH_SHORT).show();
            }
            applyChatSurfaceStyle();
        });
        topRow.addView(mBtnTransparent);

        mBtnFullView = makeHeaderIcon(R.drawable.ic_ai_fullscreen, "Toggle Full-View / Drawer", v -> {
            if (mMode == Mode.FULLVIEW) setMode(Mode.SIDEBAR);
            else setMode(Mode.FULLVIEW);
        });
        topRow.addView(mBtnFullView);

        mBtnHudMode = makeHeaderIcon(R.drawable.ic_ai_hud, "Switch to Transparent HUD Drop-Down", v -> openTransparentHudDropDown());
        topRow.addView(mBtnHudMode);

        header.addView(topRow);

        // Minimal text-only control bar (Models / Config, Clear, Close)
        LinearLayout textActionsRow = new LinearLayout(mActivity);
        textActionsRow.setOrientation(LinearLayout.HORIZONTAL);
        textActionsRow.setGravity(Gravity.CENTER_VERTICAL);
        textActionsRow.setPadding(0, dp(6), 0, 0);

        textActionsRow.addView(makeTextChip("Models / Config", v -> openSettingsDialog()));
        textActionsRow.addView(makeTextChip("Clear", v -> {
            mHistory.clear();
            renderChatHistory();
        }));
        textActionsRow.addView(makeTextChip("Close", v -> setMode(Mode.CLOSED)));

        header.addView(textActionsRow);
        mChatPanelRoot.addView(header);

        mHeaderSep = new View(mActivity);
        mChatPanelRoot.addView(mHeaderSep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        // Pinnable AI Copilot Suggestion Banner (shown when Copilot has an error fix or contextual tip)
        mCopilotBannerContainer = new LinearLayout(mActivity);
        mCopilotBannerContainer.setOrientation(LinearLayout.VERTICAL);
        mCopilotBannerContainer.setVisibility(View.GONE);
        mChatPanelRoot.addView(mCopilotBannerContainer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Message list
        mChatScroll = new ScrollView(mActivity);
        mChatScroll.setFillViewport(true);
        mChatMessagesContainer = new LinearLayout(mActivity);
        mChatMessagesContainer.setOrientation(LinearLayout.VERTICAL);
        mChatMessagesContainer.setPadding(dp(10), dp(10), dp(10), dp(10));
        mChatScroll.addView(mChatMessagesContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mChatPanelRoot.addView(mChatScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mInputSep = new View(mActivity);
        mChatPanelRoot.addView(mInputSep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        // Input bar (strictly text-only)
        LinearLayout inputRow = new LinearLayout(mActivity);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        inputRow.setPadding(dp(8), dp(6), dp(8), dp(8));

        mChatInput = new EditText(mActivity);
        mChatInput.setTextColor(0xFFECEFF1);
        mChatInput.setHintTextColor(0xFF8A94A6);
        mChatInput.setTextSize(13f);
        mChatInput.setMaxLines(4);
        mChatInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        mChatInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        mChatInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        mChatInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                submitPromptFromChat();
                return true;
            }
            return false;
        });
        inputRow.addView(mChatInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mChatSendBtn = new TextView(mActivity);
        mChatSendBtn.setText("Send");
        mChatSendBtn.setTextSize(12.5f);
        mChatSendBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mChatSendBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        mChatSendBtn.setOnClickListener(v -> {
            if (mRequestInFlight) {
                interruptActiveRequest();
            } else {
                submitPromptFromChat();
            }
        });
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sendLp.leftMargin = dp(6);
        inputRow.addView(mChatSendBtn, sendLp);

        mChatPanelRoot.addView(inputRow);
        renderChatHistory();
        updateSendStopButtonUi();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Build Transparent HUD Drop-Down (Input -> Loading... -> Dynamically Growing Output)  */
    /* ------------------------------------------------------------------------------------ */

    private void buildHudDropDown() {
        mHudCard = new LinearLayout(mActivity);
        mHudCard.setOrientation(LinearLayout.VERTICAL);
        mHudCard.setPadding(0, 0, 0, 0);
        mHudCard.setClickable(true);

        // Bold top outer accent line that fades out cleanly at both ends
        mHudTopLine = new View(mActivity);
        mHudCard.addView(mHudTopLine, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        LinearLayout hudBody = new LinearLayout(mActivity);
        hudBody.setOrientation(LinearLayout.VERTICAL);
        hudBody.setPadding(dp(14), dp(10), dp(14), dp(10));
        mHudCard.addView(hudBody, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Stage 1: ONLY a clean transparent text input box
        mHudInputRow = new LinearLayout(mActivity);
        mHudInputRow.setOrientation(LinearLayout.HORIZONTAL);
        mHudInputRow.setGravity(Gravity.CENTER_VERTICAL);

        mHudInput = new EditText(mActivity);
        mHudInput.setBackground(null);
        mHudInput.setTextColor(0xFFECEFF1);
        mHudInput.setHintTextColor(0xAAECEFF1);
        mHudInput.setTextSize(14f);
        mHudInput.setSingleLine(true);
        mHudInput.setImeOptions(EditorInfo.IME_ACTION_SEND);
        mHudInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        mHudInput.setPadding(dp(4), dp(4), dp(8), dp(4));
        mHudInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN)) {
                String prompt = mHudInput.getText() != null ? mHudInput.getText().toString().trim() : "";
                if (!prompt.isEmpty()) submitPromptFromHud(prompt);
                return true;
            }
            return false;
        });
        mHudInputRow.addView(mHudInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mHudSendBtn = new TextView(mActivity);
        mHudSendBtn.setText("Send");
        mHudSendBtn.setTextSize(13f);
        mHudSendBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mHudSendBtn.setPadding(dp(10), dp(6), dp(6), dp(6));
        mHudSendBtn.setOnClickListener(v -> {
            String prompt = mHudInput.getText() != null ? mHudInput.getText().toString().trim() : "";
            if (!prompt.isEmpty()) submitPromptFromHud(prompt);
        });
        mHudInputRow.addView(mHudSendBtn);

        TextView hudCloseEarly = new TextView(mActivity);
        hudCloseEarly.setText("Close");
        hudCloseEarly.setTextColor(0xFF9AA4B2);
        hudCloseEarly.setTextSize(12f);
        hudCloseEarly.setPadding(dp(8), dp(6), dp(2), dp(6));
        hudCloseEarly.setOnClickListener(v -> setMode(Mode.CLOSED));
        mHudInputRow.addView(hudCloseEarly);

        hudBody.addView(mHudInputRow);

        // Stage 2: Animated "Loading..." with bouncing dots
        mHudLoadingRow = new LinearLayout(mActivity);
        mHudLoadingRow.setOrientation(LinearLayout.HORIZONTAL);
        mHudLoadingRow.setGravity(Gravity.CENTER);
        mHudLoadingRow.setPadding(dp(8), dp(12), dp(8), dp(12));
        mHudLoadingRow.setVisibility(View.GONE);

        TextView loadingWord = new TextView(mActivity);
        loadingWord.setText("Loading");
        loadingWord.setTextSize(18f);
        loadingWord.setTypeface(Typeface.DEFAULT_BOLD);
        loadingWord.setTag("hud_loading_accent");
        mHudLoadingRow.addView(loadingWord);

        for (int i = 0; i < 3; i++) {
            TextView dot = new TextView(mActivity);
            dot.setText(".");
            dot.setTextSize(20f);
            dot.setTypeface(Typeface.DEFAULT_BOLD);
            dot.setTag("hud_loading_accent");
            mHudLoadingDots[i] = dot;
            mHudLoadingRow.addView(dot);
        }
        mHudLoadingStopBtn = makeTextChip("Stop", v -> interruptActiveRequest());
        mHudLoadingStopBtn.setTextColor(0xFFFFFFFF);
        GradientDrawable stopChipBg = new GradientDrawable();
        stopChipBg.setColor(0xFFDC3545);
        stopChipBg.setCornerRadius(dp(12));
        mHudLoadingStopBtn.setBackground(stopChipBg);
        LinearLayout.LayoutParams lStopLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lStopLp.leftMargin = dp(14);
        mHudLoadingRow.addView(mHudLoadingStopBtn, lStopLp);
        hudBody.addView(mHudLoadingRow);

        // Stage 3: Transparent output box that grows dynamically with the AI output size
        mHudOutputBox = new LinearLayout(mActivity);
        mHudOutputBox.setOrientation(LinearLayout.VERTICAL);
        mHudOutputBox.setVisibility(View.GONE);

        mHudOutputScroll = new ScrollView(mActivity);
        mHudOutputText = new TextView(mActivity);
        mHudOutputText.setTextColor(0xFFECEFF1);
        mHudOutputText.setTextSize(13.5f);
        mHudOutputText.setTextIsSelectable(true);
        mHudOutputText.setLineSpacing(dp(2), 1.05f);
        mHudOutputScroll.addView(mHudOutputText, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mHudOutputBox.addView(mHudOutputScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout hudActions = new LinearLayout(mActivity);
        hudActions.setOrientation(LinearLayout.HORIZONTAL);
        hudActions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        hudActions.setPadding(0, dp(8), 0, 0);

        mHudStopBtn = makeTextChip("Stop", v -> interruptActiveRequest());
        mHudStopBtn.setTextColor(0xFFFFFFFF);
        GradientDrawable hudStopBg = new GradientDrawable();
        hudStopBg.setColor(0xFFDC3545);
        hudStopBg.setCornerRadius(dp(12));
        mHudStopBtn.setBackground(hudStopBg);
        mHudStopBtn.setVisibility(View.GONE);
        hudActions.addView(mHudStopBtn);

        hudActions.addView(makeTextChip("Ask", v -> {
            if (mRequestInFlight) interruptActiveRequest();
            mHudStage = HudStage.INPUT;
            updateHudStageViews();
            mHudInput.setText("");
            mHudInput.requestFocus();
            showKeyboard(mHudInput);
        }));
        hudActions.addView(makeTextChip("Copy", v -> {
            if (mLastHudResponse != null) copyToClipboard(mLastHudResponse);
        }));
        mHudRunBtn = makeTextChip("Run", v -> {
            if (mLastHudResponse != null) {
                String cmd = StudioLlamaBackend.extractFirstShellCommand(mLastHudResponse);
                if (cmd != null) sendCommandToTerminal(cmd);
            }
        });
        mHudRunBtn.setVisibility(View.GONE);
        hudActions.addView(mHudRunBtn);
        hudActions.addView(makeTextChip("Sidebar", v -> setMode(Mode.SIDEBAR)));
        hudActions.addView(makeTextChip("Close", v -> setMode(Mode.CLOSED)));

        mHudOutputBox.addView(hudActions);
        hudBody.addView(mHudOutputBox);

        // Subtle swipe-up pill cue at the bottom of the Transparent HUD box
        mHudSwipeHandle = new View(mActivity);
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(36), dp(3));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.bottomMargin = dp(5);
        mHudCard.addView(mHudSwipeHandle, handleLp);

        // Bold bottom outer accent line that fades out cleanly at both ends
        mHudBottomLine = new View(mActivity);
        mHudCard.addView(mHudBottomLine, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));

        if (mHudHost != null) {
            mHudHost.removeAllViews();
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(12), dp(4), dp(12), dp(8));
            mHudHost.addView(mHudCard, lp);
        }
    }

    private void updateHudStageViews() {
        if (mHudInputRow == null || mHudLoadingRow == null || mHudOutputBox == null) return;
        mHudInputRow.setVisibility(mHudStage == HudStage.INPUT ? View.VISIBLE : View.GONE);
        mHudLoadingRow.setVisibility(mHudStage == HudStage.LOADING ? View.VISIBLE : View.GONE);
        mHudOutputBox.setVisibility(mHudStage == HudStage.OUTPUT ? View.VISIBLE : View.GONE);

        if (mHudStage == HudStage.LOADING) {
            startHudLoadingAnimation();
        } else {
            stopHudLoadingAnimation();
        }
        clampHudOutputMaxHeight();
    }

    /** Dynamically wraps the HUD response height to content, capping cleanly at 55% screen height. */
    private void clampHudOutputMaxHeight() {
        if (mHudOutputScroll == null || mHudOutputText == null) return;
        mHudOutputScroll.post(() -> {
            int maxH = (int) (mActivity.getResources().getDisplayMetrics().heightPixels * 0.52f);
            mHudOutputText.measure(
                View.MeasureSpec.makeMeasureSpec(Math.max(1, mHudOutputScroll.getWidth()), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            );
            int desired = mHudOutputText.getMeasuredHeight() + dp(8);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) mHudOutputScroll.getLayoutParams();
            lp.height = desired > maxH ? maxH : ViewGroup.LayoutParams.WRAP_CONTENT;
            mHudOutputScroll.setLayoutParams(lp);
        });
    }

    private void startHudLoadingAnimation() {
        if (mHudLoadingAnimating) return;
        mHudLoadingAnimating = true;
        runHudDotWave();
    }

    private void stopHudLoadingAnimation() {
        mHudLoadingAnimating = false;
        if (mHudLoadingAnim != null) {
            mHudLoadingAnim.cancel();
            mHudLoadingAnim = null;
        }
        for (TextView dot : mHudLoadingDots) {
            if (dot != null) dot.setTranslationY(0f);
        }
    }

    private void runHudDotWave() {
        if (!mHudLoadingAnimating || mHudStage != HudStage.LOADING) return;
        float jump = -dp(7);
        List<Animator> anims = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            TextView dot = mHudLoadingDots[i];
            if (dot == null) continue;
            ObjectAnimator up = ObjectAnimator.ofFloat(dot, View.TRANSLATION_Y, 0f, jump);
            up.setDuration(170L);
            up.setInterpolator(new DecelerateInterpolator());
            ObjectAnimator down = ObjectAnimator.ofFloat(dot, View.TRANSLATION_Y, jump, 0f);
            down.setDuration(170L);
            down.setInterpolator(new AccelerateInterpolator());
            AnimatorSet single = new AnimatorSet();
            single.playSequentially(up, down);
            single.setStartDelay(i * 130L);
            anims.add(single);
        }
        mHudLoadingAnim = new AnimatorSet();
        mHudLoadingAnim.playTogether(anims);
        mHudLoadingAnim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mHudLoadingAnimating) mMain.postDelayed(StudioAiPanelController.this::runHudDotWave, 200L);
            }
        });
        mHudLoadingAnim.start();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Prompt Dispatch & Streaming Responses                                                */
    /* ------------------------------------------------------------------------------------ */

    private boolean handleVaultWakeWordIfMatched(@NonNull String prompt, boolean fromHud) {
        // 1. Check manually-armed Panic Self-Destruct wake word FIRST (never send to LLM or save to history)
        if (NativeSecretSafeStore.matchesArmedPanicWakeWord(mActivity, prompt)) {
            NativeSecretSafeStore.executePanicSelfDestruct(mActivity);
            mHistory.clear();
            String msg = "Secret Vault self-destruct executed. All encrypted vault items, keys, PINs, and locks have been permanently shredded.";
            if (fromHud) {
                mLastHudResponse = msg;
                mHudStage = HudStage.OUTPUT;
                updateHudStageViews();
                if (mHudOutputText != null) mHudOutputText.setText(msg);
                clampHudOutputMaxHeight();
            } else {
                mHistory.add(new StudioLlamaBackend.ChatMessage("assistant", msg));
                renderChatHistory();
                scrollChatToBottom();
            }
            Toast.makeText(mActivity, "Vault self-destruct completed", Toast.LENGTH_LONG).show();
            return true;
        }

        // 2. Check AI Backup Passcode (Recovery wake word): strips Vault PIN, biometric lock & App Lock
        if (NativeSecretSafeStore.matchesAiRecoveryWakeWord(mActivity, prompt)) {
            NativeSecretSafeStore.executeAiRecoveryUnlock(mActivity);
            String msg = "Recovery accepted: Vault Master PIN, biometric lock, per-file PINs, and App Lock have been removed.";
            if (fromHud) {
                mLastHudResponse = msg;
                mHudStage = HudStage.OUTPUT;
                updateHudStageViews();
                if (mHudOutputText != null) mHudOutputText.setText(msg);
                clampHudOutputMaxHeight();
            } else {
                mHistory.add(new StudioLlamaBackend.ChatMessage("assistant", msg));
                renderChatHistory();
                scrollChatToBottom();
            }
            Toast.makeText(mActivity, "Vault PIN & biometric locks removed", Toast.LENGTH_LONG).show();
            return true;
        }
        return false;
    }

    /** Immediately interrupts an in-flight AI response in Sidebar, Full-View, or Transparent HUD. */
    public void interruptActiveRequest() {
        if (!mRequestInFlight) return;
        mActiveChatTurnId++;
        mRequestInFlight = false;
        StudioLlamaBackend.getInstance().cancelActiveRequest();
        stopHudLoadingAnimation();

        StudioLlamaBackend.ChatMessage activeMsg = mActiveAssistantMsg;
        mActiveAssistantMsg = null;
        if (activeMsg != null) {
            String cur = activeMsg.content != null ? activeMsg.content.trim() : "";
            if (cur.isEmpty() || "Loading…".equals(cur)) {
                activeMsg.content = "[Stopped by user]";
            } else if (!cur.endsWith("[Stopped]")) {
                activeMsg.content = cur + "\n\n[Stopped]";
            }
            mLastHudResponse = activeMsg.content;
        }

        if (mMode == Mode.HUD) {
            mHudStage = HudStage.OUTPUT;
            updateHudStageViews();
            if (mHudOutputText != null && mLastHudResponse != null) {
                mHudOutputText.setText(mLastHudResponse);
            }
            if (mHudRunBtn != null && mLastHudResponse != null) {
                mHudRunBtn.setVisibility(
                    StudioLlamaBackend.extractFirstShellCommand(mLastHudResponse) != null ? View.VISIBLE : View.GONE);
            }
            clampHudOutputMaxHeight();
        }
        updateSendStopButtonUi();
        renderChatHistory();
        scrollChatToBottom();
        Toast.makeText(mActivity, "AI response stopped", Toast.LENGTH_SHORT).show();
    }

    private void updateSendStopButtonUi() {
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        if (mChatSendBtn != null) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(12));
            if (mRequestInFlight) {
                mChatSendBtn.setText("Stop");
                mChatSendBtn.setContentDescription("Stop AI response");
                mChatSendBtn.setTextColor(0xFFFFFFFF);
                bg.setColor(0xFFDC3545);
            } else {
                mChatSendBtn.setText("Send");
                mChatSendBtn.setContentDescription("Send message");
                mChatSendBtn.setTextColor(palette.onContainer);
                bg.setColor(palette.primary);
            }
            mChatSendBtn.setBackground(bg);
        }
        if (mHudStopBtn != null) {
            mHudStopBtn.setVisibility(mRequestInFlight ? View.VISIBLE : View.GONE);
        }
    }

    private void submitPromptFromChat() {
        if (mRequestInFlight || mChatInput == null) return;
        String prompt = mChatInput.getText() != null ? mChatInput.getText().toString().trim() : "";
        if (prompt.isEmpty()) return;
        mChatInput.setText("");

        if (handleVaultWakeWordIfMatched(prompt, false)) return;

        mRequestInFlight = true;
        final long turnId = ++mActiveChatTurnId;
        List<StudioLlamaBackend.ChatMessage> priorHistory = new ArrayList<>(mHistory);
        mHistory.add(new StudioLlamaBackend.ChatMessage("user", prompt));
        StudioLlamaBackend.ChatMessage assistantMsg = new StudioLlamaBackend.ChatMessage("assistant", "Loading…");
        mActiveAssistantMsg = assistantMsg;
        mHistory.add(assistantMsg);
        updateSendStopButtonUi();
        renderChatHistory();
        scrollChatToBottom();

        String liveCtx = (mContextProvider != null && StudioAiConfig.isAiFeaturesEnabled(mActivity))
            ? mContextProvider.getLiveTerminalContext() : null;
        StudioLlamaBackend.StreamCallback chatCallback = new StudioLlamaBackend.StreamCallback() {
            @Override
            public void onToken(@NonNull String delta, @NonNull String fullSoFar) {
                if (turnId != mActiveChatTurnId) return;
                assistantMsg.content = fullSoFar;
                updateLastAssistantBubble(fullSoFar);
                scrollChatToBottom();
            }

            @Override
            public void onComplete(@NonNull String fullResponse) {
                if (turnId != mActiveChatTurnId) return;
                mRequestInFlight = false;
                mActiveAssistantMsg = null;
                assistantMsg.content = fullResponse;
                updateSendStopButtonUi();
                renderChatHistory();
                scrollChatToBottom();
            }

            @Override
            public void onError(@NonNull String errorMessage) {
                if (turnId != mActiveChatTurnId) return;
                mRequestInFlight = false;
                mActiveAssistantMsg = null;
                assistantMsg.content = errorMessage;
                updateSendStopButtonUi();
                renderChatHistory();
                scrollChatToBottom();
            }
        };
        dispatchPromptWithOptionalHealthAudit(priorHistory, prompt, liveCtx, turnId, assistantMsg, false, chatCallback);
    }

    private void dispatchPromptWithOptionalHealthAudit(@NonNull List<StudioLlamaBackend.ChatMessage> priorHistory,
                                                       @NonNull String prompt,
                                                       @Nullable String baseLiveCtx,
                                                       long turnId,
                                                       @NonNull StudioLlamaBackend.ChatMessage assistantMsg,
                                                       boolean isHud,
                                                       @NonNull StudioLlamaBackend.StreamCallback callback) {
        if (!StudioAiHealthMonitor.isHealthReportRequest(prompt)) {
            StudioLlamaBackend.getInstance().sendChatStreaming(mActivity, priorHistory, prompt, baseLiveCtx, callback);
            return;
        }
        if (!isHud) {
            assistantMsg.content = "Running global AI Health Audit across all modules…";
            updateLastAssistantBubble(assistantMsg.content);
        }
        StudioAiHealthMonitor.runGlobalAuditAsync(
            mActivity,
            StudioAiHealthMonitor.isAutoFixEnabled(mActivity),
            report -> {
                if (turnId != mActiveChatTurnId) return;
                String structured = report.toStructuredReportText();
                if (!StudioAiConfig.isAiLoadedAndReady(mActivity)) {
                    callback.onComplete(structured
                        + "\n\n(No AI model/key loaded yet — configure Local llama.cpp, a Local AI Server, or Cloud AI for AI-synthesized health summaries.)");
                    return;
                }
                StringBuilder ctx = new StringBuilder();
                if (baseLiveCtx != null && !baseLiveCtx.isEmpty()) {
                    ctx.append(baseLiveCtx).append("\n\n");
                }
                ctx.append("FRESH LIVE GLOBAL APP HEALTH AUDIT (report these factual findings concisely to the user, "
                    + "highlighting overall score, auto-fixes already applied, and exact steps for any warnings/errors):\n");
                ctx.append(structured);
                StudioLlamaBackend.getInstance().sendChatStreaming(
                    mActivity, priorHistory, prompt, ctx.toString(), callback);
            });
    }

    /** Displays a pinned Copilot suggestion/error-fix card at the top of Atlas chat. */
    public void showCopilotSuggestionBanner(@NonNull String badge,
                                            @NonNull String summary,
                                            @Nullable String suggestedCommand,
                                            @Nullable Runnable onDismissed) {
        if (mCopilotBannerContainer == null) return;
        mMain.post(() -> {
            mCopilotBannerContainer.removeAllViews();
            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);

            LinearLayout card = new LinearLayout(mActivity);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(10), dp(8), dp(10), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xDD192028);
            bg.setCornerRadius(dp(10));
            bg.setStroke(dp(1), (palette.primary & 0x00FFFFFF) | 0x99000000);
            card.setBackground(bg);
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cardLp.setMargins(dp(8), dp(8), dp(8), dp(2));
            card.setLayoutParams(cardLp);

            LinearLayout top = new LinearLayout(mActivity);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            TextView badgeTv = new TextView(mActivity);
            badgeTv.setText(badge);
            badgeTv.setTextSize(10.5f);
            badgeTv.setTypeface(Typeface.DEFAULT_BOLD);
            badgeTv.setTextColor(palette.primaryLight);
            top.addView(badgeTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView closeTv = new TextView(mActivity);
            closeTv.setText("✕");
            closeTv.setTextSize(12f);
            closeTv.setTextColor(0xFF9AA4B2);
            closeTv.setPadding(dp(6), dp(2), dp(4), dp(2));
            closeTv.setOnClickListener(v -> {
                clearCopilotSuggestionBanner();
                if (onDismissed != null) onDismissed.run();
            });
            top.addView(closeTv);
            card.addView(top);

            TextView bodyTv = new TextView(mActivity);
            bodyTv.setText(summary);
            bodyTv.setTextSize(12f);
            bodyTv.setTextColor(0xFFECEFF1);
            bodyTv.setPadding(0, dp(3), 0, dp(5));
            card.addView(bodyTv);

            if (suggestedCommand != null && !suggestedCommand.trim().isEmpty()) {
                TextView cmdTv = new TextView(mActivity);
                cmdTv.setText("$ " + suggestedCommand.trim());
                cmdTv.setTypeface(Typeface.MONOSPACE);
                cmdTv.setTextSize(11.5f);
                cmdTv.setTextColor(palette.primaryLight);
                cmdTv.setPadding(dp(8), dp(5), dp(8), dp(5));
                GradientDrawable cmdBg = new GradientDrawable();
                cmdBg.setColor(0xFF101317);
                cmdBg.setCornerRadius(dp(6));
                cmdTv.setBackground(cmdBg);
                card.addView(cmdTv);
            }

            LinearLayout actions = new LinearLayout(mActivity);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setPadding(0, dp(6), 0, 0);
            if (suggestedCommand != null && !suggestedCommand.trim().isEmpty()) {
                final String cmd = suggestedCommand.trim();
                actions.addView(makeTextChip("Run", v -> {
                    sendCommandToTerminal(cmd);
                    clearCopilotSuggestionBanner();
                    if (onDismissed != null) onDismissed.run();
                }));
                actions.addView(makeTextChip("Insert", v -> {
                    insertCommandIntoTerminal(cmd);
                    clearCopilotSuggestionBanner();
                    if (onDismissed != null) onDismissed.run();
                }));
            }
            actions.addView(makeTextChip("Explain", v -> {
                clearCopilotSuggestionBanner();
                if (onDismissed != null) onDismissed.run();
                if (mChatInput != null) {
                    mChatInput.setText("Explain and help fix: " + summary
                        + (suggestedCommand != null ? " (suggested: " + suggestedCommand + ")" : ""));
                    submitPromptFromChat();
                }
            }));
            card.addView(actions);

            mCopilotBannerContainer.addView(card);
            mCopilotBannerContainer.setVisibility(View.VISIBLE);
            StudioFontHelper.applyGlobalFont(mActivity, card);
        });
    }

    public void clearCopilotSuggestionBanner() {
        if (mCopilotBannerContainer == null) return;
        mMain.post(() -> {
            mCopilotBannerContainer.removeAllViews();
            mCopilotBannerContainer.setVisibility(View.GONE);
        });
    }

    public void insertCommandIntoTerminal(@NonNull String command) {
        try {
            TerminalSession session = mActivity.getCurrentSession();
            if (session != null && session.isRunning()) {
                session.write(command);
                Toast.makeText(mActivity, "Inserted command into prompt", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {}
    }

    private void submitPromptFromHud(@NonNull String prompt) {
        if (mRequestInFlight) return;
        hideKeyboard();
        if (handleVaultWakeWordIfMatched(prompt, true)) return;
        mRequestInFlight = true;
        final long turnId = ++mActiveChatTurnId;
        mLastHudResponse = null;
        mHudStage = HudStage.LOADING;
        updateHudStageViews();

        List<StudioLlamaBackend.ChatMessage> priorHistory = new ArrayList<>(mHistory);
        mHistory.add(new StudioLlamaBackend.ChatMessage("user", prompt));
        StudioLlamaBackend.ChatMessage assistantMsg = new StudioLlamaBackend.ChatMessage("assistant", "");
        mActiveAssistantMsg = assistantMsg;
        mHistory.add(assistantMsg);
        updateSendStopButtonUi();

        String liveCtx = (mContextProvider != null && StudioAiConfig.isAiFeaturesEnabled(mActivity))
            ? mContextProvider.getLiveTerminalContext() : null;
        StudioLlamaBackend.StreamCallback hudCallback = new StudioLlamaBackend.StreamCallback() {
            @Override
            public void onToken(@NonNull String delta, @NonNull String fullSoFar) {
                if (turnId != mActiveChatTurnId) return;
                assistantMsg.content = fullSoFar;
                mLastHudResponse = fullSoFar;
                if (mHudStage != HudStage.OUTPUT) {
                    mHudStage = HudStage.OUTPUT;
                    updateHudStageViews();
                }
                if (mHudOutputText != null) mHudOutputText.setText(fullSoFar);
                clampHudOutputMaxHeight();
            }

            @Override
            public void onComplete(@NonNull String fullResponse) {
                if (turnId != mActiveChatTurnId) return;
                mRequestInFlight = false;
                mActiveAssistantMsg = null;
                assistantMsg.content = fullResponse;
                mLastHudResponse = fullResponse;
                mHudStage = HudStage.OUTPUT;
                updateSendStopButtonUi();
                updateHudStageViews();
                if (mHudOutputText != null) mHudOutputText.setText(fullResponse);
                if (mHudRunBtn != null) {
                    mHudRunBtn.setVisibility(
                        StudioLlamaBackend.extractFirstShellCommand(fullResponse) != null ? View.VISIBLE : View.GONE);
                }
                clampHudOutputMaxHeight();
                renderChatHistory();
            }

            @Override
            public void onError(@NonNull String errorMessage) {
                if (turnId != mActiveChatTurnId) return;
                mRequestInFlight = false;
                mActiveAssistantMsg = null;
                assistantMsg.content = errorMessage;
                mLastHudResponse = errorMessage;
                mHudStage = HudStage.OUTPUT;
                updateSendStopButtonUi();
                updateHudStageViews();
                if (mHudOutputText != null) mHudOutputText.setText(errorMessage);
                if (mHudRunBtn != null) mHudRunBtn.setVisibility(View.GONE);
                clampHudOutputMaxHeight();
                renderChatHistory();
            }
        };
        dispatchPromptWithOptionalHealthAudit(priorHistory, prompt, liveCtx, turnId, assistantMsg, true, hudCallback);
    }

    /* ------------------------------------------------------------------------------------ */
    /* Chat Message Rendering (Strictly Text-Only)                                          */
    /* ------------------------------------------------------------------------------------ */

    @Nullable private TextView mLastAssistantTextView;

    private void updateLastAssistantBubble(@NonNull String text) {
        if (mLastAssistantTextView != null) {
            mLastAssistantTextView.setText(text);
        } else {
            renderChatHistory();
        }
    }

    private void renderChatHistory() {
        if (mChatMessagesContainer == null) return;
        mChatMessagesContainer.removeAllViews();
        mLastAssistantTextView = null;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);

        if (mHistory.isEmpty()) {
            TextView empty = new TextView(mActivity);
            empty.setText(StudioAiConfig.getAiName(mActivity) + " ready.\n\n"
                + "• Backend: " + StudioAiConfig.getActiveModelDisplayLabel(mActivity) + "\n"
                + "• Swipe in from the right to slide open alongside your live terminal, swipe right to dismiss, or swipe down from the header bottom for Transparent HUD (swipe up to dismiss).\n"
                + "• Tap 'Models / Config' above to manage LLama, download coding GGUFs, configure Cloud modules, or edit AI instructions.");
            empty.setTextColor(0xFF9AA4B2);
            empty.setTextSize(12.5f);
            empty.setPadding(dp(8), dp(14), dp(8), dp(10));
            mChatMessagesContainer.addView(empty);
            StudioFontHelper.applyGlobalFont(mActivity, mChatMessagesContainer);
            return;
        }

        for (int i = 0; i < mHistory.size(); i++) {
            StudioLlamaBackend.ChatMessage msg = mHistory.get(i);
            boolean isUser = "user".equals(msg.role);

            LinearLayout bubble = new LinearLayout(mActivity);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(dp(11), dp(8), dp(11), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(14));
            if (isUser) {
                bg.setColor((palette.container & 0x00FFFFFF) | 0xD8000000);
                bg.setStroke(dp(3), palette.primary);
            } else {
                bg.setColor(0xB81D232A);
                bg.setStroke(dp(2), (palette.primary & 0x00FFFFFF) | 0xAA000000);
            }
            bubble.setBackground(bg);

            TextView roleTv = new TextView(mActivity);
            roleTv.setText(isUser ? "You" : StudioAiConfig.getAiName(mActivity));
            roleTv.setTextColor(isUser ? palette.primaryLight : palette.primary);
            roleTv.setTextSize(10.5f);
            roleTv.setTypeface(Typeface.DEFAULT_BOLD);
            bubble.addView(roleTv);

            TextView contentTv = new TextView(mActivity);
            contentTv.setText(msg.content);
            contentTv.setTextColor(0xFFECEFF1);
            contentTv.setTextSize(13f);
            contentTv.setTextIsSelectable(true);
            contentTv.setPadding(0, dp(3), 0, 0);
            bubble.addView(contentTv);
            if (!isUser && i == mHistory.size() - 1) {
                mLastAssistantTextView = contentTv;
            }

            if (!isUser && !msg.content.equals("Loading…")) {
                LinearLayout row = new LinearLayout(mActivity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.END);
                row.setPadding(0, dp(6), 0, 0);

                row.addView(makeTextChip("Copy", v -> copyToClipboard(msg.content)));
                String cmd = StudioLlamaBackend.extractFirstShellCommand(msg.content);
                if (cmd != null) {
                    row.addView(makeTextChip("Run in Terminal", v -> sendCommandToTerminal(cmd)));
                }
                bubble.addView(row);
            }

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            if (isUser) lp.leftMargin = dp(18);
            else lp.rightMargin = dp(10);
            mChatMessagesContainer.addView(bubble, lp);
        }
        StudioFontHelper.applyGlobalFont(mActivity, mChatMessagesContainer);
    }

    private void scrollChatToBottom() {
        if (mChatScroll != null) {
            mChatScroll.post(() -> mChatScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* Styling & Material 3 Theme Adaptation                                                */
    /* ------------------------------------------------------------------------------------ */

    public void applyTheme() {
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);

        // Bold, thick theme-colored divider lines that fade/disappear at the ends
        if (mSplitDivider != null) {
            mSplitDivider.setBackground(new FadingLineDrawable(palette.primary, true));
        }
        if (mHeaderSep != null) {
            mHeaderSep.setBackground(new FadingLineDrawable(palette.primary, false));
        }
        if (mInputSep != null) {
            mInputSep.setBackground(new FadingLineDrawable(palette.primary, false));
        }
        if (mHudTopLine != null) {
            mHudTopLine.setBackground(new FadingLineDrawable(palette.primary, false));
        }
        if (mHudBottomLine != null) {
            mHudBottomLine.setBackground(new FadingLineDrawable(palette.primary, false));
        }
        if (mHudSwipeHandle != null) {
            GradientDrawable pill = new GradientDrawable();
            pill.setColor((palette.primary & 0x00FFFFFF) | 0x88000000);
            pill.setCornerRadius(dp(4));
            mHudSwipeHandle.setBackground(pill);
        }

        if (mChatTitleTv != null) mChatTitleTv.setTextColor(palette.primary);
        updateSendStopButtonUi();
        if (mChatInput != null) {
            GradientDrawable inBg = new GradientDrawable();
            inBg.setColor(0xAA1D232A);
            inBg.setCornerRadius(dp(12));
            inBg.setStroke(dp(3), palette.primary);
            mChatInput.setBackground(inBg);
        }

        if (mHudCard != null) {
            GradientDrawable hudBg = new GradientDrawable();
            hudBg.setColor(0xC8121417); // Transparent charcoal HUD with bold fading outer lines
            hudBg.setCornerRadius(dp(16));
            mHudCard.setBackground(hudBg);
        }
        if (mHudSendBtn != null) mHudSendBtn.setTextColor(palette.primary);
        if (mHudLoadingRow != null) {
            for (int i = 0; i < mHudLoadingRow.getChildCount(); i++) {
                View child = mHudLoadingRow.getChildAt(i);
                if (child instanceof TextView && "hud_loading_accent".equals(child.getTag())) {
                    ((TextView) child).setTextColor(palette.primary);
                }
            }
        }

        applyChatSurfaceStyle();
        refreshHeaderLabels();

        if (mChatPanelRoot != null) StudioFontHelper.applyGlobalFont(mActivity, mChatPanelRoot);
        if (mHudCard != null) StudioFontHelper.applyGlobalFont(mActivity, mHudCard);
    }

    private void applyChatSurfaceStyle() {
        if (mChatPanelRoot == null) return;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        boolean inFullView = (mMode == Mode.FULLVIEW);
        boolean transparent = inFullView ? mFullViewTransparent : mSidebarTransparent;

        if (inFullView) {
            mChatPanelRoot.setBackgroundColor(transparent ? 0xCC121417 : 0xFF121417);
        } else {
            // Original transparent split sidebar aesthetic alongside the live terminal
            mChatPanelRoot.setBackgroundColor(transparent ? 0x99121417 : 0xFF121417);
        }

        if (mBtnTransparent != null) {
            ImageViewCompat.setImageTintList(mBtnTransparent,
                ColorStateList.valueOf(transparent ? palette.primary : 0xFFECEFF1));
        }
        if (mBtnFullView != null) {
            ImageViewCompat.setImageTintList(mBtnFullView,
                ColorStateList.valueOf(mMode == Mode.FULLVIEW ? palette.primary : 0xFFECEFF1));
        }
        if (mBtnHudMode != null) {
            ImageViewCompat.setImageTintList(mBtnHudMode, ColorStateList.valueOf(0xFFECEFF1));
        }
    }

    private void refreshHeaderLabels() {
        String name = StudioAiConfig.getAiName(mActivity);
        if (mChatTitleTv != null) mChatTitleTv.setText(name);
        if (mChatSubtitleTv != null) mChatSubtitleTv.setText(StudioAiConfig.getActiveModelDisplayLabel(mActivity));
        if (mChatInput != null) mChatInput.setHint("Message " + name + "…");
        if (mHudInput != null) mHudInput.setHint("Ask " + name + "…");
        if (mHistory.isEmpty()) renderChatHistory();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Helpers                                                                              */
    /* ------------------------------------------------------------------------------------ */

    private ImageView makeHeaderIcon(int resId, @NonNull String desc, @NonNull View.OnClickListener listener) {
        ImageView iv = new ImageView(mActivity);
        iv.setImageResource(resId);
        iv.setContentDescription(desc);
        iv.setPadding(dp(5), dp(5), dp(5), dp(5));
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(28), dp(28));
        lp.leftMargin = dp(2);
        iv.setLayoutParams(lp);
        return iv;
    }

    private TextView makeTextChip(@NonNull String label, @NonNull View.OnClickListener listener) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextColor(0xFFECEFF1);
        tv.setTextSize(11f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(8), dp(4), dp(8), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x33FFFFFF);
        bg.setCornerRadius(dp(10));
        tv.setBackground(bg);
        tv.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void copyToClipboard(@NonNull String text) {
        try {
            ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(StudioAiConfig.getAiName(mActivity), text));
                Toast.makeText(mActivity, "Copied to clipboard", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {}
    }

    private void sendCommandToTerminal(@NonNull String command) {
        try {
            TerminalSession session = mActivity.getCurrentSession();
            if (session != null && session.isRunning()) {
                session.write(command + "\n");
                Toast.makeText(mActivity, "Sent command to terminal", Toast.LENGTH_SHORT).show();
                if (mMode == Mode.FULLVIEW || mMode == Mode.HUD) setMode(Mode.CLOSED);
            } else {
                Toast.makeText(mActivity, "No active terminal session", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(mActivity, "Failed sending command: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void showKeyboard(@NonNull View target) {
        target.post(() -> {
            try {
                InputMethodManager imm = (InputMethodManager) mActivity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT);
            } catch (Throwable ignored) {}
        });
    }

    private void hideKeyboard() {
        try {
            View focused = mActivity.getCurrentFocus();
            if (focused != null) {
                InputMethodManager imm = (InputMethodManager) mActivity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(focused.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {}
    }

    private int dp(int v) {
        return StudioThemeEngine.dpToPx(mActivity, v);
    }

    @NonNull
    private static String resolveDisplayName(@NonNull Context context, @NonNull Uri uri) {
        try (Cursor c = context.getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Throwable ignored) {}
        String last = uri.getLastPathSegment();
        return (last == null || last.trim().isEmpty()) ? "model.gguf" : last.trim();
    }

    /* ------------------------------------------------------------------------------------ */
    /* Fading Bold Accent Line Drawable (Outer Lines Disappear Smoothly at Both Ends)       */
    /* ------------------------------------------------------------------------------------ */

    private static final class FadingLineDrawable extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint mPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final int mColor;
        private final boolean mVertical;

        FadingLineDrawable(int color, boolean vertical) {
            this.mColor = color;
            this.mVertical = vertical;
        }

        @Override
        public void draw(@NonNull android.graphics.Canvas canvas) {
            android.graphics.Rect b = getBounds();
            if (b.isEmpty()) return;
            int transparent = mColor & 0x00FFFFFF;
            int[] colors = new int[] { transparent, mColor, mColor, transparent };
            float[] stops = new float[] { 0f, 0.16f, 0.84f, 1f };
            android.graphics.Shader shader = mVertical
                ? new android.graphics.LinearGradient(b.left, b.top, b.left, b.bottom, colors, stops, android.graphics.Shader.TileMode.CLAMP)
                : new android.graphics.LinearGradient(b.left, b.top, b.right, b.top, colors, stops, android.graphics.Shader.TileMode.CLAMP);
            mPaint.setShader(shader);
            canvas.drawRect(b, mPaint);
        }

        @Override
        public void setAlpha(int alpha) {
            mPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(@Nullable android.graphics.ColorFilter colorFilter) {
            mPaint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* Static Material 3 Install Prompt & AI Suite Plugin Config Dialog                     */
    /* ------------------------------------------------------------------------------------ */

    /**
     * Prompt shown when the user taps "AI Suite Plugin" in Settings while the AI module is deactivated.
     * No heavy install is required to activate Atlas; shows the global {@code Loading...} overlay
     * for 5 seconds while bringing up the module, lighting up the HUD icon and enabling swipe-in/out.
     */
    public static void showInstallPromptDialog(@NonNull Activity activity, @Nullable Runnable onActivated) {
        showActivationPromptDialog(activity, onActivated);
    }

    public static void showActivationPromptDialog(@NonNull Activity activity, @Nullable Runnable onActivated) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        String aiName = StudioAiConfig.getAiName(activity);
        activity.runOnUiThread(() -> StudioDialogs.show(activity, StudioDialogs.builder(activity)
            .setTitle("Activate " + aiName + " AI Module?")
            .setMessage("Activate the built-in " + aiName + " AI suite (no installation required):\n\n"
                + "• Swipe in from the right side to drag the " + aiName + " panel to half screen or full screen; swipe right to resize or dismiss\n"
                + "• Swipe down from the bottom of the header for the transparent HUD\n"
                + "• Connect Cloud AI modules or load local LLama GGUF models\n"
                + "• Customize your AI assistant name & system prompt")
            .setPositiveButton("Activate", (dialog, which) -> {
                StudioLoadingOverlay.showGlobal(activity, "ai_module_activate");
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    StudioAiConfig.setModuleActivated(activity, true);
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        StudioLoadingOverlay.hideGlobal(activity, "ai_module_activate");
                        Toast.makeText(activity, aiName + " AI module activated", Toast.LENGTH_SHORT).show();
                        if (onActivated != null) {
                            onActivated.run();
                        }
                    }
                }, 5000L);
            })
            .setNegativeButton("Cancel", null)));
    }

    public static void showAiSettingsDialog(@NonNull Activity activity,
                                            @Nullable Runnable onPickGguf,
                                            @Nullable Runnable onUpdated) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(() -> showAiSettingsDialogInternal(activity, onPickGguf, onUpdated));
    }

    private static void showAiSettingsDialogInternal(@NonNull Activity activity,
                                                     @Nullable Runnable onPickGguf,
                                                     @Nullable Runnable onUpdated) {
        final float density = activity.getResources().getDisplayMetrics().density;
        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        final StudioLlamaBackend backend = StudioLlamaBackend.getInstance();

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding((int) (16 * density), (int) (14 * density), (int) (16 * density), (int) (14 * density));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF15191F);
        bg.setCornerRadius(20f * density);
        bg.setStroke((int) (1.2f * density), (palette.primary & 0x00FFFFFF) | 0x88000000);
        root.setBackground(bg);

        // --- Compact Minimalist Header ---
        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(activity);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(activity);
        title.setText(StudioAiConfig.getAiName(activity) + " AI Engine");
        title.setTextColor(0xFFF0F4F8);
        title.setTextSize(16.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);

        final TextView statusTv = new TextView(activity);
        statusTv.setTextColor(0xFF8F9AA8);
        statusTv.setTextSize(11f);
        statusTv.setSingleLine(true);
        titleCol.addView(statusTv);
        headerRow.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final TextView serverPill = new TextView(activity);
        serverPill.setText("Idle");
        serverPill.setTextSize(10.5f);
        serverPill.setTypeface(Typeface.DEFAULT_BOLD);
        serverPill.setTextColor(0xFF9AA4B2);
        serverPill.setPadding((int) (9 * density), (int) (4 * density), (int) (9 * density), (int) (4 * density));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(0xFF21262D);
        pillBg.setCornerRadius(99f * density);
        serverPill.setBackground(pillBg);
        headerRow.addView(serverPill);

        TextView closeX = new TextView(activity);
        closeX.setText("✕");
        closeX.setTextColor(0xFF9AA4B2);
        closeX.setTextSize(15f);
        closeX.setPadding((int) (12 * density), (int) (4 * density), (int) (4 * density), (int) (4 * density));
        headerRow.addView(closeX);
        root.addView(headerRow);

        // --- Minimalist 4-Tab Pill Bar: [Engine | Models | Cloud | Prompt] ---
        LinearLayout tabBar = new LinearLayout(activity);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding((int) (3 * density), (int) (3 * density), (int) (3 * density), (int) (3 * density));
        GradientDrawable tabBarBg = new GradientDrawable();
        tabBarBg.setColor(0xFF101318);
        tabBarBg.setCornerRadius(12f * density);
        tabBarBg.setStroke((int) (1 * density), 0xFF252B33);
        tabBar.setBackground(tabBarBg);
        LinearLayout.LayoutParams tabBarLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabBarLp.topMargin = (int) (10 * density);
        tabBarLp.bottomMargin = (int) (10 * density);
        root.addView(tabBar, tabBarLp);

        final String[] tabNames = { "Engine", "Models", "Cloud", "Prompt" };
        final TextView[] tabViews = new TextView[4];
        for (int i = 0; i < 4; i++) {
            TextView tv = new TextView(activity);
            tv.setText(tabNames[i]);
            tv.setTextSize(11.5f);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding((int) (4 * density), (int) (7 * density), (int) (4 * density), (int) (7 * density));
            tabBar.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            tabViews[i] = tv;
        }

        // Shared inline progress/status banner
        final TextView progressTv = new TextView(activity);
        progressTv.setTextColor(palette.primaryLight);
        progressTv.setTextSize(11.5f);
        progressTv.setPadding((int) (10 * density), (int) (6 * density), (int) (10 * density), (int) (6 * density));
        GradientDrawable progBg = new GradientDrawable();
        progBg.setColor(0xFF1A222B);
        progBg.setCornerRadius(8f * density);
        progressTv.setBackground(progBg);
        progressTv.setVisibility(View.GONE);
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        progLp.bottomMargin = (int) (8 * density);
        root.addView(progressTv, progLp);

        // Scrollable single-tab viewport
        ScrollView scroll = new ScrollView(activity);
        FrameLayout tabHost = new FrameLayout(activity);
        scroll.addView(tabHost);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, (int) (380 * density));
        root.addView(scroll, scrollLp);

        // ==================== TAB 0: ENGINE ====================
        LinearLayout tabEngine = new LinearLayout(activity);
        tabEngine.setOrientation(LinearLayout.VERTICAL);

        tabEngine.addView(makeSectionHeader(activity, "BACKEND MODE", palette.primaryLight, density));
        LinearLayout modeRow = new LinearLayout(activity);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnLocalMode = makeDialogButton(activity, "Local LLama", palette.primary, density);
        Button btnLocalServerMode = makeDialogButton(activity, "Local Server", 0xFF232830, density);
        Button btnCloudMode = makeDialogButton(activity, "Cloud API", 0xFF232830, density);
        btnLocalMode.setTextSize(11f);
        btnLocalServerMode.setTextSize(11f);
        btnCloudMode.setTextSize(11f);
        modeRow.addView(btnLocalMode, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams modeGap1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        modeGap1.leftMargin = (int) (6 * density);
        modeRow.addView(btnLocalServerMode, modeGap1);
        LinearLayout.LayoutParams modeGap2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        modeGap2.leftMargin = (int) (6 * density);
        modeRow.addView(btnCloudMode, modeGap2);
        tabEngine.addView(modeRow);

        // --- Embedded llama.cpp controls container ---
        LinearLayout llamaSection = new LinearLayout(activity);
        llamaSection.setOrientation(LinearLayout.VERTICAL);

        TextView srvLabel = makeSectionHeader(activity, "LOCAL LLAMA.CPP RUNTIME", palette.primaryLight, density);
        srvLabel.setPadding(0, (int) (12 * density), 0, (int) (6 * density));
        llamaSection.addView(srvLabel);

        LinearLayout runtimeRow = new LinearLayout(activity);
        runtimeRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnToggleServer = makeDialogButton(activity, "Start Server", 0xFF232830, density);
        Button btnInstallPlugin = makeDialogButton(activity, "Install LLama", 0xFF232830, density);
        runtimeRow.addView(btnToggleServer, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams rtGap = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rtGap.leftMargin = (int) (8 * density);
        runtimeRow.addView(btnInstallPlugin, rtGap);
        llamaSection.addView(runtimeRow);

        // Context size selector pills (2K | 4K | 8K | 16K)
        TextView ctxLabel = makeSectionHeader(activity, "CONTEXT WINDOW", palette.primaryLight, density);
        ctxLabel.setPadding(0, (int) (10 * density), 0, (int) (5 * density));
        llamaSection.addView(ctxLabel);

        LinearLayout ctxRow = new LinearLayout(activity);
        ctxRow.setOrientation(LinearLayout.HORIZONTAL);
        final int[] ctxValues = { 2048, 4096, 8192, 16384 };
        final String[] ctxLabels = { "2K", "4K", "8K", "16K" };
        final Button[] ctxBtns = new Button[ctxValues.length];
        for (int i = 0; i < ctxValues.length; i++) {
            Button cb = makeDialogButton(activity, ctxLabels[i], 0xFF232830, density);
            cb.setTextSize(11f);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) clp.leftMargin = (int) (5 * density);
            ctxRow.addView(cb, clp);
            ctxBtns[i] = cb;
        }
        llamaSection.addView(ctxRow);

        // CPU Threads selector pills (Auto | 2 | 4 | 6 | 8)
        TextView thrLabel = makeSectionHeader(activity, "CPU THREADS", palette.primaryLight, density);
        thrLabel.setPadding(0, (int) (10 * density), 0, (int) (5 * density));
        llamaSection.addView(thrLabel);

        LinearLayout thrRow = new LinearLayout(activity);
        thrRow.setOrientation(LinearLayout.HORIZONTAL);
        final int[] thrValues = { 0, 2, 4, 6, 8 };
        final String[] thrLabels = { "Auto", "2", "4", "6", "8" };
        final Button[] thrBtns = new Button[thrValues.length];
        for (int i = 0; i < thrValues.length; i++) {
            Button tb = makeDialogButton(activity, thrLabels[i], 0xFF232830, density);
            tb.setTextSize(11f);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) tlp.leftMargin = (int) (4 * density);
            thrRow.addView(tb, tlp);
            thrBtns[i] = tb;
        }
        llamaSection.addView(thrRow);

        // GPU Offload (-ngl) selector pills
        TextView gpuLabel = makeSectionHeader(activity, "GPU OFFLOAD (VULKAN -NGL)", palette.primaryLight, density);
        gpuLabel.setPadding(0, (int) (10 * density), 0, (int) (5 * density));
        llamaSection.addView(gpuLabel);

        LinearLayout gpuRow = new LinearLayout(activity);
        gpuRow.setOrientation(LinearLayout.HORIZONTAL);
        final int[] gpuValues = { 0, 16, 99 };
        final String[] gpuLabels = { "CPU Only", "16 Hybrid", "Full GPU" };
        final Button[] gpuBtns = new Button[gpuValues.length];
        for (int i = 0; i < gpuValues.length; i++) {
            Button gb = makeDialogButton(activity, gpuLabels[i], 0xFF232830, density);
            gb.setTextSize(11f);
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) glp.leftMargin = (int) (6 * density);
            gpuRow.addView(gb, glp);
            gpuBtns[i] = gb;
        }
        llamaSection.addView(gpuRow);

        tabEngine.addView(llamaSection);

        // --- External / LAN Local AI Server controls container (Ollama, LM Studio, KoboldCpp, vLLM, Jan) ---
        LinearLayout localServerSection = new LinearLayout(activity);
        localServerSection.setOrientation(LinearLayout.VERTICAL);

        TextView lsHdr = makeSectionHeader(activity, "LOCAL / LAN AI SERVER (OLLAMA · LM STUDIO · VLLM)", palette.primaryLight, density);
        lsHdr.setPadding(0, (int) (12 * density), 0, (int) (6 * density));
        localServerSection.addView(lsHdr);

        LinearLayout lsActionRow = new LinearLayout(activity);
        lsActionRow.setOrientation(LinearLayout.HORIZONTAL);
        StudioAiConfig.LocalServerPreset initLsPreset = StudioAiConfig.findLocalServerPreset(StudioAiConfig.getLocalServerPresetId(activity));
        Button btnLocalSrvPreset = makeDialogButton(activity,
            "Preset: " + (initLsPreset != null ? initLsPreset.id : "ollama"), 0xFF232830, density);
        Button btnScanLocalServers = makeDialogButton(activity, "Scan Local", palette.primary, density);
        btnLocalSrvPreset.setTextSize(11.5f);
        btnScanLocalServers.setTextSize(11.5f);
        lsActionRow.addView(btnLocalSrvPreset, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lsGap = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lsGap.leftMargin = (int) (6 * density);
        lsActionRow.addView(btnScanLocalServers, lsGap);
        localServerSection.addView(lsActionRow);

        final EditText etLocalSrvUrl = makeDialogInput(activity, "Server URL (e.g. http://127.0.0.1:11434/v1)",
            StudioAiConfig.getLocalServerUrl(activity), false, density);
        final EditText etLocalSrvModel = makeDialogInput(activity, "Model Name (e.g. qwen2.5-coder:7b)",
            StudioAiConfig.getLocalServerModel(activity), false, density);
        final EditText etLocalSrvKey = makeDialogInput(activity, "Optional Token (leave blank for local)",
            StudioAiConfig.getLocalServerApiKey(activity).isEmpty() ? "" : "•••••••• (saved)", true, density);
        localServerSection.addView(etLocalSrvUrl);
        localServerSection.addView(etLocalSrvModel);
        localServerSection.addView(etLocalSrvKey);

        LinearLayout lsSaveRow = new LinearLayout(activity);
        lsSaveRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lsSaveRowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lsSaveRowLp.topMargin = (int) (8 * density);
        Button btnFetchLocalModels = makeDialogButton(activity, "Fetch Models", 0xFF232830, density);
        Button btnSaveLocalServer = makeDialogButton(activity, "Save & Use", palette.primary, density);
        lsSaveRow.addView(btnFetchLocalModels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lsGap2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lsGap2.leftMargin = (int) (6 * density);
        lsSaveRow.addView(btnSaveLocalServer, lsGap2);
        localServerSection.addView(lsSaveRow, lsSaveRowLp);

        tabEngine.addView(localServerSection);

        // Temperature / Response Style (applies across all backends)
        TextView tempLabel = makeSectionHeader(activity, "RESPONSE STYLE (TEMPERATURE)", palette.primaryLight, density);
        tempLabel.setPadding(0, (int) (10 * density), 0, (int) (5 * density));
        tabEngine.addView(tempLabel);

        LinearLayout tempRow = new LinearLayout(activity);
        tempRow.setOrientation(LinearLayout.HORIZONTAL);
        final float[] tempValues = { 0.2f, 0.6f, 0.9f };
        final String[] tempLabels = { "Precise", "Balanced", "Creative" };
        final Button[] tempBtns = new Button[tempValues.length];
        for (int i = 0; i < tempValues.length; i++) {
            Button tb = makeDialogButton(activity, tempLabels[i], 0xFF232830, density);
            tb.setTextSize(11f);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) tlp.leftMargin = (int) (6 * density);
            tempRow.addView(tb, tlp);
            tempBtns[i] = tb;
        }
        tabEngine.addView(tempRow);

        // AI Copilot Toggle Row
        LinearLayout copilotRow = new LinearLayout(activity);
        copilotRow.setOrientation(LinearLayout.HORIZONTAL);
        copilotRow.setGravity(Gravity.CENTER_VERTICAL);
        copilotRow.setPadding((int) (12 * density), (int) (10 * density), (int) (12 * density), (int) (10 * density));
        GradientDrawable copBg = new GradientDrawable();
        copBg.setColor(0xFF1B2027);
        copBg.setCornerRadius(12f * density);
        copBg.setStroke((int) (1 * density), 0xFF2A313A);
        copilotRow.setBackground(copBg);
        LinearLayout.LayoutParams copLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        copLp.topMargin = (int) (12 * density);

        LinearLayout copTextCol = new LinearLayout(activity);
        copTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView copTitle = new TextView(activity);
        copTitle.setText("AI Copilot & Live Monitor");
        copTitle.setTextColor(0xFFF0F4F8);
        copTitle.setTextSize(12.5f);
        copTitle.setTypeface(Typeface.DEFAULT_BOLD);
        copTextCol.addView(copTitle);
        TextView copSub = new TextView(activity);
        copSub.setText("Predicts as you type, watches errors & uses local models, local servers, or auto-fetched Cloud API keys");
        copSub.setTextColor(0xFF8F9AA8);
        copSub.setTextSize(10.5f);
        copTextCol.addView(copSub);
        copilotRow.addView(copTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final androidx.appcompat.widget.SwitchCompat copilotSwitch = new androidx.appcompat.widget.SwitchCompat(activity);
        copilotSwitch.setChecked(StudioAiConfig.isAiCopilotEnabled(activity));
        copilotRow.addView(copilotSwitch);
        tabEngine.addView(copilotRow, copLp);

        // Subtle deactivate action at bottom of Engine tab
        Button btnUninstall = makeDialogButton(activity, "Deactivate AI Module", 0xFF2E1B1F, density);
        LinearLayout.LayoutParams uninstLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        uninstLp.topMargin = (int) (14 * density);
        tabEngine.addView(btnUninstall, uninstLp);

        tabHost.addView(tabEngine);

        // ==================== TAB 1: MODELS ====================
        LinearLayout tabModels = new LinearLayout(activity);
        tabModels.setOrientation(LinearLayout.VERTICAL);
        tabModels.setVisibility(View.GONE);

        final TextView activeModelTv = new TextView(activity);
        activeModelTv.setTextColor(0xFFD6DEE8);
        activeModelTv.setTextSize(12f);
        activeModelTv.setPadding((int) (10 * density), (int) (8 * density), (int) (10 * density), (int) (8 * density));
        GradientDrawable amBg = new GradientDrawable();
        amBg.setColor(0xFF1B2027);
        amBg.setCornerRadius(10f * density);
        activeModelTv.setBackground(amBg);
        LinearLayout.LayoutParams amLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        amLp.bottomMargin = (int) (8 * density);
        tabModels.addView(activeModelTv, amLp);

        LinearLayout ggufBtnRow = new LinearLayout(activity);
        ggufBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        Button btnPickGguf = makeDialogButton(activity, "+ Import", palette.primary, density);
        Button btnCatalog = makeDialogButton(activity, "Catalog (" + StudioAiConfig.MODEL_CATALOG.size() + ")", 0xFF232830, density);
        Button btnDirectUrl = makeDialogButton(activity, "+ URL", 0xFF232830, density);
        btnPickGguf.setTextSize(11f);
        btnCatalog.setTextSize(11f);
        btnDirectUrl.setTextSize(11f);
        ggufBtnRow.addView(btnPickGguf, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams modGap1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f);
        modGap1.leftMargin = (int) (6 * density);
        ggufBtnRow.addView(btnCatalog, modGap1);
        LinearLayout.LayoutParams modGap2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f);
        modGap2.leftMargin = (int) (6 * density);
        ggufBtnRow.addView(btnDirectUrl, modGap2);
        tabModels.addView(ggufBtnRow);

        TextView listHdr = makeSectionHeader(activity, "INSTALLED GGUF MODELS (TAP TO LOAD · DELETE TO REMOVE)", palette.primaryLight, density);
        listHdr.setPadding(0, (int) (12 * density), 0, (int) (6 * density));
        tabModels.addView(listHdr);

        final LinearLayout installedGgufList = new LinearLayout(activity);
        installedGgufList.setOrientation(LinearLayout.VERTICAL);
        tabModels.addView(installedGgufList);

        tabHost.addView(tabModels);

        // ==================== TAB 2: CLOUD ====================
        LinearLayout tabCloud = new LinearLayout(activity);
        tabCloud.setOrientation(LinearLayout.VERTICAL);
        tabCloud.setVisibility(View.GONE);

        // Auto-Fetch Cloud API Key toggle card
        LinearLayout autoFetchRow = new LinearLayout(activity);
        autoFetchRow.setOrientation(LinearLayout.HORIZONTAL);
        autoFetchRow.setGravity(Gravity.CENTER_VERTICAL);
        autoFetchRow.setPadding((int) (11 * density), (int) (9 * density), (int) (11 * density), (int) (9 * density));
        GradientDrawable afBg = new GradientDrawable();
        afBg.setColor(0xFF1B2027);
        afBg.setCornerRadius(12f * density);
        afBg.setStroke((int) (1 * density), 0xFF2A313A);
        autoFetchRow.setBackground(afBg);
        LinearLayout.LayoutParams afLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        afLp.bottomMargin = (int) (8 * density);

        LinearLayout afTextCol = new LinearLayout(activity);
        afTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView afTitle = new TextView(activity);
        afTitle.setText("Auto-Fetch Cloud API Key");
        afTitle.setTextColor(0xFFF0F4F8);
        afTitle.setTextSize(12f);
        afTitle.setTypeface(Typeface.DEFAULT_BOLD);
        afTextCol.addView(afTitle);
        TextView afSub = new TextView(activity);
        afSub.setText("Auto-discovers keys from Secret Vault, env vars & ~/.env / ~/.bashrc for Copilot & Chat");
        afSub.setTextColor(0xFF8F9AA8);
        afSub.setTextSize(10f);
        afTextCol.addView(afSub);
        autoFetchRow.addView(afTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final androidx.appcompat.widget.SwitchCompat autoFetchSwitch = new androidx.appcompat.widget.SwitchCompat(activity);
        autoFetchSwitch.setChecked(StudioAiConfig.isAutoFetchCloudKeyEnabled(activity));
        autoFetchRow.addView(autoFetchSwitch);
        tabCloud.addView(autoFetchRow, afLp);

        final TextView cloudKeySourceTv = new TextView(activity);
        cloudKeySourceTv.setTextColor(0xFFA7B4C4);
        cloudKeySourceTv.setTextSize(10.5f);
        cloudKeySourceTv.setPadding((int) (10 * density), (int) (6 * density), (int) (10 * density), (int) (6 * density));
        GradientDrawable cksBg = new GradientDrawable();
        cksBg.setColor(0xFF141920);
        cksBg.setCornerRadius(8f * density);
        cloudKeySourceTv.setBackground(cksBg);
        LinearLayout.LayoutParams cksLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cksLp.bottomMargin = (int) (8 * density);
        tabCloud.addView(cloudKeySourceTv, cksLp);

        LinearLayout cloudQuickRow = new LinearLayout(activity);
        cloudQuickRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams cqLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cqLp.bottomMargin = (int) (6 * density);
        String initPortalName = StudioAiConfig.resolvePortalDisplayName(
            StudioAiConfig.getCloudProviderId(activity),
            StudioAiConfig.getCloudBaseUrl(activity),
            StudioAiConfig.getCloudModel(activity));
        Button btnOpenKeyPortal = makeDialogButton(activity, "Get " + initPortalName + " Key ↗", palette.primary, density);
        btnOpenKeyPortal.setTextSize(11.5f);
        cloudQuickRow.addView(btnOpenKeyPortal, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        tabCloud.addView(cloudQuickRow, cqLp);

        LinearLayout cloudToolsRow = new LinearLayout(activity);
        cloudToolsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ctLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctLp.bottomMargin = (int) (8 * density);
        Button btnAutoFetchNow = makeDialogButton(activity, "Scan Vault/Env", 0xFF232830, density);
        Button btnFetchCloudModels = makeDialogButton(activity, "Fetch Models", 0xFF232830, density);
        btnAutoFetchNow.setTextSize(11f);
        btnFetchCloudModels.setTextSize(11f);
        cloudToolsRow.addView(btnAutoFetchNow, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams ctGap = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ctGap.leftMargin = (int) (6 * density);
        cloudToolsRow.addView(btnFetchCloudModels, ctGap);
        tabCloud.addView(cloudToolsRow, ctLp);

        Button btnPreset = makeDialogButton(activity, "Preset: " + StudioAiConfig.getCloudProviderId(activity), 0xFF232830, density);
        tabCloud.addView(btnPreset);

        final EditText etBaseUrl = makeDialogInput(activity, "Base URL (https://api.openai.com/v1)",
            StudioAiConfig.getCloudBaseUrl(activity), false, density);
        final EditText etCloudModel = makeDialogInput(activity, "Model ID (e.g. gpt-4.1 / deepseek-chat)",
            StudioAiConfig.getCloudModel(activity), false, density);
        final EditText etApiKey = makeDialogInput(activity, "API Key (encrypted in Secret Safe)",
            StudioAiConfig.getCloudApiKey(activity).isEmpty() ? "" : "•••••••• (saved)", true, density);
        tabCloud.addView(etBaseUrl);
        tabCloud.addView(etCloudModel);
        tabCloud.addView(etApiKey);

        Button btnSaveCloud = makeDialogButton(activity, "Save & Use Cloud", palette.primary, density);
        LinearLayout.LayoutParams saveCloudLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        saveCloudLp.topMargin = (int) (10 * density);
        tabCloud.addView(btnSaveCloud, saveCloudLp);

        tabHost.addView(tabCloud);

        // ==================== TAB 3: PROMPT ====================
        LinearLayout tabPrompt = new LinearLayout(activity);
        tabPrompt.setOrientation(LinearLayout.VERTICAL);
        tabPrompt.setVisibility(View.GONE);

        tabPrompt.addView(makeSectionHeader(activity, "ASSISTANT NAME", palette.primaryLight, density));
        final EditText etAiName = makeDialogInput(activity, "Assistant Name (e.g. Atlas)",
            StudioAiConfig.getAiName(activity), false, density);
        tabPrompt.addView(etAiName);

        TextView instrHdr = makeSectionHeader(activity, "SYSTEM INSTRUCTIONS", palette.primaryLight, density);
        instrHdr.setPadding(0, (int) (12 * density), 0, (int) (4 * density));
        tabPrompt.addView(instrHdr);

        final EditText etSystemPrompt = new EditText(activity);
        etSystemPrompt.setHint("Custom behavior, coding style, or instructions…");
        etSystemPrompt.setText(StudioAiConfig.getEffectiveSystemPrompt(activity));
        etSystemPrompt.setTextColor(0xFFECEFF1);
        etSystemPrompt.setHintTextColor(0xFF7B8794);
        etSystemPrompt.setTextSize(12.5f);
        etSystemPrompt.setSingleLine(false);
        etSystemPrompt.setMinLines(4);
        etSystemPrompt.setMaxLines(7);
        etSystemPrompt.setGravity(Gravity.TOP | Gravity.START);
        etSystemPrompt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        etSystemPrompt.setPadding((int) (10 * density), (int) (8 * density), (int) (10 * density), (int) (8 * density));
        GradientDrawable spBg = new GradientDrawable();
        spBg.setColor(0xFF101318);
        spBg.setCornerRadius(10f * density);
        spBg.setStroke((int) (1f * density), 0xFF2B313B);
        etSystemPrompt.setBackground(spBg);
        tabPrompt.addView(etSystemPrompt);

        LinearLayout promptBtnRow = new LinearLayout(activity);
        promptBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams prLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prLp.topMargin = (int) (10 * density);
        Button btnSavePrompt = makeDialogButton(activity, "Save Changes", palette.primary, density);
        Button btnResetPrompt = makeDialogButton(activity, "Reset Default", 0xFF232830, density);
        promptBtnRow.addView(btnSavePrompt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams prGap = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        prGap.leftMargin = (int) (8 * density);
        promptBtnRow.addView(btnResetPrompt, prGap);
        tabPrompt.addView(promptBtnRow, prLp);

        tabHost.addView(tabPrompt);

        final View[] tabPanels = { tabEngine, tabModels, tabCloud, tabPrompt };
        final int[] activeTab = { 0 };
        final Runnable updateTabs = () -> {
            for (int i = 0; i < 4; i++) {
                boolean sel = (i == activeTab[0]);
                tabPanels[i].setVisibility(sel ? View.VISIBLE : View.GONE);
                GradientDrawable tb = new GradientDrawable();
                tb.setCornerRadius(9f * density);
                tb.setColor(sel ? palette.primary : Color.TRANSPARENT);
                tabViews[i].setBackground(tb);
                tabViews[i].setTextColor(sel ? 0xFF0E1114 : 0xFF9AA4B2);
                tabViews[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            }
        };
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            tabViews[i].setOnClickListener(v -> {
                activeTab[0] = idx;
                updateTabs.run();
            });
        }
        updateTabs.run();

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
            .setView(root)
            .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        final String[] selectedProviderId = { StudioAiConfig.getCloudProviderId(activity) };
        final String[] selectedLocalPresetId = { StudioAiConfig.getLocalServerPresetId(activity) };

        final Runnable refreshState = new Runnable() {
            @Override
            public void run() {
                boolean binInstalled = StudioAiConfig.isLlamaBinaryInstalled();
                String mode = StudioAiConfig.getBackendMode(activity);
                boolean localLlamaMode = StudioAiConfig.BACKEND_LOCAL_LLAMA.equals(mode);
                boolean localServerMode = StudioAiConfig.BACKEND_LOCAL_SERVER.equals(mode);
                boolean cloudMode = StudioAiConfig.BACKEND_CLOUD.equals(mode);

                title.setText(StudioAiConfig.getAiName(activity) + " AI Engine");
                statusTv.setText(StudioAiConfig.getActiveModelDisplayLabel(activity));
                btnInstallPlugin.setText(binInstalled ? "Reinstall LLama" : "Install LLama");
                styleDialogButton(btnLocalMode, localLlamaMode ? palette.primary : 0xFF232830, density);
                styleDialogButton(btnLocalServerMode, localServerMode ? palette.primary : 0xFF232830, density);
                styleDialogButton(btnCloudMode, cloudMode ? palette.primary : 0xFF232830, density);

                llamaSection.setVisibility(localServerMode ? View.GONE : View.VISIBLE);
                localServerSection.setVisibility(localServerMode ? View.VISIBLE : View.GONE);

                int curCtx = StudioAiConfig.getLlamaContextSize(activity);
                for (int i = 0; i < ctxValues.length; i++) {
                    styleDialogButton(ctxBtns[i], curCtx == ctxValues[i] ? palette.primary : 0xFF232830, density);
                }
                int curThr = StudioAiConfig.getLlamaThreadsRaw(activity);
                for (int i = 0; i < thrValues.length; i++) {
                    styleDialogButton(thrBtns[i], curThr == thrValues[i] ? palette.primary : 0xFF232830, density);
                }
                int curGpu = StudioAiConfig.getLlamaGpuLayers(activity);
                for (int i = 0; i < gpuValues.length; i++) {
                    styleDialogButton(gpuBtns[i], curGpu == gpuValues[i] ? palette.primary : 0xFF232830, density);
                }
                float curTemp = StudioAiConfig.getTemperature(activity);
                int nearestTempIdx = 1;
                float bestDiff = Float.MAX_VALUE;
                for (int i = 0; i < tempValues.length; i++) {
                    float d = Math.abs(curTemp - tempValues[i]);
                    if (d < bestDiff) { bestDiff = d; nearestTempIdx = i; }
                }
                for (int i = 0; i < tempValues.length; i++) {
                    styleDialogButton(tempBtns[i], i == nearestTempIdx ? palette.primary : 0xFF232830, density);
                }

                // Update Cloud key source badge + dynamic provider portal button label
                String portalName = StudioAiConfig.resolvePortalDisplayName(
                    selectedProviderId[0], etBaseUrl.getText().toString(), etCloudModel.getText().toString());
                btnOpenKeyPortal.setText("Get " + portalName + " Key ↗");

                String savedKey = StudioAiConfig.getCloudApiKey(activity);
                String keySrc = StudioAiConfig.getLastCloudKeySource(activity);
                if (!savedKey.isEmpty()) {
                    cloudKeySourceTv.setText("✓ Cloud key ready · Source: " + (keySrc.isEmpty() ? "Secret Safe" : keySrc));
                    cloudKeySourceTv.setTextColor(palette.primaryLight);
                } else {
                    cloudKeySourceTv.setText("○ Tap \"Get " + portalName + " Key ↗\" to open its API key page — copy your key & return to auto-fill");
                    cloudKeySourceTv.setTextColor(0xFF9AA4B2);
                }

                String activePath = StudioAiConfig.getActiveGgufPath(activity);
                boolean activeExists = !activePath.isEmpty() && new File(activePath).isFile();
                activeModelTv.setText(activeExists
                    ? "Active: " + new File(activePath).getName()
                    : "No .gguf model loaded — import, paste URL, or download from Catalog.");

                // Refresh local GGUF list with Tap-to-Load + Delete button
                installedGgufList.removeAllViews();
                List<File> ggufs = StudioLlamaBackend.listAvailableGgufFiles();
                if (ggufs.isEmpty()) {
                    TextView none = new TextView(activity);
                    none.setText("No .gguf models in ~/models or /sdcard/Download.");
                    none.setTextColor(0xFF7D8590);
                    none.setTextSize(11.5f);
                    none.setPadding((int) (4 * density), (int) (4 * density), 0, (int) (4 * density));
                    installedGgufList.addView(none);
                } else {
                    for (File f : ggufs) {
                        boolean isCurrent = f.getAbsolutePath().equals(activePath);
                        LinearLayout itemRow = new LinearLayout(activity);
                        itemRow.setOrientation(LinearLayout.HORIZONTAL);
                        itemRow.setGravity(Gravity.CENTER_VERTICAL);
                        itemRow.setPadding((int) (10 * density), (int) (7 * density), (int) (8 * density), (int) (7 * density));
                        GradientDrawable rowBg = new GradientDrawable();
                        rowBg.setColor(isCurrent ? 0xFF1F2A2E : 0xFF1A1E24);
                        rowBg.setCornerRadius(10f * density);
                        rowBg.setStroke((int) (1 * density), isCurrent ? palette.primary : 0xFF282E36);
                        itemRow.setBackground(rowBg);
                        LinearLayout.LayoutParams itemLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        itemLp.bottomMargin = (int) (6 * density);

                        long mb = Math.max(1, f.length() / (1024 * 1024));
                        LinearLayout infoCol = new LinearLayout(activity);
                        infoCol.setOrientation(LinearLayout.VERTICAL);

                        TextView nameTv = new TextView(activity);
                        nameTv.setText((isCurrent ? "● " : "○ ") + f.getName());
                        nameTv.setTextColor(isCurrent ? palette.primaryLight : 0xFFECEFF1);
                        nameTv.setTextSize(12f);
                        nameTv.setTypeface(isCurrent ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                        nameTv.setSingleLine(true);
                        infoCol.addView(nameTv);

                        TextView metaTv = new TextView(activity);
                        metaTv.setText(mb + " MB · " + (isCurrent ? "Loaded" : "Tap to load"));
                        metaTv.setTextColor(0xFF8A94A6);
                        metaTv.setTextSize(10.5f);
                        infoCol.addView(metaTv);

                        infoCol.setOnClickListener(v -> {
                            StudioAiConfig.setActiveGgufPath(activity, f.getAbsolutePath());
                            StudioAiConfig.setBackendMode(activity, StudioAiConfig.BACKEND_LOCAL_LLAMA);
                            this.run();
                            if (StudioAiConfig.isLlamaBinaryInstalled()) {
                                progressTv.setVisibility(View.VISIBLE);
                                progressTv.setText("Loading " + f.getName() + "…");
                                backend.startLocalServer(activity, f.getAbsolutePath(), new StudioLlamaBackend.ProgressCallback() {
                                    @Override public void onProgress(@NonNull String statusText, int percent) {
                                        progressTv.setText(statusText);
                                    }
                                    @Override public void onFinished(boolean success, @NonNull String message) {
                                        progressTv.setText(message);
                                        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
                                        run();
                                        if (onUpdated != null) onUpdated.run();
                                    }
                                });
                            } else {
                                Toast.makeText(activity, "Selected " + f.getName(), Toast.LENGTH_SHORT).show();
                                if (onUpdated != null) onUpdated.run();
                            }
                        });
                        itemRow.addView(infoCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        // Delete button: removes model from BOTH filesystem and loading options!
                        TextView delBtn = new TextView(activity);
                        delBtn.setText("Delete");
                        delBtn.setTextColor(0xFFFF8A80);
                        delBtn.setTextSize(11f);
                        delBtn.setTypeface(Typeface.DEFAULT_BOLD);
                        delBtn.setPadding((int) (10 * density), (int) (5 * density), (int) (10 * density), (int) (5 * density));
                        GradientDrawable delBg = new GradientDrawable();
                        delBg.setColor(0xFF331D20);
                        delBg.setCornerRadius(8f * density);
                        delBtn.setBackground(delBg);
                        delBtn.setOnClickListener(v -> StudioDialogs.show(activity, StudioDialogs.builder(activity)
                            .setTitle("Delete AI Model?")
                            .setMessage("Permanently delete \"" + f.getName() + "\" (" + mb + " MB) from storage and remove it from loading options?")
                            .setPositiveButton("Delete", (d, w) -> {
                                progressTv.setVisibility(View.VISIBLE);
                                progressTv.setText("Deleting " + f.getName() + "…");
                                backend.deleteModelFile(activity, f, new StudioLlamaBackend.ProgressCallback() {
                                    @Override public void onProgress(@NonNull String statusText, int percent) {
                                        progressTv.setText(statusText);
                                    }
                                    @Override public void onFinished(boolean success, @NonNull String message) {
                                        progressTv.setText(message);
                                        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
                                        run();
                                        if (onUpdated != null) onUpdated.run();
                                    }
                                });
                            })
                            .setNegativeButton("Cancel", null)));
                        LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        delLp.leftMargin = (int) (8 * density);
                        itemRow.addView(delBtn, delLp);

                        installedGgufList.addView(itemRow, itemLp);
                    }
                }

                // Async server status pill check
                new Thread(() -> {
                    boolean healthy = backend.isLocalServerHealthy();
                    boolean cloudReady = cloudMode && !StudioAiConfig.resolveEffectiveCloudConfig(activity).apiKey.isEmpty();
                    boolean localSrvReady = localServerMode && !StudioAiConfig.getLocalServerUrl(activity).isEmpty();
                    activity.runOnUiThread(() -> {
                        btnToggleServer.setText(healthy ? "Stop Server" : "Start Server");
                        GradientDrawable pBg = new GradientDrawable();
                        pBg.setCornerRadius(99f * density);
                        if (healthy || cloudReady || localSrvReady) {
                            String pillText = localSrvReady ? "● Local Srv"
                                : (cloudReady ? "● Cloud" : "● Ready");
                            serverPill.setText(pillText);
                            serverPill.setTextColor(0xFF0E1114);
                            pBg.setColor(palette.primary);
                        } else {
                            serverPill.setText("○ Idle");
                            serverPill.setTextColor(0xFF9AA4B2);
                            pBg.setColor(0xFF21262D);
                        }
                        serverPill.setBackground(pBg);
                    });
                }).start();

                StudioFontHelper.applyGlobalFont(activity, root);
            }
        };

        closeX.setOnClickListener(v -> dialog.dismiss());

        btnLocalMode.setOnClickListener(v -> {
            StudioAiConfig.setBackendMode(activity, StudioAiConfig.BACKEND_LOCAL_LLAMA);
            refreshState.run();
            if (onUpdated != null) onUpdated.run();
        });
        btnLocalServerMode.setOnClickListener(v -> {
            StudioAiConfig.setBackendMode(activity, StudioAiConfig.BACKEND_LOCAL_SERVER);
            refreshState.run();
            if (onUpdated != null) onUpdated.run();
        });
        btnCloudMode.setOnClickListener(v -> {
            StudioAiConfig.setBackendMode(activity, StudioAiConfig.BACKEND_CLOUD);
            refreshState.run();
            if (onUpdated != null) onUpdated.run();
        });

        for (int i = 0; i < ctxValues.length; i++) {
            final int val = ctxValues[i];
            ctxBtns[i].setOnClickListener(v -> {
                StudioAiConfig.setLlamaContextSize(activity, val);
                Toast.makeText(activity, "Context window set to " + val + " tokens", Toast.LENGTH_SHORT).show();
                refreshState.run();
            });
        }
        for (int i = 0; i < thrValues.length; i++) {
            final int val = thrValues[i];
            thrBtns[i].setOnClickListener(v -> {
                StudioAiConfig.setLlamaThreads(activity, val);
                Toast.makeText(activity, val == 0 ? "CPU threads set to Auto" : "CPU threads set to " + val, Toast.LENGTH_SHORT).show();
                refreshState.run();
            });
        }
        for (int i = 0; i < gpuValues.length; i++) {
            final int val = gpuValues[i];
            gpuBtns[i].setOnClickListener(v -> {
                StudioAiConfig.setLlamaGpuLayers(activity, val);
                String lbl = val == 0 ? "CPU only" : (val == 99 ? "Full Vulkan GPU offload" : val + " GPU layers");
                Toast.makeText(activity, "GPU offload: " + lbl + " (applies on next server start)", Toast.LENGTH_SHORT).show();
                refreshState.run();
            });
        }
        for (int i = 0; i < tempValues.length; i++) {
            final float val = tempValues[i];
            final String lbl = tempLabels[i];
            tempBtns[i].setOnClickListener(v -> {
                StudioAiConfig.setTemperature(activity, val);
                Toast.makeText(activity, "Response style: " + lbl + " (temp " + val + ")", Toast.LENGTH_SHORT).show();
                refreshState.run();
            });
        }

        btnLocalSrvPreset.setOnClickListener(v -> {
            String[] labels = new String[StudioAiConfig.LOCAL_SERVER_PRESETS.size()];
            for (int i = 0; i < StudioAiConfig.LOCAL_SERVER_PRESETS.size(); i++) {
                StudioAiConfig.LocalServerPreset p = StudioAiConfig.LOCAL_SERVER_PRESETS.get(i);
                labels[i] = p.label + "\n" + p.baseUrl;
            }
            StudioDialogs.show(activity, StudioDialogs.builder(activity)
                .setTitle("Local AI Server Preset")
                .setItems(labels, (d, which) -> {
                    StudioAiConfig.LocalServerPreset p = StudioAiConfig.LOCAL_SERVER_PRESETS.get(which);
                    selectedLocalPresetId[0] = p.id;
                    btnLocalSrvPreset.setText("Preset: " + p.id);
                    etLocalSrvUrl.setText(p.baseUrl);
                    etLocalSrvModel.setText(p.defaultModel);
                })
                .setNegativeButton("Cancel", null));
        });

        btnScanLocalServers.setOnClickListener(v -> {
            progressTv.setVisibility(View.VISIBLE);
            progressTv.setText("Scanning local AI ports (Ollama, LM Studio, llama-server, KoboldCpp, vLLM, Jan)…");
            backend.detectLocalAiServers(activity, servers -> {
                if (servers.isEmpty()) {
                    progressTv.setText("No local AI servers detected on loopback. Start Ollama / LM Studio or enter a LAN URL.");
                    Toast.makeText(activity, "No local AI server responding on localhost", Toast.LENGTH_SHORT).show();
                    return;
                }
                progressTv.setText("Detected " + servers.size() + " local AI server" + (servers.size() > 1 ? "s" : ""));
                String[] items = new String[servers.size()];
                for (int i = 0; i < servers.size(); i++) {
                    StudioLlamaBackend.DetectedLocalServer s = servers.get(i);
                    String modelSummary = s.models.isEmpty() ? "ready" : s.models.size() + " model(s): " + s.models.get(0);
                    items[i] = s.label + "\n" + s.baseUrl + " · " + modelSummary;
                }
                StudioDialogs.show(activity, StudioDialogs.builder(activity)
                    .setTitle("Detected Local AI Servers")
                    .setItems(items, (d, which) -> {
                        StudioLlamaBackend.DetectedLocalServer chosen = servers.get(which);
                        selectedLocalPresetId[0] = chosen.presetId;
                        btnLocalSrvPreset.setText("Preset: " + chosen.presetId);
                        etLocalSrvUrl.setText(chosen.baseUrl);
                        if (!chosen.models.isEmpty()) {
                            etLocalSrvModel.setText(chosen.models.get(0));
                        }
                        StudioAiConfig.saveLocalServerConfig(activity, chosen.presetId, chosen.baseUrl,
                            etLocalSrvModel.getText().toString().trim(), null);
                        StudioAiConfig.setBackendMode(activity, StudioAiConfig.BACKEND_LOCAL_SERVER);
                        Toast.makeText(activity, "Connected to " + chosen.label, Toast.LENGTH_SHORT).show();
                        refreshState.run();
                        if (onUpdated != null) onUpdated.run();
                    })
                    .setNegativeButton("Close", null));
            });
        });

        btnFetchLocalModels.setOnClickListener(v -> {
            String url = etLocalSrvUrl.getText().toString().trim();
            String key = etLocalSrvKey.getText().toString().trim();
            if (key.startsWith("••••")) key = StudioAiConfig.getLocalServerApiKey(activity);
            progressTv.setVisibility(View.VISIBLE);
            progressTv.setText("Fetching models from " + url + "…");
            backend.fetchAvailableModels(activity, url, key, true, (models, error) -> {
                if (error != null || models.isEmpty()) {
                    progressTv.setText(error != null ? error : "Server reachable, but returned no models.");
                    Toast.makeText(activity, progressTv.getText(), Toast.LENGTH_SHORT).show();
                    return;
                }
                progressTv.setText("Found " + models.size() + " model(s) on local server");
                String[] arr = models.toArray(new String[0]);
                StudioDialogs.show(activity, StudioDialogs.builder(activity)
                    .setTitle("Select Local Server Model")
                    .setItems(arr, (d, which) -> {
                        etLocalSrvModel.setText(arr[which]);
                        Toast.makeText(activity, "Selected " + arr[which], Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("Cancel", null));
            });
        });

        btnSaveLocalServer.setOnClickListener(v -> {
            String url = etLocalSrvUrl.getText().toString().trim();
            String model = etLocalSrvModel.getText().toString().trim();
            String key = etLocalSrvKey.getText().toString().trim();
            if (key.startsWith("••••")) key = null;
            StudioAiConfig.saveLocalServerConfig(activity, selectedLocalPresetId[0], url, model, key);
            StudioAiConfig.setBackendMode(activity, StudioAiConfig.BACKEND_LOCAL_SERVER);
            etLocalSrvUrl.setText(StudioAiConfig.getLocalServerUrl(activity));
            Toast.makeText(activity, "Local AI Server active (" + StudioAiConfig.getLocalServerModel(activity) + ")", Toast.LENGTH_SHORT).show();
            refreshState.run();
            if (onUpdated != null) onUpdated.run();
        });

        copilotSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            StudioAiConfig.setAiCopilotEnabled(activity, isChecked);
            Toast.makeText(activity, isChecked ? "AI Copilot enabled" : "AI Copilot paused", Toast.LENGTH_SHORT).show();
            if (onUpdated != null) onUpdated.run();
        });

        btnInstallPlugin.setOnClickListener(v -> {
            StudioLoadingOverlay.showGlobal(activity, "ai_plugin_install");
            progressTv.setVisibility(View.VISIBLE);
            progressTv.setText("Installing LLama AI runtime…");
            btnInstallPlugin.setEnabled(false);
            backend.installLlamaCppPlugin(activity, new StudioLlamaBackend.ProgressCallback() {
                @Override public void onProgress(@NonNull String statusText, int percent) {
                    progressTv.setText(statusText);
                }
                @Override public void onFinished(boolean success, @NonNull String message) {
                    StudioLoadingOverlay.hideGlobal(activity, "ai_plugin_install");
                    btnInstallPlugin.setEnabled(true);
                    progressTv.setText(message);
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
                    refreshState.run();
                    if (onUpdated != null) onUpdated.run();
                }
            });
        });

        btnToggleServer.setOnClickListener(v -> {
            if ("Stop Server".contentEquals(btnToggleServer.getText())) {
                backend.stopLocalServer();
                Toast.makeText(activity, "LLama server stopped", Toast.LENGTH_SHORT).show();
                refreshState.run();
                if (onUpdated != null) onUpdated.run();
            } else {
                String path = StudioAiConfig.getActiveGgufPath(activity);
                if (path.isEmpty() || !new File(path).isFile()) {
                    activeTab[0] = 1;
                    updateTabs.run();
                    Toast.makeText(activity, "Select or download a .gguf model first", Toast.LENGTH_SHORT).show();
                    return;
                }
                progressTv.setVisibility(View.VISIBLE);
                progressTv.setText("Starting LLama server…");
                backend.startLocalServer(activity, path, new StudioLlamaBackend.ProgressCallback() {
                    @Override public void onProgress(@NonNull String statusText, int percent) {
                        progressTv.setText(statusText);
                    }
                    @Override public void onFinished(boolean success, @NonNull String message) {
                        progressTv.setText(message);
                        Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
                        refreshState.run();
                        if (onUpdated != null) onUpdated.run();
                    }
                });
            }
        });

        btnUninstall.setOnClickListener(v -> {
            backend.stopLocalServer();
            StudioAiConfig.setModuleActivated(activity, false);
            Toast.makeText(activity, StudioAiConfig.getAiName(activity) + " AI module deactivated", Toast.LENGTH_SHORT).show();
            dialog.dismiss();
            if (onUpdated != null) onUpdated.run();
        });

        btnPickGguf.setOnClickListener(v -> {
            dialog.dismiss();
            if (onPickGguf != null) onPickGguf.run();
            else launchGgufFilePickerIntent(activity);
        });

        btnCatalog.setOnClickListener(v -> showCatalogDialog(activity, backend, progressTv, refreshState, onUpdated));

        btnDirectUrl.setOnClickListener(v -> {
            EditText urlInput = makeDialogInput(activity, "https://huggingface.co/.../model.gguf", "", false, density);
            LinearLayout wrap = new LinearLayout(activity);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding((int) (18 * density), (int) (8 * density), (int) (18 * density), (int) (4 * density));
            wrap.addView(urlInput);
            StudioDialogs.show(activity, StudioDialogs.builder(activity)
                .setTitle("Download Direct .gguf URL")
                .setMessage("Paste a direct Hugging Face or LAN URL to any .gguf model file.")
                .setView(wrap)
                .setPositiveButton("Download", (d, w) -> {
                    String u = urlInput.getText().toString().trim();
                    if (u.isEmpty()) return;
                    progressTv.setVisibility(View.VISIBLE);
                    progressTv.setText("Starting direct GGUF download…");
                    backend.downloadCustomGgufUrl(activity, u, new StudioLlamaBackend.ProgressCallback() {
                        @Override public void onProgress(@NonNull String statusText, int percent) {
                            progressTv.setText(statusText);
                        }
                        @Override public void onFinished(boolean success, @NonNull String message) {
                            progressTv.setText(message);
                            Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
                            refreshState.run();
                            if (onUpdated != null) onUpdated.run();
                        }
                    });
                })
                .setNegativeButton("Cancel", null));
        });

        autoFetchSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            StudioAiConfig.setAutoFetchCloudKeyEnabled(activity, isChecked);
            Toast.makeText(activity, isChecked ? "Cloud API key auto-fetch enabled" : "Cloud API key auto-fetch disabled", Toast.LENGTH_SHORT).show();
            refreshState.run();
            if (onUpdated != null) onUpdated.run();
        });

        final boolean[] awaitingPortalKey = { false };
        final String[] clipboardBeforePortal = { "" };

        btnOpenKeyPortal.setOnClickListener(v -> {
            String curUrl = etBaseUrl.getText().toString().trim();
            String curModel = etCloudModel.getText().toString().trim();
            String portalUrl = StudioAiConfig.resolveApiKeyPortalUrl(selectedProviderId[0], curUrl, curModel);
            String portalName = StudioAiConfig.resolvePortalDisplayName(selectedProviderId[0], curUrl, curModel);

            // Snapshot current clipboard so we only auto-capture a newly copied key on return
            clipboardBeforePortal[0] = "";
            try {
                ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip()) {
                    ClipData clip = cm.getPrimaryClip();
                    if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                        clipboardBeforePortal[0] = clip.getItemAt(0).getText().toString().trim();
                    }
                }
            } catch (Throwable ignored) {}

            awaitingPortalKey[0] = true;
            progressTv.setVisibility(View.VISIBLE);
            progressTv.setText("Opening " + portalName + " API keys page — copy your key & return here to auto-fill!");
            try {
                Intent webIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(portalUrl));
                webIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(webIntent);
            } catch (Throwable t) {
                awaitingPortalKey[0] = false;
                progressTv.setText("Could not open browser for " + portalUrl + ": " + t.getMessage());
                Toast.makeText(activity, "Open in browser: " + portalUrl, Toast.LENGTH_LONG).show();
            }
        });

        // Auto-capture newly copied API key from clipboard as soon as user returns from the provider's API key page
        root.getViewTreeObserver().addOnWindowFocusChangeListener(hasFocus -> {
            if (!hasFocus || !awaitingPortalKey[0] || !dialog.isShowing()) return;
            root.postDelayed(() -> {
                if (!awaitingPortalKey[0] || !dialog.isShowing()) return;
                try {
                    ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm == null || !cm.hasPrimaryClip()) return;
                    ClipData clip = cm.getPrimaryClip();
                    if (clip == null || clip.getItemCount() == 0 || clip.getItemAt(0).getText() == null) return;
                    String copied = clip.getItemAt(0).getText().toString().trim();
                    if (copied.isEmpty() || copied.equals(clipboardBeforePortal[0])) return;
                    if (!StudioAiConfig.looksLikeCopiedApiKey(copied, selectedProviderId[0])) return;

                    awaitingPortalKey[0] = false;
                    String curUrl = etBaseUrl.getText().toString().trim();
                    String curModel = etCloudModel.getText().toString().trim();
                    String portalName = StudioAiConfig.resolvePortalDisplayName(selectedProviderId[0], curUrl, curModel);
                    StudioAiConfig.saveCloudConfig(activity, selectedProviderId[0], curUrl, curModel, copied,
                        portalName + " Portal");
                    StudioAiConfig.setBackendMode(activity, StudioAiConfig.BACKEND_CLOUD);
                    etApiKey.setText("•••••••• (auto-fetched)");
                    progressTv.setVisibility(View.VISIBLE);
                    progressTv.setText("✓ Auto-fetched " + portalName + " API key & saved to Secret Safe!");
                    Toast.makeText(activity, "Auto-fetched " + portalName + " API key & saved!", Toast.LENGTH_LONG).show();
                    refreshState.run();
                    if (onUpdated != null) onUpdated.run();
                } catch (Throwable ignored) {}
            }, 180L);
        });

        btnAutoFetchNow.setOnClickListener(v -> {
            progressTv.setVisibility(View.VISIBLE);
            progressTv.setText("Scanning Secret Vault, env vars & ~/.env / ~/.bashrc / ~/.zshrc…");
            new Thread(() -> {
                StudioAiConfig.invalidateAutoFetchCache();
                StudioAiConfig.AutoFetchResult res = StudioAiConfig.autoFetchCloudApiKey(activity, selectedProviderId[0], true);
                activity.runOnUiThread(() -> {
                    if (res == null) {
                        progressTv.setText("No saved Cloud key found locally — tap Get Key ↗ above to fetch one from the provider.");
                        Toast.makeText(activity, "No local key found — tap Get Key ↗ to open the provider's API keys page", Toast.LENGTH_LONG).show();
                    } else {
                        selectedProviderId[0] = res.providerId;
                        StudioAiConfig.CloudPreset p = StudioAiConfig.findCloudPreset(res.providerId);
                        btnPreset.setText("Preset: " + (p != null ? p.label : res.providerId));
                        etBaseUrl.setText(res.baseUrl);
                        etCloudModel.setText(res.model);
                        etApiKey.setText("•••••••• (auto-fetched)");
                        progressTv.setText("Auto-fetched key from " + res.sourceLabel);
                        Toast.makeText(activity, "Auto-fetched " + res.providerId + " key from " + res.sourceLabel, Toast.LENGTH_LONG).show();
                    }
                    refreshState.run();
                    if (onUpdated != null) onUpdated.run();
                });
            }).start();
        });

        btnFetchCloudModels.setOnClickListener(v -> {
            String url = etBaseUrl.getText().toString().trim();
            String key = etApiKey.getText().toString().trim();
            if (key.isEmpty() || key.startsWith("••••")) {
                StudioAiConfig.EffectiveCloudConfig eff = StudioAiConfig.resolveEffectiveCloudConfig(activity);
                key = eff.apiKey;
            }
            if (key.isEmpty()) {
                Toast.makeText(activity, "Tap Get Key ↗ or enter an API key first", Toast.LENGTH_SHORT).show();
                return;
            }
            progressTv.setVisibility(View.VISIBLE);
            progressTv.setText("Fetching live models from " + url + "…");
            backend.fetchAvailableModels(activity, url, key, false, (models, error) -> {
                if (error != null || models.isEmpty()) {
                    progressTv.setText(error != null ? error : "Endpoint returned no models.");
                    Toast.makeText(activity, progressTv.getText(), Toast.LENGTH_SHORT).show();
                    return;
                }
                progressTv.setText("Loaded " + models.size() + " available Cloud model(s)");
                String[] arr = models.toArray(new String[0]);
                StudioDialogs.show(activity, StudioDialogs.builder(activity)
                    .setTitle("Select Cloud Model")
                    .setItems(arr, (d, which) -> {
                        etCloudModel.setText(arr[which]);
                        Toast.makeText(activity, "Selected " + arr[which], Toast.LENGTH_SHORT).show();
                        refreshState.run();
                    })
                    .setNegativeButton("Cancel", null));
            });
        });

        btnPreset.setOnClickListener(v -> {
            String[] labels = new String[StudioAiConfig.CLOUD_PRESETS.size()];
            for (int i = 0; i < StudioAiConfig.CLOUD_PRESETS.size(); i++) {
                StudioAiConfig.CloudPreset p = StudioAiConfig.CLOUD_PRESETS.get(i);
                labels[i] = p.label + " (" + p.defaultModel + ")";
            }
            StudioDialogs.show(activity, StudioDialogs.builder(activity)
                .setTitle("Select Cloud Preset")
                .setItems(labels, (d, which) -> {
                    StudioAiConfig.CloudPreset p = StudioAiConfig.CLOUD_PRESETS.get(which);
                    selectedProviderId[0] = p.id;
                    btnPreset.setText("Preset: " + p.label);
                    etBaseUrl.setText(p.baseUrl);
                    etCloudModel.setText(p.defaultModel);
                    btnOpenKeyPortal.setText("Get " + p.shortPortalName + " Key ↗");
                    String portalHint = p.apiKeyPortalUrl.isEmpty()
                        ? "○ Enter your custom endpoint URL and API key below"
                        : "○ Tap \"Get " + p.shortPortalName + " Key ↗\" to open " + p.apiKeyPortalUrl;
                    cloudKeySourceTv.setText(portalHint);
                })
                .setNegativeButton("Cancel", null));
        });

        btnSaveCloud.setOnClickListener(v -> {
            String url = etBaseUrl.getText().toString().trim();
            String model = etCloudModel.getText().toString().trim();
            String key = etApiKey.getText().toString().trim();
            if (key.startsWith("••••")) key = null;
            StudioAiConfig.saveCloudConfig(activity, selectedProviderId[0], url, model, key, "Manual Entry");
            StudioAiConfig.setBackendMode(activity, StudioAiConfig.BACKEND_CLOUD);
            Toast.makeText(activity, "Cloud AI saved & active (" + model + ")", Toast.LENGTH_SHORT).show();
            refreshState.run();
            if (onUpdated != null) onUpdated.run();
        });

        btnSavePrompt.setOnClickListener(v -> {
            StudioAiConfig.setAiName(activity, etAiName.getText().toString());
            StudioAiConfig.setCustomSystemPrompt(activity, etSystemPrompt.getText().toString());
            Toast.makeText(activity, "Saved AI identity & instructions", Toast.LENGTH_SHORT).show();
            refreshState.run();
            if (onUpdated != null) onUpdated.run();
        });

        btnResetPrompt.setOnClickListener(v -> {
            StudioAiConfig.resetCustomSystemPrompt(activity);
            etSystemPrompt.setText(StudioAiConfig.getEffectiveSystemPrompt(activity));
            Toast.makeText(activity, "Instructions reset to default", Toast.LENGTH_SHORT).show();
            refreshState.run();
            if (onUpdated != null) onUpdated.run();
        });

        refreshState.run();
        dialog.show();
    }

    private static void showCatalogDialog(@NonNull Activity activity,
                                          @NonNull StudioLlamaBackend backend,
                                          @NonNull TextView progressTv,
                                          @NonNull Runnable refreshState,
                                          @Nullable Runnable onUpdated) {
        List<StudioAiConfig.CatalogModel> visible = StudioAiConfig.getVisibleCatalogModels(activity);
        boolean hasHidden = !StudioAiConfig.getHiddenCatalogFiles(activity).isEmpty();
        if (visible.isEmpty()) {
            StudioDialogs.show(activity, StudioDialogs.builder(activity)
                .setTitle("Model Catalog")
                .setMessage("All catalog entries are currently hidden.")
                .setPositiveButton("Restore All", (d, w) -> {
                    StudioAiConfig.restoreHiddenCatalogModels(activity);
                    showCatalogDialog(activity, backend, progressTv, refreshState, onUpdated);
                })
                .setNegativeButton("Close", null));
            return;
        }
        String[] labels = new String[visible.size()];
        for (int i = 0; i < visible.size(); i++) {
            StudioAiConfig.CatalogModel cm = visible.get(i);
            labels[i] = cm.displayName + " (" + cm.sizeLabel + ")\n" + cm.description;
        }
        MaterialAlertDialogBuilder builder = StudioDialogs.builder(activity)
            .setTitle("Model Catalog")
            .setItems(labels, (d, which) -> {
                StudioAiConfig.CatalogModel chosen = visible.get(which);
                StudioDialogs.show(activity, StudioDialogs.builder(activity)
                    .setTitle(chosen.displayName)
                    .setMessage(chosen.description + "\n\nSize: " + chosen.sizeLabel)
                    .setPositiveButton("Download", (d2, w2) -> {
                        progressTv.setVisibility(View.VISIBLE);
                        progressTv.setText("Downloading " + chosen.displayName + "…");
                        backend.downloadCatalogModel(activity, chosen, new StudioLlamaBackend.ProgressCallback() {
                            @Override public void onProgress(@NonNull String statusText, int percent) {
                                progressTv.setText(statusText);
                            }
                            @Override public void onFinished(boolean success, @NonNull String message) {
                                progressTv.setText(message);
                                Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
                                refreshState.run();
                                if (onUpdated != null) onUpdated.run();
                            }
                        });
                    })
                    .setNeutralButton("Remove Option", (d2, w2) -> {
                        StudioAiConfig.hideCatalogModel(activity, chosen.fileName);
                        Toast.makeText(activity, "Removed from catalog options", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("Cancel", null));
            })
            .setNegativeButton("Close", null);
        if (hasHidden) {
            builder.setNeutralButton("Restore Hidden", (d, w) -> {
                StudioAiConfig.restoreHiddenCatalogModels(activity);
                showCatalogDialog(activity, backend, progressTv, refreshState, onUpdated);
            });
        }
        StudioDialogs.show(activity, builder);
    }

    private static TextView makeSectionHeader(@NonNull Context ctx, @NonNull String text, int color, float density) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(color);
        tv.setTextSize(10f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, (int) (5 * density));
        return tv;
    }

    private static EditText makeDialogInput(@NonNull Context ctx, @NonNull String hint, @NonNull String value,
                                            boolean password, float density) {
        EditText et = new EditText(ctx);
        et.setHint(hint);
        et.setText(value);
        et.setTextColor(0xFFECEFF1);
        et.setHintTextColor(0xFF7B8794);
        et.setTextSize(12.5f);
        et.setSingleLine(true);
        et.setInputType(password
            ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
            : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        et.setPadding((int) (10 * density), (int) (8 * density), (int) (10 * density), (int) (8 * density));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF101318);
        bg.setCornerRadius(10f * density);
        bg.setStroke((int) (1f * density), 0xFF2B313B);
        et.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (7 * density);
        et.setLayoutParams(lp);
        return et;
    }

    private static Button makeDialogButton(@NonNull Context ctx, @NonNull String text, int bgColor, float density) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(0xFFFFFFFF);
        b.setTextSize(12f);
        b.setMinHeight((int) (36 * density));
        b.setPadding((int) (10 * density), (int) (6 * density), (int) (10 * density), (int) (6 * density));
        styleDialogButton(b, bgColor, density);
        return b;
    }

    private static void styleDialogButton(@NonNull Button b, int bgColor, float density) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(10f * density);
        b.setBackground(gd);
    }
}
