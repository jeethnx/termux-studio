package com.termux.app.custom;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.PersistableBundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.logger.Logger;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

/**
 * Native Clipboard History &amp; Secret-Safe Paste Guard ({@code studio-clip}).
 * <ul>
 *   <li>Maintains a deduplicated ring buffer of up to 30 clipboard entries (with pinning).</li>
 *   <li>Secret-Safe Paste Guard: detects API keys, tokens, private keys, and Vault secrets, masks
 *       them in UI previews &amp; CLI listings, never writes secrets to disk, and sets
 *       {@link ClipDescription#EXTRA_IS_SENSITIVE} on Android 13+ (API 33+) so Samsung Keyboard
 *       Clipboard and Pixel Gboard mask copied secrets automatically.</li>
 * </ul>
 */
public final class StudioClipboardManager {

    private static final String LOG_TAG = "StudioClipboardManager";
    private static final String PREF_KEY_HISTORY = "studio_clipboard_history_v1";
    private static final int MAX_HISTORY_ENTRIES = 30;
    private static final int MAX_PERSIST_ENTRY_CHARS = 4096;
    private static final String EXTRA_IS_SENSITIVE_COMPAT = "android.content.extra.IS_SENSITIVE";

    private static final Pattern[] SECRET_PATTERNS = new Pattern[]{
        Pattern.compile("\\bsk-[A-Za-z0-9_-]{16,}\\b"),
        Pattern.compile("\\bAIza[0-9A-Za-z_-]{20,}\\b"),
        Pattern.compile("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b"),
        Pattern.compile("\\bgithub_pat_[A-Za-z0-9_]{20,}\\b"),
        Pattern.compile("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b"),
        Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
        Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
        Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._-]{24,}\\b"),
        Pattern.compile("\\bglpat-[A-Za-z0-9_-]{16,}\\b"),
        Pattern.compile("\\bhf_[A-Za-z0-9]{20,}\\b")
    };

    private static volatile StudioClipboardManager sInstance;

    private final Context mAppContext;
    private final CopyOnWriteArrayList<Entry> mEntries = new CopyOnWriteArrayList<>();
    private volatile boolean mMonitoring;
    @Nullable private ClipboardManager.OnPrimaryClipChangedListener mListener;

    /** Callback for 1-tap paste into the active terminal session. */
    public interface PasteCallback {
        void onPasteText(@NonNull String text);
    }

    /** Single clipboard history record. */
    public static final class Entry {
        public final String id;
        public final String text;
        public final long timestampMs;
        public volatile boolean pinned;
        public final boolean sensitive;
        public final String label;

        public Entry(@NonNull String id,
                     @NonNull String text,
                     long timestampMs,
                     boolean pinned,
                     boolean sensitive,
                     @NonNull String label) {
            this.id = id;
            this.text = text;
            this.timestampMs = timestampMs;
            this.pinned = pinned;
            this.sensitive = sensitive;
            this.label = label;
        }
    }

    public static final class CliResult {
        public final boolean ok;
        public final String output;
        public CliResult(boolean ok, @NonNull String output) {
            this.ok = ok;
            this.output = output;
        }
    }

    private StudioClipboardManager(@NonNull Context context) {
        mAppContext = context.getApplicationContext();
        loadPersistedHistory();
    }

    @NonNull
    public static StudioClipboardManager getInstance(@NonNull Context context) {
        StudioClipboardManager inst = sInstance;
        if (inst == null) {
            synchronized (StudioClipboardManager.class) {
                inst = sInstance;
                if (inst == null) {
                    inst = new StudioClipboardManager(context);
                    sInstance = inst;
                }
            }
        }
        return inst;
    }

    /** Starts listening for primary clipboard changes (safe &amp; idempotent). */
    public synchronized void startMonitoring() {
        if (mMonitoring) return;
        try {
            ClipboardManager cm = (ClipboardManager) mAppContext.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            mListener = this::captureCurrentPrimaryClip;
            cm.addPrimaryClipChangedListener(mListener);
            mMonitoring = true;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to register clipboard listener: " + t.getMessage());
        }
    }

    public synchronized void stopMonitoring() {
        if (!mMonitoring) return;
        try {
            ClipboardManager cm = (ClipboardManager) mAppContext.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && mListener != null) {
                cm.removePrimaryClipChangedListener(mListener);
            }
        } catch (Throwable ignored) {}
        mListener = null;
        mMonitoring = false;
    }

    /** Captures the current system clipboard if accessible (Android 10+ requires foreground focus). */
    public void captureCurrentPrimaryClip() {
        try {
            ClipboardManager cm = (ClipboardManager) mAppContext.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return;
            ClipData data = cm.getPrimaryClip();
            if (data == null || data.getItemCount() == 0) return;
            CharSequence cs = data.getItemAt(0).coerceToText(mAppContext);
            if (cs == null) return;
            String text = cs.toString();
            if (text.isEmpty()) return;

            ClipDescription desc = data.getDescription();
            boolean osSensitive = isClipDescriptionSensitive(desc);
            String label = desc != null && desc.getLabel() != null ? desc.getLabel().toString() : "Clipboard";
            boolean sensitive = osSensitive || isLikelySecret(text) || matchesUnlockedVaultSecret(text);
            recordInternal(text, label, sensitive);
        } catch (SecurityException ignored) {
            // Expected on Android 10+ when app does not currently hold window focus
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "Clipboard read skipped: " + t.getMessage());
        }
    }

    /**
     * Copies text to Android's system clipboard with automatic Secret-Safe Paste Guard.
     * On Android 13+ (API 33+), sets {@link ClipDescription#EXTRA_IS_SENSITIVE} whenever
     * {@code forceSensitive} is true or {@link #isLikelySecret(String)} detects a credential,
     * masking it in Samsung Keyboard Clipboard and Pixel Gboard.
     */
    public static void copyToClipboard(@NonNull Context context,
                                       @NonNull String label,
                                       @NonNull String text,
                                       boolean forceSensitive) {
        boolean sensitive = forceSensitive || isLikelySecret(text);
        try {
            ClipboardManager cm = (ClipboardManager) context.getApplicationContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            ClipData clip = ClipData.newPlainText(label, text);
            if (sensitive) {
                PersistableBundle extras = new PersistableBundle();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                } else {
                    extras.putBoolean(EXTRA_IS_SENSITIVE_COMPAT, true);
                }
                clip.getDescription().setExtras(extras);
            }
            cm.setPrimaryClip(clip);
            getInstance(context).recordInternal(text, label, sensitive);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed setting clipboard: " + t.getMessage());
        }
    }

    /** Detects common API keys, bearer tokens, and private keys. */
    public static boolean isLikelySecret(@Nullable String text) {
        if (text == null || text.length() < 16) return false;
        for (Pattern p : SECRET_PATTERNS) {
            if (p.matcher(text).find()) return true;
        }
        return false;
    }

    /** Returns a redacted preview for secrets or a single-line snippet for normal entries. */
    @NonNull
    public static String formatPreview(@NonNull String text, boolean sensitive) {
        if (sensitive) {
            return "••••••  (Secret protected — " + text.length() + " chars)";
        }
        String singleLine = text.replace('\r', ' ').replace('\n', ' ').trim();
        if (singleLine.length() > 96) {
            return singleLine.substring(0, 93) + "…";
        }
        return singleLine;
    }

    private static boolean isClipDescriptionSensitive(@Nullable ClipDescription desc) {
        if (desc == null) return false;
        PersistableBundle extras = desc.getExtras();
        if (extras == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) return true;
        }
        return extras.getBoolean(EXTRA_IS_SENSITIVE_COMPAT, false);
    }

    private boolean matchesUnlockedVaultSecret(@NonNull String text) {
        if (text.length() < 8) return false;
        try {
            if (NativeSecretSafeStore.isAuthLockRequired(mAppContext)) return false;
            for (NativeSecretSafeStore.SafeEntry entry : NativeSecretSafeStore.listAll(mAppContext)) {
                if (!entry.secretValue.isEmpty() && entry.secretValue.equals(text)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Package-private helper for unit testing and internal recording. */
    void recordInternal(@NonNull String text, @NonNull String label, boolean sensitive) {
        if (text.isEmpty()) return;
        boolean wasPinned = false;
        for (Entry e : mEntries) {
            if (e.text.equals(text)) {
                wasPinned = e.pinned;
                mEntries.remove(e);
                break;
            }
        }
        Entry fresh = new Entry(UUID.randomUUID().toString(), text, System.currentTimeMillis(),
            wasPinned, sensitive, label);
        mEntries.add(0, fresh);
        trimHistory();
        persistHistory();
    }

    private void trimHistory() {
        while (mEntries.size() > MAX_HISTORY_ENTRIES) {
            // Prefer evicting the oldest non-pinned item
            int victim = -1;
            for (int i = mEntries.size() - 1; i >= 0; i--) {
                if (!mEntries.get(i).pinned) {
                    victim = i;
                    break;
                }
            }
            if (victim < 0) victim = mEntries.size() - 1;
            mEntries.remove(victim);
        }
    }

    @NonNull
    public List<Entry> getEntries() {
        List<Entry> pinned = new ArrayList<>();
        List<Entry> regular = new ArrayList<>();
        for (Entry e : mEntries) {
            if (e.pinned) pinned.add(e);
            else regular.add(e);
        }
        pinned.addAll(regular);
        return pinned;
    }

    public boolean togglePin(@NonNull String id) {
        for (Entry e : mEntries) {
            if (e.id.equals(id)) {
                e.pinned = !e.pinned;
                persistHistory();
                return e.pinned;
            }
        }
        return false;
    }

    public boolean deleteEntry(@NonNull String id) {
        for (Iterator<Entry> it = mEntries.iterator(); it.hasNext(); ) {
            Entry e = it.next();
            if (e.id.equals(id)) {
                mEntries.remove(e);
                persistHistory();
                return true;
            }
        }
        return false;
    }

    public void clearHistory(boolean includePinned) {
        if (includePinned) {
            mEntries.clear();
        } else {
            for (Entry e : new ArrayList<>(mEntries)) {
                if (!e.pinned) mEntries.remove(e);
            }
        }
        persistHistory();
    }

    private void loadPersistedHistory() {
        try {
            SharedPreferences sp = StudioPrefsManager.getSharedPreferences(mAppContext);
            String raw = StudioPrefsManager.safeGetString(sp, PREF_KEY_HISTORY, null);
            if (raw == null || raw.isEmpty()) return;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && i < MAX_HISTORY_ENTRIES; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String text = o.optString("text", "");
                if (text.isEmpty() || isLikelySecret(text)) continue;
                mEntries.add(new Entry(
                    o.optString("id", UUID.randomUUID().toString()),
                    text,
                    o.optLong("ts", System.currentTimeMillis()),
                    o.optBoolean("pinned", false),
                    false,
                    o.optString("label", "Clipboard")));
            }
        } catch (Throwable ignored) {}
    }

    private void persistHistory() {
        try {
            JSONArray arr = new JSONArray();
            int persisted = 0;
            for (Entry e : mEntries) {
                if (e.sensitive) continue; // NEVER persist secrets to disk
                if (e.text.length() > MAX_PERSIST_ENTRY_CHARS) continue;
                JSONObject o = new JSONObject();
                o.put("id", e.id);
                o.put("text", e.text);
                o.put("ts", e.timestampMs);
                o.put("pinned", e.pinned);
                o.put("label", e.label);
                arr.put(o);
                if (++persisted >= 20) break;
            }
            StudioPrefsManager.getSharedPreferences(mAppContext).edit()
                .putString(PREF_KEY_HISTORY, arr.toString())
                .apply();
        } catch (Throwable ignored) {}
    }

    @NonNull
    public CliResult handleClipCli(@NonNull Activity fgActivityOrNull,
                                   @NonNull List<String> args,
                                   @Nullable String stdinText) {
        return handleClipCliInternal(fgActivityOrNull, args, stdinText);
    }

    @NonNull
    public CliResult handleClipCli(@Nullable Activity fgActivity,
                                   @NonNull List<String> args,
                                   @Nullable String stdinText,
                                   boolean captureLiveFirst) {
        if (captureLiveFirst) captureCurrentPrimaryClip();
        return handleClipCliInternal(fgActivity, args, stdinText);
    }

    @NonNull
    private CliResult handleClipCliInternal(@Nullable Activity fgActivity,
                                            @NonNull List<String> args,
                                            @Nullable String stdinText) {
        String sub = args.isEmpty() ? "list" : args.get(0).trim().toLowerCase(Locale.ROOT);
        switch (sub) {
            case "list":
            case "ls": {
                List<Entry> list = getEntries();
                boolean asJson = args.size() > 1 && "--json".equalsIgnoreCase(args.get(1));
                if (asJson) {
                    try {
                        JSONArray arr = new JSONArray();
                        for (int i = 0; i < list.size(); i++) {
                            Entry e = list.get(i);
                            JSONObject o = new JSONObject();
                            o.put("index", i);
                            o.put("preview", formatPreview(e.text, e.sensitive));
                            o.put("length", e.text.length());
                            o.put("pinned", e.pinned);
                            o.put("sensitive", e.sensitive);
                            o.put("timestamp_ms", e.timestampMs);
                            arr.put(o);
                        }
                        return new CliResult(true, arr.toString(2));
                    } catch (Throwable t) {
                        return new CliResult(false, String.valueOf(t.getMessage()));
                    }
                }
                if (list.isEmpty()) {
                    return new CliResult(true, "(clipboard history is empty)");
                }
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < list.size(); i++) {
                    Entry e = list.get(i);
                    String badges = (e.pinned ? "[PIN] " : "") + (e.sensitive ? "[SECRET] " : "");
                    sb.append(String.format(Locale.US, "[%2d] %s%s\n",
                        i, badges, formatPreview(e.text, e.sensitive)));
                }
                return new CliResult(true, sb.toString().trim());
            }

            case "get": {
                int idx = 0;
                if (args.size() > 1) {
                    try {
                        idx = Integer.parseInt(args.get(1).trim());
                    } catch (NumberFormatException e) {
                        return new CliResult(false, "Invalid index: " + args.get(1));
                    }
                }
                List<Entry> list = getEntries();
                if (idx >= 0 && idx < list.size()) {
                    return new CliResult(true, list.get(idx).text);
                }
                return new CliResult(false, "No clipboard entry at index " + idx);
            }

            case "set": {
                boolean sensitive = false;
                StringBuilder textBuilder = new StringBuilder();
                for (int i = 1; i < args.size(); i++) {
                    String a = args.get(i);
                    if ("--sensitive".equalsIgnoreCase(a) || "-s".equalsIgnoreCase(a)) {
                        sensitive = true;
                    } else {
                        if (textBuilder.length() > 0) textBuilder.append(' ');
                        textBuilder.append(a);
                    }
                }
                String value = textBuilder.length() > 0 ? textBuilder.toString() : (stdinText != null ? stdinText : "");
                if (value.isEmpty()) {
                    return new CliResult(false, "Usage: studio-clip set [--sensitive] <text> (or pipe stdin)");
                }
                copyToClipboard(mAppContext, "studio-clip", value, sensitive);
                boolean masked = sensitive || isLikelySecret(value);
                return new CliResult(true, masked
                    ? "Copied to clipboard (Secret-Safe EXTRA_IS_SENSITIVE enabled)"
                    : "Copied " + value.length() + " chars to clipboard");
            }

            case "clear": {
                boolean all = args.size() > 1 && ("--all".equalsIgnoreCase(args.get(1)) || "-a".equalsIgnoreCase(args.get(1)));
                clearHistory(all);
                return new CliResult(true, all ? "Cleared all clipboard history (including pinned)." : "Cleared unpinned clipboard history.");
            }

            case "ui": {
                if (fgActivity == null || fgActivity.isFinishing() || fgActivity.isDestroyed()) {
                    return new CliResult(false, "Foreground Termux Studio window required");
                }
                fgActivity.runOnUiThread(() -> showClipboardHistoryDialog(fgActivity, null));
                return new CliResult(true, "Opened Clipboard History & Secret-Safe Guard");
            }

            default:
                return new CliResult(false, "Unknown subcommand '" + sub + "'. Run: studio-clip --help");
        }
    }

    /** Opens the Material 3 Clipboard History &amp; Secret-Safe Paste Guard dialog. */
    public static void showClipboardHistoryDialog(@NonNull Activity activity,
                                                  @Nullable PasteCallback onPaste) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        StudioClipboardManager mgr = getInstance(activity);
        mgr.captureCurrentPrimaryClip();
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        int dp12 = StudioThemeEngine.dpToPx(activity, 12);
        int dp8 = StudioThemeEngine.dpToPx(activity, 8);
        int dp16 = StudioThemeEngine.dpToPx(activity, 16);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp16, dp12, dp16, dp12);
        scroll.addView(root);

        TextView subtitle = new TextView(activity);
        subtitle.setText("Secrets & API keys are masked in preview, never saved to disk, and flagged EXTRA_IS_SENSITIVE for Samsung Keyboard & Pixel Gboard.");
        subtitle.setTextColor(0xFF9BA3AF);
        subtitle.setTextSize(12f);
        subtitle.setPadding(0, 0, 0, dp12);
        root.addView(subtitle);

        List<Entry> entries = mgr.getEntries();
        if (entries.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("No clipboard entries recorded yet. Copy any text or run `echo hi | studio-clip set`.");
            empty.setTextColor(0xFFD0D7DE);
            empty.setTextSize(13f);
            root.addView(empty);
        } else {
            for (Entry e : entries) {
                LinearLayout card = new LinearLayout(activity);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setPadding(dp12, dp12, dp12, dp12);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xFF23272E);
                bg.setCornerRadius(StudioThemeEngine.dpToPx(activity, 14));
                int borderColor = e.sensitive ? 0xFFFB8C00 : (e.pinned ? palette.primary : 0xFF3A414C);
                bg.setStroke(StudioThemeEngine.dpToPx(activity, 1), (borderColor & 0x00FFFFFF) | 0x66000000);
                card.setBackground(bg);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = dp8;
                card.setLayoutParams(lp);

                String prefix = (e.pinned ? "★ " : "") + (e.sensitive ? "🔒 " : "");
                TextView preview = new TextView(activity);
                preview.setText(prefix + formatPreview(e.text, e.sensitive));
                preview.setTextColor(e.sensitive ? 0xFFFFCC80 : 0xFFF0F6FC);
                preview.setTypeface(Typeface.MONOSPACE);
                preview.setTextSize(12.5f);
                preview.setPadding(0, 0, 0, dp8);
                card.addView(preview);

                LinearLayout actions = new LinearLayout(activity);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                if (onPaste != null) {
                    actions.addView(makeChip(activity, "Paste", palette.primary, v -> {
                        onPaste.onPasteText(e.text);
                        Toast.makeText(activity, e.sensitive ? "Pasted secret into terminal" : "Pasted into terminal", Toast.LENGTH_SHORT).show();
                    }));
                }
                actions.addView(makeChip(activity, "Copy", 0xFF66BB6A, v -> {
                    copyToClipboard(activity, e.label, e.text, e.sensitive);
                    Toast.makeText(activity, e.sensitive ? "Copied (Secret-Safe)" : "Copied to clipboard", Toast.LENGTH_SHORT).show();
                }));
                actions.addView(makeChip(activity, e.pinned ? "Unpin" : "Pin", 0xFF90CAF9, v -> {
                    mgr.togglePin(e.id);
                    showClipboardHistoryDialog(activity, onPaste);
                }));
                actions.addView(makeChip(activity, "Del", 0xFFEF5350, v -> {
                    mgr.deleteEntry(e.id);
                    showClipboardHistoryDialog(activity, onPaste);
                }));
                card.addView(actions);
                root.addView(card);
            }
        }

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity)
            .setTitle("Clipboard History & Secret Guard")
            .setView(scroll)
            .setNeutralButton("Clear Unpinned", (d, w) -> {
                mgr.clearHistory(false);
                Toast.makeText(activity, "Cleared unpinned history", Toast.LENGTH_SHORT).show();
                showClipboardHistoryDialog(activity, onPaste);
            })
            .setNegativeButton("Close", null);
        StudioDialogHelper.showThemedDialog(activity, b);
    }

    @NonNull
    private static TextView makeChip(@NonNull Context ctx,
                                     @NonNull String label,
                                     int color,
                                     @NonNull android.view.View.OnClickListener listener) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(color);
        tv.setTextSize(11.5f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        int ph = StudioThemeEngine.dpToPx(ctx, 10);
        int pv = StudioThemeEngine.dpToPx(ctx, 5);
        tv.setPadding(ph, pv, ph, pv);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor((color & 0x00FFFFFF) | 0x22000000);
        bg.setCornerRadius(StudioThemeEngine.dpToPx(ctx, 999));
        bg.setStroke(StudioThemeEngine.dpToPx(ctx, 1), (color & 0x00FFFFFF) | 0x66000000);
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = StudioThemeEngine.dpToPx(ctx, 6);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(listener);
        return tv;
    }
}
