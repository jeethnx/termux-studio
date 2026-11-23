package com.termux.app.custom;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.app.Activity;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.RenderEffect;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxActivity;

import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Global centered "Loading..." overlay matching the active studio theme color, with the three
 * ellipsis dots animating in a smooth, looped one-by-one jump while graying out and locking
 * interaction on the underlying interface until fully ready.
 */
public final class StudioLoadingOverlay {

    public static final String REASON_DEFAULT = "default";
    public static final String REASON_BOOT = "boot";
    public static final String REASON_BOOTSTRAP = "bootstrap";
    public static final String REASON_PROOT = "proot";
    public static final String REASON_PROOT_SETUP = "proot_setup";
    public static final String REASON_REMOTE = "remote";
    public static final String REASON_X11 = "x11";
    public static final String REASON_PERMISSIONS = "permissions";
    public static final String REASON_CODE_PREVIEW = "code_preview";

    private static final int GRAY_SCRIM_COLOR = 0xB8101216;
    private static final long DOT_UP_MS = 180L;
    private static final long DOT_DOWN_MS = 180L;
    private static final long DOT_STAGGER_MS = 140L;
    private static final long CYCLE_PAUSE_MS = 260L;

    private static final WeakHashMap<Activity, StudioLoadingOverlay> sActivityOverlays = new WeakHashMap<>();

    private final Activity mActivity;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Set<String> mActiveReasons = new HashSet<>();

    private FrameLayout mContainer;
    private TextView mWordView;
    private final TextView[] mDots = new TextView[3];
    private boolean mAnimating = false;
    private AnimatorSet mCurrentCycle;
    private boolean mGrayedOutApplied = false;

    private final Runnable mRestartCycleRunnable = this::runDotWaveCycle;

    public StudioLoadingOverlay(@NonNull Activity activity) {
        mActivity = activity;
    }

