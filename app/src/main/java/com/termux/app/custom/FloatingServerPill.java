package com.termux.app.custom;

import android.annotation.SuppressLint;
import android.graphics.drawable.GradientDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.termux.R;
import com.termux.app.TermuxActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * The draggable stadium pill ({@code @+id/floating_server_pill}) that floats above the extra keys bar while
 * 1+ SFTP / FTP servers are connected, showing the server icon and the number of active servers.
 * <ul>
 *   <li>Fades in / out as servers connect and disconnect (GONE while there are none).</li>
 *   <li>Can be dragged anywhere inside the terminal area, so it never has to block terminal text; the
 *   position survives activity re-creation (theme / font changes).</li>
 *   <li>Tap: one connected server with a web interface opens the sandbox directly, otherwise the
 *   quick-switch sheet lists the connected servers.</li>
 * </ul>
 */
public final class FloatingServerPill {

    /** Kept across activity re-creation. */
    private static float sTranslationX = 0f;
    private static float sTranslationY = 0f;

    private final TermuxActivity mActivity;
    private View mPill;
    private TextView mCount;
    private ViewGroup mParent;
    private List<RemoteServerManager.Server> mConnected = new ArrayList<>();

    private final View.OnLayoutChangeListener mLayoutListener =
        (v, l, t, r, b, ol, ot, or, ob) -> applyStoredTranslation();

    public FloatingServerPill(@NonNull TermuxActivity activity) {
        mActivity = activity;
    }

    @SuppressLint("ClickableViewAccessibility")
    public void attach() {
        mPill = mActivity.findViewById(R.id.floating_server_pill);
        if (mPill == null) return;
        mCount = mPill.findViewById(R.id.floating_server_count);
        mParent = (ViewGroup) mPill.getParent();
        mParent.addOnLayoutChangeListener(mLayoutListener);

        applyTheme();
        mPill.setOnTouchListener(new DragTouchListener());
    }

    public void detach() {
        if (mParent != null) mParent.removeOnLayoutChangeListener(mLayoutListener);
        if (mPill != null) mPill.animate().cancel();
    }

    /** Palette container fill + 2dp primary stroke, 999dp stadium corners, palette text, studio font. */
    public void applyTheme() {
        if (mPill == null) return;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.RECTANGLE);
        background.setCornerRadius(StudioThemeEngine.dpToPx(mActivity, 999));
        background.setColor(palette.container);
        background.setStroke(StudioThemeEngine.dpToPx(mActivity, 2), palette.primary);
        mPill.setBackground(background);
        mPill.setClipToOutline(true);
        if (mCount != null) mCount.setTextColor(palette.onContainer);
        StudioFontHelper.applyGlobalFont(mActivity, mPill);
    }

    public void update(@NonNull List<RemoteServerManager.Server> connected) {
        mConnected = new ArrayList<>(connected);
        if (mPill == null) return;

        if (mCount != null) mCount.setText(String.valueOf(connected.size()));

        if (!connected.isEmpty()) {
            if (mPill.getVisibility() != View.VISIBLE) {
                mPill.setAlpha(0f);
                mPill.setScaleX(0.8f);
                mPill.setScaleY(0.8f);
                mPill.setVisibility(View.VISIBLE);
                mPill.post(this::applyStoredTranslation);
            }
            mPill.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220L).start();
        } else if (mPill.getVisibility() == View.VISIBLE) {
            mPill.animate().alpha(0f).scaleX(0.8f).scaleY(0.8f).setDuration(180L).withEndAction(() -> {
                if (mConnected.isEmpty()) mPill.setVisibility(View.GONE);
            }).start();
        }
    }

    private void onPillClicked() {
        if (mConnected.isEmpty()) return;
        if (mConnected.size() == 1) {
            RemoteServerManager.Server server = mConnected.get(0);
            if (server.getUiUrl() != null) {
                RemoteServerManager.getInstance(mActivity).openSandbox(mActivity, server.id);
            } else {
                RemoteServerSheet.show(mActivity, false);
            }
            return;
        }
        RemoteServerSheet.show(mActivity, true); // quick switch between the connected servers
    }

    /** Keep the stored drag offset inside the parent so the pill can never end up off-screen. */
    private void applyStoredTranslation() {
        if (mPill == null || mParent == null || mParent.getWidth() == 0 || mPill.getWidth() == 0) return;
        mPill.setTranslationX(clampX(sTranslationX));
        mPill.setTranslationY(clampY(sTranslationY));
    }

    private float clampX(float tx) {
        float min = -mPill.getLeft();
        float max = mParent.getWidth() - mPill.getWidth() - mPill.getLeft();
        return Math.max(min, Math.min(tx, max));
    }

    private float clampY(float ty) {
        float min = -mPill.getTop();
        float max = mParent.getHeight() - mPill.getHeight() - mPill.getTop();
        return Math.max(min, Math.min(ty, max));
    }

    private final class DragTouchListener implements View.OnTouchListener {
        private float mDownRawX;
        private float mDownRawY;
        private float mStartTx;
        private float mStartTy;
        private boolean mDragging;

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            int slop = ViewConfiguration.get(v.getContext()).getScaledTouchSlop();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    mDownRawX = event.getRawX();
                    mDownRawY = event.getRawY();
                    mStartTx = v.getTranslationX();
                    mStartTy = v.getTranslationY();
                    mDragging = false;
                    v.setPressed(true);
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - mDownRawX;
                    float dy = event.getRawY() - mDownRawY;
                    if (!mDragging && Math.hypot(dx, dy) > slop) {
                        mDragging = true;
                        if (mParent != null) mParent.requestDisallowInterceptTouchEvent(true);
                    }
                    if (mDragging) {
                        v.setTranslationX(clampX(mStartTx + dx));
                        v.setTranslationY(clampY(mStartTy + dy));
                    }
                    return true;
                }

                case MotionEvent.ACTION_UP:
                    v.setPressed(false);
                    if (mDragging) {
                        sTranslationX = v.getTranslationX();
                        sTranslationY = v.getTranslationY();
                    } else {
                        v.performClick();
                        onPillClicked();
                    }
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    v.setPressed(false);
                    if (mDragging) {
                        sTranslationX = v.getTranslationX();
                        sTranslationY = v.getTranslationY();
                    }
                    return true;

                default:
                    return false;
            }
        }
    }
}
