package com.termux.app.custom;

import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.termux.R;
import com.termux.app.TermuxActivity;

import java.util.List;

/**
 * Half-screen black transparent drop-down panel showing live terminal / session / task / script
 * errors, divided by fading black lines and color-coded by severity:
 * <ul>
 *   <li>White ({@code #FFFFFFFF}) — minor issues</li>
 *   <li>Orange ({@code #FFFF9800}) — medium-to-low errors</li>
 *   <li>Red ({@code #FFFF4444}) — major errors, crashes, and failures</li>
 * </ul>
 */
public final class StudioErrorLogPanel {

    private static final int COLOR_PANEL_BG = 0xC4090B0E;
    private static final int COLOR_MINOR = 0xFFFFFFFF;
    private static final int COLOR_MEDIUM = 0xFFFF9800;
    private static final int COLOR_MAJOR = 0xFFFF4444;
    private static final int COLOR_TIME = 0x99ECEFF1;

    private final TermuxActivity mActivity;
    private final StudioErrorLogManager mManager;

    private View mScrim;
    private LinearLayout mPanelRoot;
    private TextView mStatusChip;
    private TextView mToggleBtn;
    private ScrollView mScrollView;
    private LinearLayout mListContainer;
    private boolean mOpen = false;

    private final StudioErrorLogManager.Listener mListener = this::refreshContents;

    public StudioErrorLogPanel(@NonNull TermuxActivity activity) {
        mActivity = activity;
        mManager = StudioErrorLogManager.getInstance(activity);
    }

    private int dp(int value) {
        return StudioThemeEngine.dpToPx(mActivity, value);
    }