    /** Shows the global grayed-out Loading... overlay on any Activity (TermuxActivity or Settings/etc.). */
    public static void showGlobal(@Nullable Activity activity, @NonNull String reason) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (activity instanceof TermuxActivity) {
            NativeUpgradeController ctrl = ((TermuxActivity) activity).getNativeUpgradeController();
            if (ctrl != null) {
                ctrl.showLoadingOverlay(reason);
                return;
            }
        }
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            StudioLoadingOverlay overlay = sActivityOverlays.get(activity);
            if (overlay == null) {
                overlay = new StudioLoadingOverlay(activity);
                overlay.attach();
                sActivityOverlays.put(activity, overlay);
            }
            overlay.show(reason);
        });
    }

    /** Hides the global loading reason on any Activity. */
    public static void hideGlobal(@Nullable Activity activity, @NonNull String reason) {
        if (activity == null) return;
        if (activity instanceof TermuxActivity) {
            NativeUpgradeController ctrl = ((TermuxActivity) activity).getNativeUpgradeController();
            if (ctrl != null) {
                ctrl.hideLoadingOverlay(reason);
                return;
            }
        }
        activity.runOnUiThread(() -> {
            StudioLoadingOverlay overlay = sActivityOverlays.get(activity);
            if (overlay != null) {
                overlay.hide(reason);
            }
        });
    }

    public void attach() {
        mContainer = mActivity.findViewById(R.id.studio_loading_overlay);
        if (mContainer == null) {
            ViewGroup content = mActivity.findViewById(android.R.id.content);
            if (content == null) return;
            mContainer = new FrameLayout(mActivity);
            mContainer.setId(R.id.studio_loading_overlay);
            mContainer.setVisibility(View.GONE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                mContainer.setElevation(StudioThemeEngine.dpToPx(mActivity, 24));
            }
            content.addView(mContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        mContainer.removeAllViews();
        mContainer.setBackgroundColor(GRAY_SCRIM_COLOR);
        mContainer.setClickable(true);
        mContainer.setFocusable(true);
        mContainer.setOnTouchListener((v, event) -> true);

        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClipChildren(false);
        row.setClipToPadding(false);

        mWordView = makeLabel("Loading");
        row.addView(mWordView);

        for (int i = 0; i < mDots.length; i++) {
            TextView dot = makeLabel(".");
            mDots[i] = dot;
            row.addView(dot);
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        mContainer.setClipChildren(false);
        mContainer.addView(row, lp);

        applyTheme();
    }

    @NonNull
    private TextView makeLabel(@NonNull String text) {
        TextView tv = new TextView(mActivity);
        tv.setText(text);
        tv.setTextSize(34f);
        tv.setTypeface(Typeface.create("sans-serif-rounded", Typeface.BOLD));
        tv.setIncludeFontPadding(false);
        return tv;
    }

    public void applyTheme() {
        if (mContainer == null) return;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        int textColor = palette.primary;
        if (mWordView != null) mWordView.setTextColor(textColor);
        for (TextView dot : mDots) {
            if (dot != null) dot.setTextColor(textColor);
        }
        StudioFontHelper.applyGlobalFont(mActivity, mContainer);
        if (mWordView != null) mWordView.setTypeface(mWordView.getTypeface(), Typeface.BOLD);
        for (TextView dot : mDots) {
            if (dot != null) dot.setTypeface(dot.getTypeface(), Typeface.BOLD);
        }
    }

    public boolean isShowing() {
        return mContainer != null && mContainer.getVisibility() == View.VISIBLE;
    }

    public boolean hasReason(@NonNull String reason) {
        synchronized (mActiveReasons) {
            return mActiveReasons.contains(reason);
        }
    }

    public void show() {
        show(REASON_DEFAULT);
    }

    public void show(@NonNull String reason) {
        synchronized (mActiveReasons) {
            mActiveReasons.add(reason);
        }
        mActivity.runOnUiThread(() -> {
            if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
            if (mContainer == null) attach();
            if (mContainer == null) return;
            applyTheme();
            setUnderlyingInterfaceGrayedOut(true);
            mContainer.animate().cancel();
            mContainer.setAlpha(1f);
            mContainer.setVisibility(View.VISIBLE);
            mContainer.bringToFront();
            startDotLoop();
        });
    }

    public void hide() {
        hide(REASON_DEFAULT);
    }

    public void hide(@NonNull String reason) {
        boolean stillActive;
        synchronized (mActiveReasons) {
            mActiveReasons.remove(reason);
            stillActive = !mActiveReasons.isEmpty();
        }
        if (stillActive) return;
        hideNow();
    }

    public void forceHideAll() {
        synchronized (mActiveReasons) {
            mActiveReasons.clear();
        }
        hideNow();
    }

    private void hideNow() {
        mActivity.runOnUiThread(() -> {
            stopDotLoop();
            setUnderlyingInterfaceGrayedOut(false);
            if (mContainer == null || mContainer.getVisibility() != View.VISIBLE) return;
            mContainer.animate().cancel();
            mContainer.animate()
                .alpha(0f)
                .setDuration(150L)
                .withEndAction(() -> {
                    boolean stillActive;
                    synchronized (mActiveReasons) {
                        stillActive = !mActiveReasons.isEmpty();
                    }
                    if (!stillActive && mContainer != null) {
                        mContainer.setVisibility(View.GONE);
                        mContainer.setAlpha(1f);
                    }
                })
                .start();
        });
    }

    private void setUnderlyingInterfaceGrayedOut(boolean grayed) {
        if (mGrayedOutApplied == grayed) return;
        mGrayedOutApplied = grayed;

        View[] targets;
        if (mActivity instanceof TermuxActivity) {
            targets = new View[]{
                mActivity.findViewById(R.id.drawer_layout),
                mActivity.findViewById(R.id.terminal_toolbar_view_pager),
                mActivity.findViewById(R.id.floating_server_pill)
            };
        } else {
            ViewGroup content = mActivity.findViewById(android.R.id.content);
            View first = (content != null && content.getChildCount() > 0 && content.getChildAt(0) != mContainer)
                ? content.getChildAt(0) : null;
            targets = new View[]{first};
        }

        for (View target : targets) {
            if (target == null) continue;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (grayed) {
                    ColorMatrix cm = new ColorMatrix();
                    cm.setSaturation(0f);
                    float dim = 0.55f;
                    ColorMatrix scale = new ColorMatrix(new float[]{
                        dim, 0, 0, 0, 0,
                        0, dim, 0, 0, 0,
                        0, 0, dim, 0, 0,
                        0, 0, 0, 1, 0
                    });
                    cm.postConcat(scale);
                    target.setRenderEffect(RenderEffect.createColorFilterEffect(new ColorMatrixColorFilter(cm)));
                } else {
                    target.setRenderEffect(null);
                }
            } else {
                target.setAlpha(grayed ? 0.35f : 1.0f);
            }
        }
    }

    public void destroy() {
        stopDotLoop();
        setUnderlyingInterfaceGrayedOut(false);
        if (mContainer != null) mContainer.animate().cancel();
        sActivityOverlays.remove(mActivity);
    }

    private void startDotLoop() {
        if (mAnimating) return;
        mAnimating = true;
        resetDots();
        runDotWaveCycle();
    }

    private void stopDotLoop() {
        mAnimating = false;
        mHandler.removeCallbacks(mRestartCycleRunnable);
        if (mCurrentCycle != null) {
            mCurrentCycle.cancel();
            mCurrentCycle = null;
        }
        resetDots();
    }

    private void resetDots() {
        for (TextView dot : mDots) {
            if (dot != null) dot.setTranslationY(0f);
        }
    }

    private void runDotWaveCycle() {
        if (!mAnimating || mContainer == null || mContainer.getVisibility() != View.VISIBLE) return;

        float jumpPx = -StudioThemeEngine.dpToPx(mActivity, 10);
        AnimatorSet cycle = new AnimatorSet();
        Animator[] dotAnims = new Animator[mDots.length];

        for (int i = 0; i < mDots.length; i++) {
            TextView dot = mDots[i];
            if (dot == null) continue;
            ObjectAnimator up = ObjectAnimator.ofFloat(dot, View.TRANSLATION_Y, 0f, jumpPx);
            up.setDuration(DOT_UP_MS);
            up.setInterpolator(new DecelerateInterpolator());

            ObjectAnimator down = ObjectAnimator.ofFloat(dot, View.TRANSLATION_Y, jumpPx, 0f);
            down.setDuration(DOT_DOWN_MS);
            down.setInterpolator(new AccelerateInterpolator());

            AnimatorSet single = new AnimatorSet();
            single.playSequentially(up, down);
            single.setStartDelay(i * DOT_STAGGER_MS);
            dotAnims[i] = single;
        }

        cycle.playTogether(dotAnims);
        cycle.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (mAnimating) {
                    mHandler.postDelayed(mRestartCycleRunnable, CYCLE_PAUSE_MS);
                }
            }
        });
        mCurrentCycle = cycle;
        cycle.start();
    }
}
