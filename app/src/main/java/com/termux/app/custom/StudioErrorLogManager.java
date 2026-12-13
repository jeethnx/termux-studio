package com.termux.app.custom;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Live error recorder strictly for terminal sessions, commands, running tasks/scripts, and
 * background activity run by the app (never internal Android app logs).
 *
 * <ul>
 *   <li>Color severities: {@link Severity#MINOR} (white), {@link Severity#MEDIUM} (orange),
 *   {@link Severity#MAJOR} (red).</li>
 *   <li>Tracks unread alert state ({@link UnreadLevel#NONE}, {@link UnreadLevel#ORANGE},
 *   {@link UnreadLevel#RED}): an orange error shows an orange corner dot; a red error lights up the
 *   icon and dot red and stays red until the error log panel is opened.</li>
 *   <li>Tails {@code ~/.termux/studio_error_events.log} and {@code ~/.termux/studio_toast_events.log}
 *   written by scripts and connectors, and inspects live terminal session output &amp; exits.</li>
 * </ul>
 */
public final class StudioErrorLogManager {

    public enum Severity {
        MINOR,   // White
        MEDIUM,  // Orange (medium to low errors)
        MAJOR    // Red (major errors, crashes, failures)
    }

    public enum UnreadLevel {
        NONE,
        ORANGE,
        RED
    }

    public static final class Entry {
        public final long timestampMs;
        @NonNull public final Severity severity;
        @NonNull public final String source;
        @NonNull public final String message;

        public Entry(long timestampMs, @NonNull Severity severity, @NonNull String source, @NonNull String message) {
            this.timestampMs = timestampMs;
            this.severity = severity;
            this.source = source;
            this.message = message;
        }

        private static final ThreadLocal<SimpleDateFormat> TIME_FMT = ThreadLocal.withInitial(
            () -> new SimpleDateFormat("HH:mm:ss", Locale.US));

        @NonNull
        public String getFormattedTime() {
            SimpleDateFormat fmt = TIME_FMT.get();
            return fmt != null ? fmt.format(new Date(timestampMs)) : "";
        }
    }

    public interface Listener {
        /** Always invoked on the main thread when entries, recording toggle, or unread alert changes. */
        void onErrorLogChanged();
    }

    private static final String PREF_KEY_ENABLED = "studio_error_log_recording_enabled";
    private static final int MAX_ENTRIES = 300;
    private static final long TAIL_POLL_MS = 1000L;
    private static final long DEDUP_WINDOW_MS = 4000L;
    private static final long MAX_EVENT_LOG_BYTES = 256L * 1024L;

    private static final Pattern MAJOR_PATTERN = Pattern.compile(
        "(?i)\\b(segmentation fault|aborted|core dumped|killed|sigsegv|sigabrt|sigsys|sigkill|fatal:|panic:|traceback \\(most recent call last\\)|out of memory|outofmemory|connection refused|connection timed out|no route to host|host key verification failed|remote host identification has changed|permission denied \\(publickey|dpkg: error|exec format error|e: unable to locate package|broken pipe|connection reset by peer|connection closed by remote)\\b");

    private static final Pattern MEDIUM_PATTERN = Pattern.compile(
        "(?i)(\\bcommand not found\\b|\\bno such file or directory\\b|\\bpermission denied\\b|\\bsyntax error\\b|\\boperation not permitted\\b|\\bread-only file system\\b|\\bnetwork is unreachable\\b|\\bcannot open\\b|\\bcannot access\\b|\\bcouldn't stat\\b|\\binvalid command\\b|\\bfailed to\\b|\\berror:|\\berror\\b:|\\bfailed\\b)");

    private static final Pattern MINOR_PATTERN = Pattern.compile(
        "(?i)(\\bwarning:|\\bwarn:|\\bdeprecated\\b|\\bretrying\\b|\\bnot found\\b)");

    private static volatile StudioErrorLogManager sInstance;

    @NonNull
    public static StudioErrorLogManager getInstance(@NonNull Context context) {
        StudioErrorLogManager instance = sInstance;
        if (instance == null) {
            synchronized (StudioErrorLogManager.class) {
                instance = sInstance;
                if (instance == null) {
                    instance = new StudioErrorLogManager(context.getApplicationContext());
                    sInstance = instance;
                }
            }
        }
        return instance;
    }

    private final Context mContext;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> mListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService mExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "StudioErrorLogTailer");
        t.setDaemon(true);
        return t;
    });
    private final List<Entry> mEntries = new ArrayList<>();
    private final Map<String, Long> mRecentDedup = new LinkedHashMap<String, Long>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > 120;
        }
    };
    private final Map<String, Runnable> mPendingInspections = new LinkedHashMap<>();

    private volatile boolean mEnabled;
    private volatile boolean mPanelOpen = false;
    private volatile UnreadLevel mUnreadLevel = UnreadLevel.NONE;
    private ScheduledFuture<?> mTailFuture;
    private long mEventFileOffset = 0L;
    private long mToastFileOffset = 0L;

    private StudioErrorLogManager(@NonNull Context context) {
        mContext = context;
        mEnabled = StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_KEY_ENABLED, true);
        // Start tailing from the end of any pre-existing event files so old runs don't flood on launch.
        File ev = getErrorEventsFile();
        if (ev.isFile()) mEventFileOffset = ev.length();
        File tf = getToastEventsFile();
        if (tf.isFile()) mToastFileOffset = tf.length();
    }

    @NonNull
    public static File getErrorEventsFile() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".termux/studio_error_events.log");
    }

    @NonNull
    public static File getToastEventsFile() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".termux/studio_toast_events.log");
    }

    /* ---------------------------------------------------------------------------------------- */
    /* Listeners & Lifecycle                                                                    */
    /* ---------------------------------------------------------------------------------------- */

    public void addListener(@NonNull Listener listener) {
        if (!mListeners.contains(listener)) mListeners.add(listener);
        mMainHandler.post(listener::onErrorLogChanged);
    }

    public void removeListener(@NonNull Listener listener) {
        mListeners.remove(listener);
    }

    private void notifyListeners() {
        mMainHandler.post(() -> {
            for (Listener l : mListeners) l.onErrorLogChanged();
        });
    }

    public synchronized void startWatching() {
        if (mTailFuture != null && !mTailFuture.isDone()) return;
        mTailFuture = mExecutor.scheduleWithFixedDelay(this::pollEventFiles, 0L, TAIL_POLL_MS, TimeUnit.MILLISECONDS);
    }

    public synchronized void stopWatching() {
        if (mTailFuture != null) {
            mTailFuture.cancel(false);
            mTailFuture = null;
        }
    }

    public void pollNow() {
        try {
            mExecutor.execute(this::pollEventFiles);
        } catch (Exception ignored) {}
    }

    /* ---------------------------------------------------------------------------------------- */
    /* State                                                                                    */
    /* ---------------------------------------------------------------------------------------- */

    public boolean isEnabled() {
        return mEnabled;
    }

    public void setEnabled(boolean enabled) {
        if (mEnabled == enabled) return;
        mEnabled = enabled;
        StudioPrefsManager.getSharedPreferences(mContext).edit().putBoolean(PREF_KEY_ENABLED, enabled).apply();
        notifyListeners();
    }

    public boolean toggleEnabled() {
        setEnabled(!mEnabled);
        return mEnabled;
    }

    @NonNull
    public UnreadLevel getUnreadLevel() {
        return mUnreadLevel;
    }

    public void setPanelOpen(boolean open) {
        mPanelOpen = open;
        if (open && mUnreadLevel != UnreadLevel.NONE) {
            mUnreadLevel = UnreadLevel.NONE;
            notifyListeners();
        }
    }

    @NonNull
    public synchronized List<Entry> getEntries() {
        return new ArrayList<>(mEntries);
    }

    public synchronized void clear() {
        mEntries.clear();
        mRecentDedup.clear();
        mUnreadLevel = UnreadLevel.NONE;
        notifyListeners();
    }

    /* ---------------------------------------------------------------------------------------- */
    /* Recording                                                                                */
    /* ---------------------------------------------------------------------------------------- */

    public void record(@NonNull Severity severity, @NonNull String source, @NonNull String message) {
        if (!mEnabled) return;
        String clean = sanitizeMessage(message);
        if (clean.isEmpty()) return;

        long now = System.currentTimeMillis();
        String dedupKey = source + "|" + clean;
        synchronized (this) {
            Long prev = mRecentDedup.get(dedupKey);
            if (prev != null && (now - prev) < DEDUP_WINDOW_MS) return;
            mRecentDedup.put(dedupKey, now);

            mEntries.add(new Entry(now, severity, source, clean));
            while (mEntries.size() > MAX_ENTRIES) {
                mEntries.remove(0);
            }

            if (!mPanelOpen) {
                if (severity == Severity.MAJOR) {
                    mUnreadLevel = UnreadLevel.RED;
                } else if (severity == Severity.MEDIUM && mUnreadLevel != UnreadLevel.RED) {
                    mUnreadLevel = UnreadLevel.ORANGE;
                }
            }
        }
        notifyListeners();
    }

    /** Records a terminal session exit when it fails or crashes. */
    public void recordSessionExit(@Nullable String sessionName, int exitStatus) {
        if (!mEnabled) return;
        if (exitStatus == 0 || exitStatus == 130) return; // normal exit or Ctrl+C
        String label = (sessionName == null || sessionName.trim().isEmpty()) ? "session" : sessionName.trim();
        if (exitStatus >= 128 && exitStatus != 255) {
            int signal = exitStatus - 128;
            record(Severity.MAJOR, "session", label + " crashed (signal " + signal + ", exit " + exitStatus + ")");
        } else if (exitStatus == 255) {
            record(Severity.MAJOR, "session", label + " terminated unexpectedly (exit 255)");
        } else {
            record(Severity.MEDIUM, "session", label + " exited with code " + exitStatus);
        }
    }

    /** Records a background Termux task/script failure or stderr output. */
    public void recordBackgroundTaskFailure(@Nullable String label, int exitCode, @Nullable String stderr) {
        if (!mEnabled) return;
        String name = (label == null || label.trim().isEmpty()) ? "task" : label.trim();
        String detail = firstMeaningfulLine(stderr);
        if (exitCode >= 128) {
            record(Severity.MAJOR, "task", name + " crashed (exit " + exitCode + ")" + (detail.isEmpty() ? "" : ": " + detail));
        } else if (exitCode != 0) {
            record(Severity.MEDIUM, "task", name + " failed (exit " + exitCode + ")" + (detail.isEmpty() ? "" : ": " + detail));
        } else if (!detail.isEmpty()) {
            Severity sev = classifyLine(detail);
            if (sev != null) record(sev, "task", name + ": " + detail);
        }
    }

    /** Debounced inspection of the latest lines written to an active terminal session. */
    public void inspectSessionOutput(@Nullable TerminalSession session) {
        if (!mEnabled || session == null) return;
        final String handle = session.mHandle != null ? session.mHandle : String.valueOf(System.identityHashCode(session));
        synchronized (mPendingInspections) {
            Runnable existing = mPendingInspections.get(handle);
            if (existing != null) mMainHandler.removeCallbacks(existing);
            Runnable task = () -> {
                synchronized (mPendingInspections) {
                    mPendingInspections.remove(handle);
                }
                scanSessionBottomRows(session);
            };
            mPendingInspections.put(handle, task);
            mMainHandler.postDelayed(task, 260L);
        }
    }

    private void scanSessionBottomRows(@NonNull TerminalSession session) {
        if (!mEnabled) return;
        TerminalEmulator emulator = session.getEmulator();
        if (emulator == null) return;
        TerminalBuffer screen = emulator.getScreen();
        if (screen == null) return;

        int cursorRow = emulator.getCursorRow();
        int cols = emulator.mColumns;
        if (cols <= 0) return;

        int startRow = Math.max(-screen.getActiveTranscriptRows(), cursorRow - 8);
        int endRow = Math.max(startRow, cursorRow);
        String chunk;
        try {
            chunk = screen.getSelectedText(0, startRow, cols - 1, endRow);
        } catch (Throwable t) {
            return;
        }
        if (chunk == null || chunk.isEmpty()) return;

        String source = (session.mSessionName == null || session.mSessionName.trim().isEmpty())
            ? "terminal" : session.mSessionName.trim();
        String[] lines = chunk.split("\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.length() < 5) continue;
            // Skip interactive shell prompts so typed commands like "grep error" aren't logged.
            if (looksLikePromptLine(line)) continue;
            Severity sev = classifyLine(line);
            if (sev != null) {
                record(sev, source, line);
            }
        }
    }

    private static boolean looksLikePromptLine(@NonNull String line) {
        if (line.startsWith("$ ") || line.startsWith("# ") || line.startsWith("~ ")
            || line.startsWith("❯ ") || line.startsWith("➜ ") || line.startsWith("λ ")
            || line.startsWith("% ")) {
            return true;
        }
        int promptIdx = line.indexOf(" > ");
        if (promptIdx > 0 && promptIdx < 48 && line.substring(0, promptIdx).contains("@")) {
            return true;
        }
        return line.matches("^[A-Za-z0-9._-]+@[A-Za-z0-9.:_-]+[:~][^$#%❯➜]*[$#%❯➜]\\s.*");
    }

    @Nullable
    public static Severity classifyLine(@NonNull String line) {
        if (MAJOR_PATTERN.matcher(line).find()) return Severity.MAJOR;
        if (MEDIUM_PATTERN.matcher(line).find()) return Severity.MEDIUM;
        if (MINOR_PATTERN.matcher(line).find()) return Severity.MINOR;
        return null;
    }

    /* ---------------------------------------------------------------------------------------- */
    /* Live file tailing for scripts & background tasks                                         */
    /* ---------------------------------------------------------------------------------------- */

    private void pollEventFiles() {
        tailErrorEventsFile();
        tailToastEventsFile();
    }

    private void tailErrorEventsFile() {
        File file = getErrorEventsFile();
        if (!file.isFile()) {
            mEventFileOffset = 0L;
            return;
        }
        long length = file.length();
        if (length < mEventFileOffset) mEventFileOffset = 0L;
        if (length == mEventFileOffset) {
            maybeTruncateOversizedLog(file, true);
            return;
        }

        byte[] raw = readRangeBytes(file, mEventFileOffset, length);
        if (raw == null || raw.length == 0) return;

        // Avoid splitting a partial line that a writer is mid-flush on: advance to the last newline
        // unless the file has been quiet for > 1.5s or the chunk hit our 64KB cap.
        int usableLen = raw.length;
        int lastNl = lastNewlineIndex(raw);
        if (lastNl >= 0 && lastNl + 1 < raw.length
            && (System.currentTimeMillis() - file.lastModified()) < 1500L) {
            usableLen = lastNl + 1;
        }
        mEventFileOffset += usableLen;

        String chunk = new String(raw, 0, usableLen, StandardCharsets.UTF_8);
        for (String line : chunk.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            // Format: <epoch_ms>|<MINOR|MEDIUM|MAJOR>|<source>|<message>
            String[] parts = trimmed.split("\\|", 4);
            if (parts.length < 4) continue;
            Severity sev = parseSeverity(parts[1]);
            String source = parts[2].trim().isEmpty() ? "script" : parts[2].trim();
            String msg = parts[3].trim();
            record(sev, source, msg);
        }
        maybeTruncateOversizedLog(file, true);
    }

    private void tailToastEventsFile() {
        File file = getToastEventsFile();
        if (!file.isFile()) {
            mToastFileOffset = 0L;
            return;
        }
        long length = file.length();
        if (length < mToastFileOffset) mToastFileOffset = 0L;
        if (length == mToastFileOffset) {
            maybeTruncateOversizedLog(file, false);
            return;
        }

        byte[] raw = readRangeBytes(file, mToastFileOffset, length);
        if (raw == null || raw.length == 0) return;
        mToastFileOffset += raw.length;

        String chunk = new String(raw, StandardCharsets.UTF_8);
        String lastMessage = null;
        for (String line : chunk.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) lastMessage = trimmed;
        }
        if (lastMessage != null) {
            final String toastMsg = sanitizeMessage(lastMessage);
            if (!toastMsg.isEmpty()) {
                mMainHandler.post(() -> Toast.makeText(mContext, toastMsg, Toast.LENGTH_LONG).show());
            }
        }
        maybeTruncateOversizedLog(file, false);
    }

    /** Prevents event logs from growing unbounded across months of daily terminal usage. */
    private void maybeTruncateOversizedLog(@NonNull File file, boolean isErrorLog) {
        if (file.length() <= MAX_EVENT_LOG_BYTES) return;
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(0L);
            if (isErrorLog) mEventFileOffset = 0L;
            else mToastFileOffset = 0L;
        } catch (Throwable ignored) {}
    }

    private static int lastNewlineIndex(@NonNull byte[] bytes) {
        for (int i = bytes.length - 1; i >= 0; i--) {
            if (bytes[i] == '\n') return i;
        }
        return -1;
    }

    @Nullable
    private static byte[] readRangeBytes(@NonNull File file, long start, long end) {
        long toRead = Math.min(end - start, 65536L);
        if (toRead <= 0) return null;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            raf.seek(start);
            byte[] buf = new byte[(int) toRead];
            int read = raf.read(buf);
            if (read <= 0) return null;
            if (read == buf.length) return buf;
            byte[] trimmed = new byte[read];
            System.arraycopy(buf, 0, trimmed, 0, read);
            return trimmed;
        } catch (Exception e) {
            return null;
        }
    }

    @NonNull
    private static Severity parseSeverity(@Nullable String raw) {
        if (raw == null) return Severity.MEDIUM;
        switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "MINOR":
            case "INFO":
            case "WARN":
                return Severity.MINOR;
            case "MAJOR":
            case "FATAL":
            case "RED":
                return Severity.MAJOR;
            case "MEDIUM":
            case "ORANGE":
            default:
                return Severity.MEDIUM;
        }
    }

    @NonNull
    private static String sanitizeMessage(@Nullable String raw) {
        if (raw == null) return "";
        String cleaned = raw.replaceAll("\u001B\\[[;\\d]*[ -/]*[@-~]", "")
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim();
        if (cleaned.length() > 260) cleaned = cleaned.substring(0, 257) + "...";
        return cleaned;
    }

    @NonNull
    private static String firstMeaningfulLine(@Nullable String text) {
        if (text == null) return "";
        for (String line : text.split("\n")) {
            String t = sanitizeMessage(line);
            if (!t.isEmpty()) return t;
        }
        return "";
    }
}