    public void attach() {
        mScrim = mActivity.findViewById(R.id.studio_error_log_scrim);
        FrameLayout host = mActivity.findViewById(R.id.studio_error_log_panel_host);
        if (host == null) return;

        host.removeAllViews();
        if (mScrim != null) {
            mScrim.setOnClickListener(v -> hide());
        }

        mPanelRoot = new LinearLayout(mActivity);
        mPanelRoot.setOrientation(LinearLayout.VERTICAL);
        mPanelRoot.setBackground(panelBackground());
        mPanelRoot.setClickable(true);
        mPanelRoot.setFocusable(true);
        mPanelRoot.setPadding(dp(14), dp(12), dp(12), dp(12));

        // Top row: Title + LIVE/OFF pill + close button
        LinearLayout headerTop = new LinearLayout(mActivity);
        headerTop.setOrientation(LinearLayout.HORIZONTAL);
        headerTop.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(mActivity);
        title.setText("Error Log");
        title.setTextSize(15f);
        title.setTypeface(Typeface.create("sans-serif-rounded", Typeface.BOLD));
        title.setTextColor(Color.WHITE);
        headerTop.addView(title);

        mStatusChip = new TextView(mActivity);
        mStatusChip.setTextSize(10f);
        mStatusChip.setPadding(dp(7), dp(2), dp(7), dp(2));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.setMarginStart(dp(6));
        headerTop.addView(mStatusChip, statusLp);

        View spacer = new View(mActivity);
        headerTop.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView closeBtn = headerAction("\u2715", v -> hide());
        headerTop.addView(closeBtn);
        mPanelRoot.addView(headerTop);

        // Action row: Turn On/Off + Clear (compact for vertical half-width drawer)
        LinearLayout headerActions = new LinearLayout(mActivity);
        headerActions.setOrientation(LinearLayout.HORIZONTAL);
        headerActions.setGravity(Gravity.CENTER_VERTICAL);
        headerActions.setPadding(0, dp(4), 0, dp(8));

        mToggleBtn = headerAction("Turn Off", v -> {
            mManager.toggleEnabled();
            refreshContents();
        });
        headerActions.addView(mToggleBtn);

        TextView clearBtn = headerAction("Clear", v -> mManager.clear());
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clearLp.setMarginStart(dp(6));
        headerActions.addView(clearBtn, clearLp);

        mPanelRoot.addView(headerActions);
        mPanelRoot.addView(fadingWhiteDivider());

        // Scrollable live error feed
        mScrollView = new ScrollView(mActivity);
        mScrollView.setVerticalScrollBarEnabled(true);
        mScrollView.setFillViewport(false);
        mListContainer = new LinearLayout(mActivity);
        mListContainer.setOrientation(LinearLayout.VERTICAL);
        mListContainer.setPadding(0, dp(6), 0, dp(6));
        mScrollView.addView(mListContainer);

        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        mPanelRoot.addView(mScrollView, scrollLp);

        host.addView(mPanelRoot, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        mManager.addListener(mListener);
    }

    public void detach() {
        mManager.removeListener(mListener);
        mManager.setPanelOpen(false);
    }

    public boolean isOpen() {
        return mOpen;
    }

    public void show() {
        FrameLayout host = mActivity.findViewById(R.id.studio_error_log_panel_host);
        View parent = host != null ? (View) host.getParent() : null;
        if (host == null || parent == null) return;

        mOpen = true;
        mManager.setPanelOpen(true);
        refreshContents();

        // Longways (vertical) half-screen width, full vertical height
        int halfWidth = Math.max(dp(200), parent.getWidth() / 2);
        int fullHeight = parent.getHeight() > 0 ? parent.getHeight() : dp(560);
        ViewGroup.LayoutParams lp = host.getLayoutParams();
        if (lp.width != halfWidth || lp.height != ViewGroup.LayoutParams.MATCH_PARENT) {
            lp.width = halfWidth;
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
            host.setLayoutParams(lp);
        }

        if (mScrim != null) {
            mScrim.animate().cancel();
            mScrim.setAlpha(0f);
            mScrim.setVisibility(View.VISIBLE);
            mScrim.animate().alpha(1f).setDuration(180L).start();
        }

        host.animate().cancel();
        host.setVisibility(View.VISIBLE);
        host.setTranslationX(0f);
        host.setTranslationY(-fullHeight);
        host.animate()
            .translationY(0f)
            .setDuration(240L)
            .setInterpolator(new DecelerateInterpolator())
            .start();
    }

    public void hide() {
        if (!mOpen) return;
        mOpen = false;
        mManager.setPanelOpen(false);

        FrameLayout host = mActivity.findViewById(R.id.studio_error_log_panel_host);
        if (mScrim != null) {
            mScrim.animate().cancel();
            mScrim.animate().alpha(0f).setDuration(160L).withEndAction(() -> {
                if (!mOpen && mScrim != null) mScrim.setVisibility(View.GONE);
            }).start();
        }
        if (host != null) {
            int h = host.getHeight() > 0 ? host.getHeight() : dp(560);
            host.animate().cancel();
            host.animate()
                .translationY(-h)
                .setDuration(200L)
                .withEndAction(() -> {
                    if (!mOpen) {
                        host.setVisibility(View.GONE);
                        host.setTranslationY(0f);
                    }
                })
                .start();
        }
    }

    private void refreshContents() {
        if (mListContainer == null) return;

        boolean enabled = mManager.isEnabled();
        if (mStatusChip != null) {
            mStatusChip.setText(enabled ? "LIVE" : "OFF");
            mStatusChip.setTextColor(enabled ? 0xFFFFFFFF : 0xFF888888);
            GradientDrawable pill = new GradientDrawable();
            pill.setCornerRadius(dp(999));
            pill.setColor(enabled ? 0x33FFFFFF : 0x22888888);
            mStatusChip.setBackground(pill);
        }
        if (mToggleBtn != null) {
            mToggleBtn.setText(enabled ? "Turn Off" : "Turn On");
        }

        List<StudioErrorLogManager.Entry> entries = mManager.getEntries();
        mListContainer.removeAllViews();

        if (entries.isEmpty()) {
            TextView empty = new TextView(mActivity);
            empty.setText(enabled
                ? "No terminal, session, or task errors recorded."
                : "Error recording is turned off.");
            empty.setTextColor(0x99ECEFF1);
            empty.setTextSize(13f);
            empty.setPadding(dp(4), dp(14), dp(4), dp(14));
            mListContainer.addView(empty);
        } else {
            for (int i = 0; i < entries.size(); i++) {
                StudioErrorLogManager.Entry entry = entries.get(i);
                mListContainer.addView(buildEntryRow(entry));
                if (i + 1 < entries.size()) {
                    mListContainer.addView(fadingWhiteDivider());
                }
            }
            if (mOpen && mScrollView != null) {
                mScrollView.post(() -> mScrollView.fullScroll(View.FOCUS_DOWN));
            }
        }

        StudioFontHelper.applyGlobalFont(mActivity, mPanelRoot);
    }

    @NonNull
    private View buildEntryRow(@NonNull StudioErrorLogManager.Entry entry) {
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(4), dp(8), dp(4), dp(8));

        LinearLayout meta = new LinearLayout(mActivity);
        meta.setOrientation(LinearLayout.HORIZONTAL);
        meta.setGravity(Gravity.CENTER_VERTICAL);

        TextView timeView = new TextView(mActivity);
        timeView.setText(entry.getFormattedTime());
        timeView.setTextSize(11f);
        timeView.setTypeface(Typeface.MONOSPACE);
        timeView.setTextColor(COLOR_TIME);
        meta.addView(timeView);

        TextView srcView = new TextView(mActivity);
        srcView.setText("  ·  " + entry.source);
        srcView.setTextSize(11f);
        srcView.setTextColor(severityColor(entry.severity));
        srcView.setAlpha(0.85f);
        meta.addView(srcView);

        View metaSpacer = new View(mActivity);
        meta.addView(metaSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView aiFixBtn = new TextView(mActivity);
        aiFixBtn.setText("AI Fix");
        aiFixBtn.setTextSize(10f);
        aiFixBtn.setTypeface(Typeface.DEFAULT_BOLD);
        aiFixBtn.setTextColor(Color.WHITE);
        aiFixBtn.setPadding(dp(7), dp(2), dp(7), dp(2));
        GradientDrawable fixBg = new GradientDrawable();
        fixBg.setCornerRadius(dp(999));
        fixBg.setColor(StudioThemeEngine.getActivePalette(mActivity).primary);
        aiFixBtn.setBackground(fixBg);
        aiFixBtn.setClickable(true);
        aiFixBtn.setFocusable(true);
        aiFixBtn.setOnClickListener(v -> showAiErrorFixDialog(entry));
        meta.addView(aiFixBtn);

        row.addView(meta);

        TextView msgView = new TextView(mActivity);
        msgView.setText(entry.message);
        msgView.setTextSize(13f);
        msgView.setTextColor(severityColor(entry.severity));
        msgView.setPadding(0, dp(2), 0, 0);
        row.addView(msgView);

        return row;
    }

    private void showAiErrorFixDialog(@NonNull StudioErrorLogManager.Entry entry) {
        if (mActivity.isFinishing() || mActivity.isDestroyed()) return;

        LinearLayout container = new LinearLayout(mActivity);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        container.setPadding(pad, dp(10), pad, dp(10));

        TextView body = new TextView(mActivity);
        body.setTextSize(13f);
        body.setTextColor(0xFFECEFF1);
        body.setText("Analyzing error with " + StudioAiHealthMonitor.describeLoadedAi(mActivity) + "…");
        container.addView(body);

        LinearLayout actionRow = new LinearLayout(mActivity);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        actionRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(12);
        container.addView(actionRow, rowLp);

        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        TextView copyFixBtn = makeDoctorChip("Copy", 0xFF2D333C, 0xFFD0D7DE);
        TextView insertFixBtn = makeDoctorChip("Insert", 0xFF2D333C, palette.primaryLight);
        TextView runFixBtn = makeDoctorChip("Run Fix", palette.primary, 0xFF0E1116);
        actionRow.addView(copyFixBtn);
        actionRow.addView(insertFixBtn);
        actionRow.addView(runFixBtn);

        com.google.android.material.dialog.MaterialAlertDialogBuilder builder =
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("AI Error Doctor")
                .setView(container)
                .setPositiveButton("Close", null);

        androidx.appcompat.app.AlertDialog dialog = StudioDialogHelper.showThemedDialog(mActivity, builder);
        StudioAiAppOptimizer.diagnoseErrorWithLoadedAi(
            mActivity,
            entry.source,
            entry.message,
            diagnosis -> {
                if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
                StringBuilder sb = new StringBuilder();
                sb.append(diagnosis.fromLoadedAi ? "[Loaded AI Diagnosis]\n" : "[Instant Local Diagnosis]\n");
                sb.append(diagnosis.explanation);
                if (diagnosis.suggestedCommand != null && !diagnosis.suggestedCommand.isEmpty()
                    && StudioAiAppOptimizer.isCommandSafeForOneTap(diagnosis.suggestedCommand)) {
                    final String fixCmd = diagnosis.suggestedCommand;
                    sb.append("\n\nSuggested fix command:\n$ ").append(fixCmd);
                    actionRow.setVisibility(View.VISIBLE);
                    copyFixBtn.setOnClickListener(v -> {
                        try {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                mActivity.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("AI Fix", fixCmd));
                                android.widget.Toast.makeText(mActivity, "Copied fix command", android.widget.Toast.LENGTH_SHORT).show();
                            }
                        } catch (Throwable ignored) {}
                    });
                    insertFixBtn.setOnClickListener(v -> {
                        com.termux.terminal.TerminalSession session = mActivity.getCurrentSession();
                        if (session != null && session.isRunning()) {
                            session.write(fixCmd);
                            hide();
                            dialog.dismiss();
                        } else {
                            android.widget.Toast.makeText(mActivity,
                                "No active terminal session", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                    runFixBtn.setOnClickListener(v -> {
                        com.termux.terminal.TerminalSession session = mActivity.getCurrentSession();
                        if (session != null && session.isRunning()) {
                            session.write(fixCmd + "\n");
                            hide();
                            dialog.dismiss();
                        } else {
                            android.widget.Toast.makeText(mActivity,
                                "No active terminal session to run fix", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                }
                body.setText(sb.toString());
                StudioFontHelper.applyGlobalFont(mActivity, container);
            });
    }

    @NonNull
    private TextView makeDoctorChip(@NonNull String label, int bgColor, int textColor) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextSize(12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(textColor);
        tv.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(bgColor);
        tv.setBackground(bg);
        tv.setClickable(true);
        tv.setFocusable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(8));
        tv.setLayoutParams(lp);
        return tv;
    }

    private int severityColor(@NonNull StudioErrorLogManager.Severity severity) {
        switch (severity) {
            case MAJOR:
                return COLOR_MAJOR;
            case MEDIUM:
                return COLOR_MEDIUM;
            case MINOR:
            default:
                return COLOR_MINOR;
        }
    }

    /** Horizontal white divider line that fades cleanly to transparent at both ends. */
    @NonNull
    private View fadingWhiteDivider() {
        View line = new View(mActivity);
        GradientDrawable grad = new GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            new int[]{0x00FFFFFF, 0xCCFFFFFF, 0xCCFFFFFF, 0x00FFFFFF});
        line.setBackground(grad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(2, dp(1)));
        lp.topMargin = dp(2);
        lp.bottomMargin = dp(2);
        line.setLayoutParams(lp);
        return line;
    }

    @NonNull
    private GradientDrawable panelBackground() {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(COLOR_PANEL_BG);
        float r = dp(18);
        bg.setCornerRadii(new float[]{r, r, 0f, 0f, 0f, 0f, r, r});
        return bg;
    }

    @NonNull
    private TextView headerAction(@NonNull String label, @NonNull View.OnClickListener onClick) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextSize(12f);
        tv.setTextColor(0xFFE0E0E0);
        tv.setPadding(dp(10), dp(5), dp(10), dp(5));
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(onClick);
        return tv;
    }
}
