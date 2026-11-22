package com.termux.app.custom;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.viewpager.widget.ViewPager;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Module 3: Toggleable Hint Mode ({@code hint}, {@code hint <type>}, {@code hint off}) rendered as
 * an extension row attached directly to the native Extra Keys bar.
 *
 * <ul>
 *   <li>Reconstructs wrapped terminal rows via {@link TerminalBuffer#snapshotLogicalLines(int)} so
 *       long paths, URLs, IPs, UUIDs, and git hashes wrapping across the screen edge are never cut
 *       off and highlight seamlessly across every wrapped row.</li>
 *   <li>Uses the native Extra Keys arrow keys ({@code ↑}/{@code ←} previous, {@code ↓}/{@code →}
 *       next), {@code ENTER} to copy &amp; exit, and {@code ESC} / {@code Back} / {@code Ctrl+C} to exit.</li>
 * </ul>
 */
public final class StudioHintModeController {

    public static final int MAX_SCAN_LINES = 10_000;

    private static final Pattern PATTERN_URL = Pattern.compile(
        "(?:https?|ftp|ssh|ws|wss)://[^\\s'\"<>()\\[\\]{}]+");
    private static final Pattern PATTERN_UUID = Pattern.compile(
        "\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");
    private static final Pattern PATTERN_IP = Pattern.compile(
        "\\b(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?::\\d{1,5})?\\b" +
            "|\\b(?:[0-9a-fA-F]{1,4}:){2,7}[0-9a-fA-F]{0,4}\\b");
    private static final Pattern PATTERN_PATH = Pattern.compile(
        "(?:~|\\.{1,2})?/(?:[A-Za-z0-9._+-]+/)+[A-Za-z0-9._+-]*");
    private static final Pattern PATTERN_GIT = Pattern.compile(
        "\\b[0-9a-f]{7,40}\\b");

    private static final class RawSpan {
        final int logicalStart;
        final int logicalEnd;
        final String text;
        final String kind;

        RawSpan(int logicalStart, int logicalEnd, String text, String kind) {
            this.logicalStart = logicalStart;
            this.logicalEnd = logicalEnd;
            this.text = text;
            this.kind = kind;
        }
    }

    private static final class HintMatch {
        final int anchorRow;
        final List<TerminalView.HintHighlight> segments;
        final String text;
        final String kind;

        HintMatch(int anchorRow, List<TerminalView.HintHighlight> segments, String text, String kind) {
            this.anchorRow = anchorRow;
            this.segments = segments;
            this.text = text;
            this.kind = kind;
        }
    }

    private final TermuxActivity mActivity;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mScannerExecutor = Executors.newSingleThreadExecutor();

    private boolean mActive = false;
    private boolean mProgrammaticScroll = false;
    private boolean mTemporarilyRevealedExtraKeys = false;
    private int mScanGeneration = 0;

    private List<HintMatch> mMatches = Collections.emptyList();
    private List<TerminalView.HintHighlight> mHighlights = Collections.emptyList();
    private int mActiveIndex = -1;

    private LinearLayout mExtensionBar;
    private View mTopHairline;
    private TextView mKindBadge;
    private TextView mPreviewText;
    private TextView mCounterText;
    private TextView mCopyKey;
    private boolean mBarPopulated = false;

    public StudioHintModeController(@NonNull TermuxActivity activity) {
        mActivity = activity;
    }

    public boolean isActive() {
        return mActive;
    }

    /** Handles OSC 7777;HINT:<arg> or manual menu/gesture toggle. */
    public void handleCommand(@Nullable String rawArg) {
        String arg = rawArg == null ? "toggle" : rawArg.trim().toLowerCase(Locale.US);
        if ("off".equals(arg) || "exit".equals(arg) || "stop".equals(arg)) {
            exit();
            return;
        }
        if ("toggle".equals(arg) || arg.isEmpty()) {
            if (mActive) {
                exit();
            } else {
                enter("all");
            }
            return;
        }
        enter(arg);
    }

    public void enter(@NonNull String filterType) {
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null || terminalView.mEmulator == null) {
            Toast.makeText(mActivity, "No active terminal session to scan", Toast.LENGTH_SHORT).show();
            return;
        }

        TerminalEmulator emulator = terminalView.mEmulator;
        TerminalBuffer screen = emulator.getScreen();
        if (screen == null) return;

        final List<TerminalBuffer.LogicalLine> logicalSnapshot = screen.snapshotLogicalLines(MAX_SCAN_LINES);
        final int generation = ++mScanGeneration;

        mScannerExecutor.execute(() -> {
            List<HintMatch> found = scanLogicalLines(logicalSnapshot, filterType);
            mMainHandler.post(() -> {
                if (generation != mScanGeneration || mActivity.isFinishing() || mActivity.isDestroyed()) {
                    return;
                }
                if (found.isEmpty()) {
                    exit();
                    Toast.makeText(mActivity, "Hint Mode: no matches found (" + filterType + ")", Toast.LENGTH_SHORT).show();
                    return;
                }
                applyScanResults(found);
            });
        });
    }

    private void applyScanResults(@NonNull List<HintMatch> found) {
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) return;

        mActive = true;
        mMatches = found;

        List<TerminalView.HintHighlight> flattened = new ArrayList<>(found.size() + 8);
        for (int matchIdx = 0; matchIdx < found.size(); matchIdx++) {
            HintMatch m = found.get(matchIdx);
            for (TerminalView.HintHighlight seg : m.segments) {
                flattened.add(new TerminalView.HintHighlight(seg.externalRow, seg.startCol, seg.endCol, matchIdx));
            }
        }
        mHighlights = flattened;
        mActiveIndex = found.size() - 1; // Start at most recent match

        // Ensure Extra Keys row is visible so native arrow keys (↑ ↓ ← →) & ESC work immediately
        ViewPager extraKeysPager = mActivity.getTerminalToolbarViewPager();
        if (extraKeysPager != null && extraKeysPager.getVisibility() != View.VISIBLE) {
            extraKeysPager.setVisibility(View.VISIBLE);
            mTemporarilyRevealedExtraKeys = true;
        }

        terminalView.setOnScrollChangedListener(this::onTerminalTopRowChanged);
        ensureExtensionBarAttached();
        focusMatch(mActiveIndex, true);
    }

    public void exit() {
        mScanGeneration++;
        boolean wasActive = mActive;
        mActive = false;
        mMatches = Collections.emptyList();
        mHighlights = Collections.emptyList();
        mActiveIndex = -1;

        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView != null) {
            terminalView.setOnScrollChangedListener(null);
            terminalView.clearHintHighlights();
        }
        if (mExtensionBar != null) {
            mExtensionBar.setVisibility(View.GONE);
        }
        if (mTemporarilyRevealedExtraKeys) {
            mTemporarilyRevealedExtraKeys = false;
            ViewPager extraKeysPager = mActivity.getTerminalToolbarViewPager();
            if (extraKeysPager != null && !mActivity.getPreferences().shouldShowTerminalToolbar()) {
                extraKeysPager.setVisibility(View.GONE);
            }
        }
        if (wasActive) {
            mActivity.showToast("Hint Mode off", false);
        }
    }

    /** Intercepts native Extra Keys & hardware arrow/action keys while Hint Mode is active. */
    public boolean handleKeyDown(int keyCode, @Nullable KeyEvent event) {
        if (!mActive) return false;

        boolean ctrlDown = event != null && event.isCtrlPressed();
        if (keyCode == KeyEvent.KEYCODE_ESCAPE
            || keyCode == KeyEvent.KEYCODE_BACK
            || (ctrlDown && keyCode == KeyEvent.KEYCODE_C)) {
            exit();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            stepMatch(-1); // Previous / older match
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            stepMatch(1); // Next / newer match
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            copyActiveMatchAndExit();
            return true;
        }
        return false;
    }

    /** Intercepts soft-keyboard/IME code points (Enter, Esc, Ctrl+C) while Hint Mode is active. */
    public boolean handleCodePoint(int codePoint, boolean ctrlDown) {
        if (!mActive) return false;
        if (codePoint == 27 || (ctrlDown && (codePoint == 'c' || codePoint == 'C'))) {
            exit();
            return true;
        }
        if (codePoint == '\r' || codePoint == '\n') {
            copyActiveMatchAndExit();
            return true;
        }
        return false;
    }

    private void stepMatch(int delta) {
        if (!mActive || mMatches.isEmpty()) return;
        int next = (mActiveIndex + delta + mMatches.size()) % mMatches.size();
        focusMatch(next, true);
    }

    private void focusMatch(int index, boolean autoSnapScroll) {
        if (!mActive || mMatches.isEmpty()) return;
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) return;

        mActiveIndex = Math.max(0, Math.min(index, mMatches.size() - 1));
        HintMatch active = mMatches.get(mActiveIndex);
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);

        if (autoSnapScroll) {
            mProgrammaticScroll = true;
            try {
                terminalView.scrollToCenterRow(active.anchorRow);
            } finally {
                mProgrammaticScroll = false;
            }
        }
        terminalView.setHintHighlights(mHighlights, mActiveIndex, palette.primary);
        updateExtensionBar(active, palette);
    }

    private void onTerminalTopRowChanged(int newTopRow) {
        if (!mActive || mProgrammaticScroll || mMatches.isEmpty()) return;
        TerminalView terminalView = mActivity.getTerminalView();
        if (terminalView == null) return;

        int visibleRows = terminalView.getVisibleRowCount();
        if (visibleRows <= 0) return;
        int endRow = newTopRow + visibleRows;
        int centerRow = newTopRow + (visibleRows / 2);

        int bestIdx = -1;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < mMatches.size(); i++) {
            HintMatch m = mMatches.get(i);
            for (TerminalView.HintHighlight seg : m.segments) {
                int row = seg.externalRow;
                if (row < newTopRow || row >= endRow) continue;
                int dist = Math.abs(row - centerRow);
                if (dist <= bestDist) {
                    bestDist = dist;
                    bestIdx = i;
                }
            }
        }
        if (bestIdx >= 0 && bestIdx != mActiveIndex) {
            focusMatch(bestIdx, false);
        }
    }

    private void copyActiveMatchAndExit() {
        HintMatch m = getActiveMatch();
        if (m == null) {
            exit();
            return;
        }
        copyText(m.text);
        exit();
    }

    private void copyText(@NonNull String text) {
        ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Termux Hint Match", text));
        }
        Toast.makeText(mActivity, "Copied: " + truncate(text, 56), Toast.LENGTH_SHORT).show();
    }

    private void openActiveMatch() {
        HintMatch m = getActiveMatch();
        if (m == null) return;
        try {
            String target = m.text;
            if ("URL".equals(m.kind)) {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                mActivity.startActivity(intent);
                exit();
            } else if ("IP".equals(m.kind)) {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("http://" + target));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                mActivity.startActivity(intent);
                exit();
            } else {
                copyText(target);
                exit();
            }
        } catch (Throwable t) {
            Toast.makeText(mActivity, "Cannot open target — copied instead", Toast.LENGTH_SHORT).show();
            copyText(m.text);
            exit();
        }
    }

    private void pasteActiveMatch() {
        HintMatch m = getActiveMatch();
        if (m == null) return;
        TerminalSession session = mActivity.getCurrentSession();
        if (session != null && session.isRunning()) {
            session.write(m.text);
        }
        exit();
    }

    @Nullable
    private HintMatch getActiveMatch() {
        if (!mActive || mActiveIndex < 0 || mActiveIndex >= mMatches.size()) return null;
        return mMatches.get(mActiveIndex);
    }

    /**
     * Attaches the Hint Mode extension strip directly inside {@code R.id.studio_hint_extension_bar}
     * (part of the native Extra Keys bar container) so it never floats over terminal text.
     */
    private void ensureExtensionBarAttached() {
        if (mExtensionBar == null) {
            mExtensionBar = mActivity.findViewById(R.id.studio_hint_extension_bar);
        }
        if (mExtensionBar == null) return;

        if (mBarPopulated) {
            mExtensionBar.setVisibility(View.VISIBLE);
            return;
        }

        mExtensionBar.removeAllViews();
        float d = mActivity.getResources().getDisplayMetrics().density;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);

        // Top hairline divider matching accent color
        mTopHairline = new View(mActivity);
        mTopHairline.setBackgroundColor(palette.primary);
        mExtensionBar.addView(mTopHairline, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, (int) (1.25f * d))));

        // Inner vertical stack
        LinearLayout content = new LinearLayout(mActivity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(0xFF1B1E23);
        content.setPadding((int) (8 * d), (int) (5 * d), (int) (8 * d), (int) (4 * d));

        // Row 1: [KIND] full unwrapped preview ... [n/N]  (↑↓←→)
        LinearLayout infoRow = new LinearLayout(mActivity);
        infoRow.setOrientation(LinearLayout.HORIZONTAL);
        infoRow.setGravity(Gravity.CENTER_VERTICAL);

        mKindBadge = new TextView(mActivity);
        mKindBadge.setTextSize(10f);
        mKindBadge.setTypeface(Typeface.DEFAULT_BOLD);
        mKindBadge.setTextColor(0xFF121417);
        mKindBadge.setPadding((int) (6 * d), (int) (1.5f * d), (int) (6 * d), (int) (1.5f * d));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(palette.primary);
        badgeBg.setCornerRadius(6f * d);
        mKindBadge.setBackground(badgeBg);
        infoRow.addView(mKindBadge);

        mPreviewText = new TextView(mActivity);
        mPreviewText.setTextSize(11.5f);
        mPreviewText.setTypeface(Typeface.MONOSPACE);
        mPreviewText.setTextColor(0xFFECEFF1);
        mPreviewText.setSingleLine(true);
        mPreviewText.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        mPreviewText.setOnClickListener(v -> copyActiveMatchAndExit());
        LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        prevLp.setMargins((int) (7 * d), 0, (int) (7 * d), 0);
        infoRow.addView(mPreviewText, prevLp);

        mCounterText = new TextView(mActivity);
        mCounterText.setTextSize(10.5f);
        mCounterText.setTypeface(Typeface.MONOSPACE);
        mCounterText.setTextColor(0xFF9AA7B4);
        infoRow.addView(mCounterText);

        content.addView(infoRow);

        // Row 2: Extra-Key style action caps (arrows live on the Extra Keys row directly below)
        LinearLayout actionsRow = new LinearLayout(mActivity);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = (int) (4 * d);

        mCopyKey = makeExtraKeyCap("COPY", palette.primary, 0xFF121417, d, v -> copyActiveMatchAndExit());
        actionsRow.addView(mCopyKey, makeKeyWeightLp(1.25f, d));
        actionsRow.addView(makeExtraKeyCap("PASTE", 0xFF252A30, 0xFFECEFF1, d, v -> pasteActiveMatch()), makeKeyWeightLp(1f, d));
        actionsRow.addView(makeExtraKeyCap("OPEN", 0xFF252A30, 0xFFECEFF1, d, v -> openActiveMatch()), makeKeyWeightLp(1f, d));
        actionsRow.addView(makeExtraKeyCap("EXIT", 0xFF2A2226, 0xFFFFB4AB, d, v -> exit()), makeKeyWeightLp(0.85f, d));

        content.addView(actionsRow, actLp);
        mExtensionBar.addView(content);

        // Bottom subtle separator above Extra Keys
        View bottomSep = new View(mActivity);
        bottomSep.setBackgroundColor(0xFF2C333B);
        mExtensionBar.addView(bottomSep, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, (int) (0.75f * d))));

        StudioFontHelper.applyGlobalFont(mActivity, mExtensionBar);
        mBarPopulated = true;
        mExtensionBar.setVisibility(View.VISIBLE);
    }

    private LinearLayout.LayoutParams makeKeyWeightLp(float weight, float d) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, (int) (30 * d), weight);
        lp.setMargins((int) (2 * d), 0, (int) (2 * d), 0);
        return lp;
    }

    private TextView makeExtraKeyCap(@NonNull String label, int bgColor, int textColor, float d, View.OnClickListener listener) {
        TextView key = new TextView(mActivity);
        key.setText(label);
        key.setTextSize(11.5f);
        key.setTypeface(Typeface.DEFAULT_BOLD);
        key.setTextColor(textColor);
        key.setGravity(Gravity.CENTER);
        key.setAllCaps(true);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(6f * d);
        key.setBackground(gd);
        key.setOnClickListener(listener);
        return key;
    }

    private void updateExtensionBar(@NonNull HintMatch active, @NonNull StudioThemeEngine.Palette palette) {
        if (mExtensionBar == null) return;
        mExtensionBar.setVisibility(View.VISIBLE);
        if (mTopHairline != null) mTopHairline.setBackgroundColor(palette.primary);
        if (mKindBadge != null) {
            mKindBadge.setText(active.kind);
            if (mKindBadge.getBackground() instanceof GradientDrawable) {
                ((GradientDrawable) mKindBadge.getBackground()).setColor(palette.primary);
            }
        }
        if (mCopyKey != null && mCopyKey.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) mCopyKey.getBackground()).setColor(palette.primary);
        }
        if (mPreviewText != null) mPreviewText.setText(active.text);
        if (mCounterText != null) {
            mCounterText.setText((mActiveIndex + 1) + "/" + mMatches.size() + "  ←↑↓→");
        }
    }

    private static List<HintMatch> scanLogicalLines(@NonNull List<TerminalBuffer.LogicalLine> lines,
                                                    @NonNull String filterType) {
        boolean all = "all".equals(filterType) || "toggle".equals(filterType) || filterType.isEmpty();
        boolean wantUrl = all || filterType.contains("url") || filterType.contains("http") || filterType.contains("link");
        boolean wantUuid = all || filterType.contains("uuid");
        boolean wantIp = all || filterType.contains("ip");
        boolean wantPath = all || filterType.contains("path") || filterType.contains("file");
        boolean wantGit = all || filterType.contains("git") || filterType.contains("hash") || filterType.contains("sha");

        List<HintMatch> results = new ArrayList<>();
        for (TerminalBuffer.LogicalLine line : lines) {
            if (line == null || line.text == null || line.text.isEmpty()) continue;
            List<RawSpan> lineSpans = new ArrayList<>();

            if (wantUrl) collectPattern(line.text, PATTERN_URL, "URL", lineSpans, false);
            if (wantUuid) collectPattern(line.text, PATTERN_UUID, "UUID", lineSpans, false);
            if (wantIp) collectPattern(line.text, PATTERN_IP, "IP", lineSpans, false);
            if (wantPath) collectPattern(line.text, PATTERN_PATH, "PATH", lineSpans, false);
            if (wantGit) collectPattern(line.text, PATTERN_GIT, "GIT", lineSpans, true);

            if (lineSpans.isEmpty()) continue;
            Collections.sort(lineSpans, (a, b) -> Integer.compare(a.logicalStart, b.logicalStart));

            for (RawSpan span : lineSpans) {
                List<TerminalView.HintHighlight> segments = buildRowSegments(line, span.logicalStart, span.logicalEnd);
                if (!segments.isEmpty()) {
                    int anchorRow = segments.get(0).externalRow;
                    results.add(new HintMatch(anchorRow, segments, span.text, span.kind));
                }
            }
        }
        return results;
    }

    /**
     * Converts a logical character range {@code [start, end)} into one {@link TerminalView.HintHighlight}
     * per physical terminal row it spans, so wrapped matches highlight cleanly across every line.
     */
    private static List<TerminalView.HintHighlight> buildRowSegments(@NonNull TerminalBuffer.LogicalLine line,
                                                                     int start, int end) {
        int len = Math.min(line.charExtRow.length, line.charCol.length);
        int s = Math.max(0, Math.min(start, len));
        int e = Math.max(s, Math.min(end, len));
        if (s >= e) return Collections.emptyList();

        List<TerminalView.HintHighlight> segments = new ArrayList<>(2);
        int curRow = line.charExtRow[s];
        int minCol = line.charCol[s];
        int maxCol = minCol;

        for (int k = s + 1; k < e; k++) {
            int r = line.charExtRow[k];
            int c = line.charCol[k];
            if (r == curRow) {
                if (c < minCol) minCol = c;
                if (c > maxCol) maxCol = c;
            } else {
                segments.add(new TerminalView.HintHighlight(curRow, minCol, maxCol + 1));
                curRow = r;
                minCol = c;
                maxCol = c;
            }
        }
        segments.add(new TerminalView.HintHighlight(curRow, minCol, maxCol + 1));
        return segments;
    }

    private static void collectPattern(@NonNull String line, @NonNull Pattern pattern,
                                       @NonNull String kind, @NonNull List<RawSpan> lineSpans,
                                       boolean requireMixedHex) {
        Matcher m = pattern.matcher(line);
        while (m.find()) {
            int start = m.start();
            int end = m.end();
            String match = m.group();
            if (match == null || match.length() < 3) continue;

            // Trim trailing punctuation from URLs/paths
            if ("URL".equals(kind) || "PATH".equals(kind)) {
                while (end > start) {
                    char last = line.charAt(end - 1);
                    if (last == '.' || last == ',' || last == ';' || last == ':' || last == ')' || last == ']' || last == '\'' || last == '"') {
                        end--;
                    } else {
                        break;
                    }
                }
                match = line.substring(start, end);
                if (match.length() < 4) continue;
            }

            if (requireMixedHex && !isLikelyGitHash(match)) continue;
            if (overlapsExisting(lineSpans, start, end)) continue;

            lineSpans.add(new RawSpan(start, end, match, kind));
        }
    }

    private static boolean isLikelyGitHash(@NonNull String s) {
        boolean hasDigit = false;
        boolean hasHexLetter = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') hasDigit = true;
            else if (c >= 'a' && c <= 'f') hasHexLetter = true;
        }
        return hasDigit && hasHexLetter;
    }

    private static boolean overlapsExisting(@NonNull List<RawSpan> list, int start, int end) {
        for (RawSpan existing : list) {
            if (start < existing.logicalEnd && end > existing.logicalStart) return true;
        }
        return false;
    }

    private static String truncate(@NonNull String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    public void shutdown() {
        exit();
        mScannerExecutor.shutdownNow();
    }
}
