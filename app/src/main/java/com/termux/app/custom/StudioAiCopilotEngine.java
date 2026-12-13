package com.termux.app.custom;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Smart Inventory-Aware AI Copilot, Inline Ghost Text &amp; Live Monitor Engine.
 *
 * <p>Active only when the Privacy AI switch is ON, the AI module is activated, Copilot is enabled,
 * and a local LLama model or Cloud API is configured/loaded.</p>
 *
 * <ul>
 *   <li><b>Inline Ghost Text Autocomplete &amp; Autocorrect</b>: renders translucent ghost text
 *       directly after the terminal cursor, grounded in actually installed commands, packages,
 *       subcommands, current-directory files, and learned habits. Press {@code Tab} or {@code →}
 *       to accept.</li>
 *   <li><b>Package-Aware Intelligence</b>: checks {@link StudioSystemInventory} so missing tools
 *       suggest installing the right package for the active distro ({@code pkg}/{@code apt}/{@code apk})
 *       instead of suggesting broken commands.</li>
 *   <li><b>Grounded AI Advice &amp; Error Diagnosis</b>: injects real distro, package inventory,
 *       workspace project type, and stderr into Copilot &amp; Atlas prompts for high accuracy.</li>
 * </ul>
 */
public final class StudioAiCopilotEngine implements StudioAiPanelController.TerminalContextProvider {

    public static final class Suggestion {
        @NonNull public final String badge;
        @NonNull public final String summary;
        @Nullable public final String command;
        /** Inline ghost text drawn directly after the cursor (either a suffix or "  → fix"). */
        @Nullable public final String ghostDisplay;
        /** True if accepting replaces the entire prompt line; false if it appends {@link #appendSuffix}. */
        public final boolean replacesInput;
        /** Exact text appended when {@link #replacesInput} is false (inline completion). */
        @Nullable public final String appendSuffix;
        public final boolean isErrorOrTip;
        public final boolean isAutocorrect;

        public Suggestion(@NonNull String badge, @NonNull String summary,
                          @Nullable String command, boolean replacesInput, boolean isErrorOrTip) {
            this(badge, summary, command, null, replacesInput, null, isErrorOrTip, false);
        }

        public Suggestion(@NonNull String badge, @NonNull String summary,
                          @Nullable String command, @Nullable String ghostDisplay,
                          boolean replacesInput, @Nullable String appendSuffix,
                          boolean isErrorOrTip, boolean isAutocorrect) {
            this.badge = badge;
            this.summary = summary;
            this.command = command;
            this.ghostDisplay = ghostDisplay;
            this.replacesInput = replacesInput;
            this.appendSuffix = appendSuffix;
            this.isErrorOrTip = isErrorOrTip;
            this.isAutocorrect = isAutocorrect;
        }
    }

    private static final String MEMORY_FILE_NAME = "studio_ai_memory.json";
    private static final long LONG_SCRIPT_THRESHOLD_MS = 6_000L;
    private static final long AI_QUERY_COOLDOWN_MS = 4_000L;
    private static final int MAX_RECENT_HISTORY = 28;

    private static final Map<String, List<String>> SUBCOMMAND_DICT = new HashMap<>();
    static {
        SUBCOMMAND_DICT.put("git", Arrays.asList("status", "diff", "add", "commit", "push", "pull", "checkout", "switch", "branch", "log", "clone", "merge", "rebase", "stash", "reset", "fetch", "init"));
        SUBCOMMAND_DICT.put("pkg", Arrays.asList("install", "uninstall", "upgrade", "update", "search", "show", "list-installed", "autoclean", "files"));
        SUBCOMMAND_DICT.put("apt", Arrays.asList("install", "remove", "upgrade", "update", "search", "show", "autoremove", "list", "purge"));
        SUBCOMMAND_DICT.put("apk", Arrays.asList("add", "del", "update", "upgrade", "search", "info", "list"));
        SUBCOMMAND_DICT.put("dnf", Arrays.asList("install", "remove", "upgrade", "update", "search", "info", "list", "autoremove"));
        SUBCOMMAND_DICT.put("yum", Arrays.asList("install", "remove", "update", "search", "info", "list"));
        SUBCOMMAND_DICT.put("pacman", Arrays.asList("-S", "-Syu", "-Rns", "-Ss", "-Qi", "-Q"));
        SUBCOMMAND_DICT.put("brew", Arrays.asList("install", "uninstall", "upgrade", "update", "search", "info", "list"));
        SUBCOMMAND_DICT.put("pip", Arrays.asList("install", "uninstall", "list", "freeze", "show", "search", "check"));
        SUBCOMMAND_DICT.put("npm", Arrays.asList("install", "run", "start", "test", "build", "init", "update", "audit"));
        SUBCOMMAND_DICT.put("cargo", Arrays.asList("build", "run", "test", "check", "new", "init", "add", "clean"));
        SUBCOMMAND_DICT.put("docker", Arrays.asList("ps", "images", "run", "exec", "logs", "build", "compose", "stop", "rm", "pull", "restart", "inspect"));
        SUBCOMMAND_DICT.put("systemctl", Arrays.asList("status", "restart", "start", "stop", "reload", "enable", "disable", "list-units", "daemon-reload"));
        SUBCOMMAND_DICT.put("journalctl", Arrays.asList("-u", "-f", "-xe", "--since", "-n"));
        SUBCOMMAND_DICT.put("proot-distro", Arrays.asList("list", "install", "login", "remove", "backup", "restore", "reset"));
        SUBCOMMAND_DICT.put("usb-bridge", Arrays.asList("status", "list", "info", "serial", "format", "ui"));
        SUBCOMMAND_DICT.put("studio-vault-cli", Arrays.asList("list", "status", "get", "set", "delete"));
        SUBCOMMAND_DICT.put("studio-tunnel", Arrays.asList("list", "start", "stop", "status"));
        SUBCOMMAND_DICT.put("studio-clip", Arrays.asList("get", "set", "history", "clear"));
        SUBCOMMAND_DICT.put("saf-bridge", Arrays.asList("ls", "cat", "cp", "rm", "mkdir", "stat"));
        SUBCOMMAND_DICT.put("renew", Arrays.asList("session", "settings", "termux", "all"));
        SUBCOMMAND_DICT.put("tmux", Arrays.asList("ls", "attach", "new", "kill-session", "detach"));
        SUBCOMMAND_DICT.put("adb", Arrays.asList("devices", "shell", "install", "logcat", "connect", "pair", "forward", "pull", "push"));
    }

    /** Matches standard remote/local shell prompts when OSC 133 markers are absent (e.g. remote SSH servers). */
    private static final Pattern PAT_FALLBACK_PROMPT = Pattern.compile(
        "^(?:\\([^)\\n]{1,32}\\)\\s*)?(?:\\[?[A-Za-z0-9._-]+@[A-Za-z0-9._-]+[^$#%❯➜\\n]{0,80}\\]?|~?/[A-Za-z0-9._/~-]{0,60}|~)?\\s*([$#%❯➜])\\s(.*)$"
    );
    private static final Pattern PAT_REMOTE_USER_HOST = Pattern.compile(
        "(?:\\[?|^|\\s)([A-Za-z0-9._-]+@[A-Za-z0-9._-]+)(?::|\\s|\\])"
    );
    private static final Pattern PAT_PASSWORD_PROMPT = Pattern.compile(
        "(?i)(password|passphrase|pin|otp|verification code|enter secret)\\s*:"
    );

    private static final List<String> FILE_ARG_COMMANDS = Arrays.asList(
        "cat", "bat", "head", "tail", "less", "more", "nano", "vim", "nvim", "rm", "cp", "mv",
        "chmod", "chown", "ls", "cd", "python", "python3", "node", "sh", "bash", "open", "view",
        "preview", "file", "stat", "wc", "grep", "tar", "unzip", "gzip", "diff", "source"
    );

    private static final Pattern PAT_PY_MODULE = Pattern.compile("No module named ['\"]([^'\"]+)['\"]");
    private static final Pattern PAT_NODE_MODULE = Pattern.compile("Cannot find module ['\"]([^'\"]+)['\"]");
    private static final Pattern PAT_CMD_NOT_FOUND = Pattern.compile("(?:bash:|sh:|zsh:)\\s*(?:line \\d+:\\s*)?([A-Za-z0-9._-]+):\\s*(?:command )?not found");
    private static final Pattern PAT_PERM_DENIED = Pattern.compile("([./A-Za-z0-9_-]+):\\s*Permission denied");
    private static final Pattern PAT_SHARED_LIB = Pattern.compile("error while loading shared libraries:\\s*([^:\\s]+)");
    private static final Pattern PAT_ADDR_IN_USE = Pattern.compile("Address already in use|EADDRINUSE");
    private static final Pattern PAT_UNREC_OPT = Pattern.compile("unrecognized option ['\"]([^'\"]+)['\"]");

    private final TermuxActivity mActivity;
    private final StudioAiPanelController mAiPanelController;
    private final Runnable mOnBadgeChanged;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final ExecutorService mIoExecutor = Executors.newSingleThreadExecutor();

    private LinearLayout mCopilotBar;

    // Learned memory
    private final Map<String, Integer> mCommandFreq = new HashMap<>();
    private final Map<String, Map<String, Integer>> mTransitions = new HashMap<>();
    private final ArrayDeque<String> mRecentCommands = new ArrayDeque<>(MAX_RECENT_HISTORY);
    private final ArrayDeque<String> mRecentSummaries = new ArrayDeque<>(10);

    // Live command/script monitoring
    private @Nullable String mActiveCommand = null;
    private long mActiveCommandStartMs = 0L;
    private @Nullable String mLastCompletedCommand = null;
    private int mLastExitCode = 0;
    private @Nullable String mLastErrorSnippet = null;
    private int mCommandsSinceLastTip = 0;
    private long mLastAiQueryMs = 0L;
    private boolean mMemoryLoaded = false;
    private boolean mDestroyed = false;

    // Active Ghost Text + Copilot Bar + Notification Dot state
    private @Nullable Suggestion mPendingNotification = null;
    private @Nullable Suggestion mCurrentBarSuggestion = null;
    private @Nullable Suggestion mActiveGhostSuggestion = null;
    private @Nullable String mLastAnalyzedPromptInput = null;
    private @Nullable Runnable mTypingDebounceRunnable = null;
    private @Nullable String mLastRemoteErrorKey = null;

    public StudioAiCopilotEngine(@NonNull TermuxActivity activity,
                                 @NonNull StudioAiPanelController aiPanelController,
                                 @NonNull Runnable onBadgeChanged) {
        mActivity = activity;
        mAiPanelController = aiPanelController;
        mOnBadgeChanged = onBadgeChanged;
    }

    public void attach() {
        mCopilotBar = mActivity.findViewById(R.id.studio_copilot_bar);
        mAiPanelController.setTerminalContextProvider(this);
        loadMemoryAsync();
        // Warm up the installed commands/packages inventory asynchronously
        StudioSystemInventory.refreshAsync(mActivity.getApplicationContext(), getActiveEnvName());
        // Auto-fetch Cloud API key asynchronously so Copilot activates automatically if a key exists
        StudioAiConfig.warmAutoFetchCloudKeyAsync(mActivity.getApplicationContext(),
            () -> mMain.post(() -> {
                if (!mDestroyed) mOnBadgeChanged.run();
            }));
    }

    /** True only when privacy switch is ON, AI module activated, Copilot enabled, AND AI model/Cloud ready. */
    public boolean isActive() {
        return !mDestroyed
            && StudioAiConfig.isAiFeaturesEnabled(mActivity)
            && StudioAiConfig.isModuleActivated(mActivity)
            && StudioAiConfig.isAiCopilotEnabled(mActivity)
            && StudioAiConfig.isAiLoadedAndReady(mActivity);
    }

    public boolean hasPendingNotification() {
        return isActive() && mPendingNotification != null;
    }

    public boolean hasActiveGhostSuggestion() {
        return isActive() && mActiveGhostSuggestion != null && mActiveGhostSuggestion.command != null;
    }

    /**
     * Accepts the currently displayed inline ghost text (triggered by Tab or Right-Arrow at EOL).
     * Returns true if a ghost suggestion was consumed.
     */
    public boolean acceptGhostSuggestion() {
        Suggestion ghost = mActiveGhostSuggestion;
        if (!isActive() || ghost == null || ghost.command == null) return false;
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null || !session.isRunning()) return false;
        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.isAlternateBufferActive()) return false;
        boolean atPrompt = emu.isAtShellPrompt()
            ? emu.isCursorAtEndOfPromptLine()
            : (extractLivePromptInputWithFallback(emu) != null);
        if (!atPrompt) return false;

        clearGhostText();
        hideBar();
        if (!ghost.replacesInput && ghost.appendSuffix != null && !ghost.appendSuffix.isEmpty()) {
            session.write(ghost.appendSuffix);
        } else {
            session.write("\u0015" + ghost.command);
        }
        return true;
    }

    /** Called when the user opens the AI sidebar/HUD: surfaces the pending tip/fix card & clears the dot. */
    public void onAiPanelOpened() {
        Suggestion pending = mPendingNotification;
        if (pending != null) {
            mPendingNotification = null;
            mOnBadgeChanged.run();
            mAiPanelController.showCopilotSuggestionBanner(
                pending.badge,
                pending.summary,
                pending.command,
                null
            );
        }
    }

    public void refreshState() {
        if (!isActive()) {
            mPendingNotification = null;
            clearGhostText();
            hideBar();
        } else {
            StudioSystemInventory.getSnapshot(mActivity, getActiveEnvName());
        }
        mOnBadgeChanged.run();
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Live Terminal Hooks                                                                          */
    /* -------------------------------------------------------------------------------------------- */

    public void onSessionInput(@NonNull TerminalSession session, @NonNull byte[] data, int offset, int count) {
        if (!isActive()) return;
        for (int i = offset; i < offset + count; i++) {
            byte b = data[i];
            if (b == '\r' || b == '\n') {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    captureCommandBeforeExecution(session);
                } else {
                    mMain.post(() -> captureCommandBeforeExecution(session));
                }
                return;
            }
            if (b == 0x03 || b == 0x1b) { // Ctrl+C or Esc clears ghost text immediately
                mMain.post(this::clearGhostText);
            }
        }
    }

    private void captureCommandBeforeExecution(@NonNull TerminalSession session) {
        clearGhostText();
        hideBar();
        // If Copilot's Run button already set mActiveCommand, keep it accurately
        if (mActiveCommand != null && !mActiveCommand.isEmpty()) return;
        TerminalEmulator emu = session.getEmulator();
        if (emu == null) return;
        String typed = extractLivePromptInputWithFallback(emu);
        if (typed != null && !typed.trim().isEmpty()) {
            mActiveCommand = typed.trim();
            // On remote SSH / non-OSC133 sessions, track package installs to refresh remote inventory
            if (!emu.isAtShellPrompt() && isPackageChangeCommand(mActiveCommand)) {
                RemoteServerManager.Server srv = RemoteServerManager.getInstance(mActivity).getServerForSession(session);
                if (srv != null) {
                    mMain.postDelayed(() -> StudioSystemInventory.invalidateRemote(mActivity, srv), 4_000L);
                }
            }
        }
    }

    public void onShellPromptReady(@NonNull TerminalSession session) {
        if (!isActive()) {
            clearGhostText();
            hideBar();
            return;
        }
        mLastAnalyzedPromptInput = "";
        clearGhostText();
    }

    public void onShellCommandStarted(@NonNull TerminalSession session) {
        if (!isActive()) return;
        mActiveCommandStartMs = System.currentTimeMillis();
        clearGhostText();
        hideBar();
    }

    public void onShellCommandFinished(@NonNull TerminalSession session, int exitCode) {
        if (!isActive()) return;
        long durationMs = mActiveCommandStartMs > 0
            ? (System.currentTimeMillis() - mActiveCommandStartMs) : 0L;
        mActiveCommandStartMs = 0L;

        String cmd = mActiveCommand;
        mActiveCommand = null;
        mLastExitCode = exitCode;

        if (cmd != null && !cmd.isEmpty()) {
            recordCommandInMemory(cmd, exitCode);
            mLastCompletedCommand = cmd;
            // Refresh installed command/package inventory right after package installs/removals
            if (exitCode == 0 && isPackageChangeCommand(cmd)) {
                StudioSystemInventory.invalidateAndRefresh(mActivity, getActiveEnvName());
            }
        }

        // 1. Non-zero exit (ignore Ctrl+C = 130 & normal grep/diff empty exits)
        if (exitCode != 0 && exitCode != 130 && !(exitCode == 1 && isBenignExitOne(cmd))) {
            String tail = captureTailOutput(session, 16);
            mLastErrorSnippet = tail;
            handleCommandError(session, cmd != null ? cmd : "(command)", exitCode, tail);
            return;
        }

        mLastErrorSnippet = null;

        // 2. Long-running script finished cleanly -> alert user
        if (durationMs >= LONG_SCRIPT_THRESHOLD_MS && cmd != null) {
            String sec = String.format(Locale.US, "%.1fs", durationMs / 1000.0);
            Suggestion done = new Suggestion(
                "✦ Script Done",
                "Finished \"" + trimEllipsis(cmd, 34) + "\" in " + sec + " (exit 0)",
                null,
                false,
                true
            );
            postNotificationAndBar(done, true);
            return;
        }

        // 3. Learned next-step workflow prediction (only if target command is actually installed)
        if (cmd != null) {
            String nextPred = predictNextCommand(cmd);
            StudioSystemInventory.Snapshot snap = StudioSystemInventory.getSnapshot(mActivity, getActiveEnvName());
            if (nextPred != null && isCommandHeadAvailable(nextPred, snap)) {
                showBarSuggestion(new Suggestion(
                    "✦ Next",
                    nextPred,
                    nextPred,
                    null,
                    false,
                    null,
                    false,
                    false
                ));
            }
        }

        // 4. Periodic contextual tip (lights up AI HUD notification dot softly every 5 commands)
        mCommandsSinceLastTip++;
        if (mCommandsSinceLastTip >= 5 && mPendingNotification == null) {
            mCommandsSinceLastTip = 0;
            generateContextualTipAsync(session);
        }
    }

    /** Called when terminal screen text updates — drives real-time inline ghost text across ALL envs (Native, PRoot & Remote SSH)! */
    public void onTerminalOutput(@Nullable TerminalSession session) {
        if (session == null || !isActive()) {
            if (!isActive()) {
                clearGhostText();
                hideBar();
            }
            return;
        }
        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.isAlternateBufferActive()) {
            clearGhostText();
            return;
        }
        if (mTypingDebounceRunnable != null) mMain.removeCallbacks(mTypingDebounceRunnable);
        mTypingDebounceRunnable = () -> evaluateLivePromptInput(session);
        mMain.postDelayed(mTypingDebounceRunnable, 55L);
    }

    private void evaluateLivePromptInput(@NonNull TerminalSession session) {
        if (!isActive()) {
            clearGhostText();
            return;
        }
        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.isAlternateBufferActive()) {
            clearGhostText();
            return;
        }

        boolean usingOsc133 = emu.isAtShellPrompt();
        String typed;
        if (usingOsc133) {
            if (!emu.isCursorAtEndOfPromptLine()) {
                clearGhostText();
                return;
            }
            typed = emu.getActivePromptInput();
        } else {
            typed = extractLivePromptInputWithFallback(emu);
        }

        if (typed == null) {
            clearGhostText();
            return;
        }

        // In remote SSH / non-OSC133 sessions, when a fresh empty prompt reappears after an error,
        // automatically inspect the recent terminal lines so error-fix & autocorrect work on servers too!
        if (!usingOsc133 && typed.trim().isEmpty()) {
            maybeDetectNonOsc133Error(session);
        }

        if (typed.equals(mLastAnalyzedPromptInput)) return;
        mLastAnalyzedPromptInput = typed;

        if (typed.trim().isEmpty()) {
            clearGhostText();
            if (mCurrentBarSuggestion != null && !mCurrentBarSuggestion.isErrorOrTip) {
                hideBar();
            }
            return;
        }
        if (typed.trim().length() < 2) {
            clearGhostText();
            hideBar();
            return;
        }

        StudioSystemInventory.Snapshot inventory = resolveSnapshotForSession(session);
        List<String> cwdEntries = inventory.isRemote
            ? Collections.emptyList()
            : StudioSystemInventory.listCwdEntries(session);

        Suggestion s = computeLiveSuggestion(typed, inventory, cwdEntries, mCommandFreq, mRecentCommands);
        if (s != null) {
            applyGhostText(s);
            showBarSuggestion(s);
        } else {
            clearGhostText();
            if (mCurrentBarSuggestion == null || !mCurrentBarSuggestion.isErrorOrTip) {
                hideBar();
            }
        }
    }

    /** Resolves the right inventory snapshot for Termux Native, PRoot Distro, OR Remote SSH Server sessions. */
    @NonNull
    private StudioSystemInventory.Snapshot resolveSnapshotForSession(@Nullable TerminalSession session) {
        RemoteServerManager.Server activeSrv = RemoteServerManager.getInstance(mActivity).getServerForSession(session);
        String cursorRow = getCursorRowText(session != null ? session.getEmulator() : null);
        if (activeSrv != null || detectRemotePromptHint(cursorRow) != null) {
            String hint = captureTailOutput(session != null ? session : mActivity.getCurrentSession(), 12);
            return StudioSystemInventory.getRemoteSnapshot(mActivity, activeSrv, hint);
        }
        return StudioSystemInventory.getSnapshot(mActivity, getActiveEnvName());
    }

    /** Detects command errors in remote SSH / non-OSC133 sessions when a fresh prompt appears after stderr. */
    private void maybeDetectNonOsc133Error(@NonNull TerminalSession session) {
        String tail = captureTailOutput(session, 10);
        if (tail.isEmpty()) return;
        String[] lines = tail.split("\n");
        // Exclude the bottom prompt line itself
        StringBuilder errBody = new StringBuilder();
        int end = Math.max(0, lines.length - 1);
        int start = Math.max(0, end - 6);
        for (int i = start; i < end; i++) {
            errBody.append(lines[i]).append('\n');
        }
        String snippet = errBody.toString().trim();
        if (snippet.isEmpty()) return;
        if (!PAT_CMD_NOT_FOUND.matcher(snippet).find()
            && !PAT_PY_MODULE.matcher(snippet).find()
            && !PAT_NODE_MODULE.matcher(snippet).find()
            && !PAT_PERM_DENIED.matcher(snippet).find()
            && !PAT_ADDR_IN_USE.matcher(snippet).find()
            && !snippet.contains("Unable to locate package")) {
            return;
        }
        String dedupKey = snippet.length() > 140 ? snippet.substring(snippet.length() - 140) : snippet;
        if (dedupKey.equals(mLastRemoteErrorKey)) return;
        mLastRemoteErrorKey = dedupKey;
        String failedCmd = mActiveCommand != null ? mActiveCommand : "(remote command)";
        mActiveCommand = null;
        mLastExitCode = 1;
        mLastErrorSnippet = snippet;
        handleCommandError(session, failedCmd, 1, snippet);
    }

    /**
     * Extracts typed command input from the active cursor row when OSC 133 is unavailable
     * (e.g., remote SSH servers, Alpine ash, custom PS1 prompts). Returns null if cursor is not
     * at the end of a recognizable shell prompt line or if a password prompt is shown.
     */
    @Nullable
    public static String extractFallbackPromptInput(@Nullable String cursorRowText, int cursorCol) {
        if (cursorRowText == null || cursorCol <= 0) return null;
        int safeCol = Math.min(cursorCol, cursorRowText.length());
        String beforeCursor = cursorRowText.substring(0, safeCol);
        String afterCursor = safeCol < cursorRowText.length() ? cursorRowText.substring(safeCol) : "";
        if (!afterCursor.trim().isEmpty()) return null;
        if (PAT_PASSWORD_PROMPT.matcher(beforeCursor).find()) return null;

        // Fast path for exact prompt + space with empty command (e.g. "ubuntu@srv:~$ ")
        if (beforeCursor.matches("^(?:\\([^)\\n]{1,32}\\)\\s*)?(?:\\[?[A-Za-z0-9._-]+@[A-Za-z0-9._-]+[^$#%❯➜\\n]{0,80}\\]?|~?/[A-Za-z0-9._/~-]{0,60}|~)?\\s*[$#%❯➜]\\s+$")) {
            return "";
        }
        Matcher m = PAT_FALLBACK_PROMPT.matcher(beforeCursor);
        if (!m.matches()) return null;
        String typed = m.group(2);
        return typed != null ? typed : "";
    }

    /** Detects a `user@host` shell prompt signature on the active cursor line (remote SSH heuristic). */
    @Nullable
    public static String detectRemotePromptHint(@Nullable String cursorRowText) {
        if (cursorRowText == null || cursorRowText.isEmpty()) return null;
        Matcher m = PAT_REMOTE_USER_HOST.matcher(cursorRowText);
        if (m.find()) {
            String userHost = m.group(1);
            if (userHost != null && !userHost.contains("localhost") && !userHost.startsWith("u0_a")) {
                return userHost;
            }
        }
        return null;
    }

    @Nullable
    private static String extractLivePromptInputWithFallback(@NonNull TerminalEmulator emu) {
        if (emu.isAlternateBufferActive()) return null;
        if (emu.isAtShellPrompt()) {
            return emu.isCursorAtEndOfPromptLine() ? emu.getActivePromptInput() : null;
        }
        String rowText = getCursorRowText(emu);
        if (rowText == null) return null;
        int cursorCol = emu.getCursorCol();
        // Preserve trailing spaces up to cursorCol if screen selection trimmed trailing blanks
        if (cursorCol > rowText.length() && cursorCol - rowText.length() <= 4) {
            StringBuilder sb = new StringBuilder(rowText);
            while (sb.length() < cursorCol) sb.append(' ');
            rowText = sb.toString();
        }
        return extractFallbackPromptInput(rowText, cursorCol);
    }

    @Nullable
    private static String getCursorRowText(@Nullable TerminalEmulator emu) {
        if (emu == null || emu.getScreen() == null) return null;
        int row = emu.getCursorRow();
        if (row < 0 || row >= emu.mRows) return null;
        try {
            return emu.getScreen().getSelectedText(0, row, emu.mColumns - 1, row);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void applyGhostText(@NonNull Suggestion s) {
        TerminalView tv = mActivity.getTerminalView();
        if (tv == null) return;
        if (s.ghostDisplay == null || s.ghostDisplay.isEmpty()) {
            clearGhostText();
            return;
        }
        mActiveGhostSuggestion = s;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        int color = s.isAutocorrect
            ? ((palette.primaryLight & 0x00FFFFFF) | 0x99000000) // subtle tinted italic for autocorrect / install hint
            : 0x6EFFFFFF; // crisp translucent ghost suffix for inline autocomplete
        tv.setGhostText(s.ghostDisplay, color, s.isAutocorrect);
    }

    private void clearGhostText() {
        mActiveGhostSuggestion = null;
        TerminalView tv = mActivity.getTerminalView();
        if (tv != null) tv.clearGhostText();
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Error Diagnosis & Contextual Tips (Inventory-Grounded + Smarter AI)                          */
    /* -------------------------------------------------------------------------------------------- */

    private void handleCommandError(@NonNull TerminalSession session,
                                    @NonNull String cmd,
                                    int exitCode,
                                    @NonNull String tailOutput) {
        StudioSystemInventory.Snapshot inventory = resolveSnapshotForSession(session);

        // 1. Instant inventory-grounded deterministic fix
        Suggestion instant = buildHeuristicErrorFix(cmd, exitCode, tailOutput, inventory);
        if (instant != null) {
            postNotificationAndBar(instant, true);
        } else {
            Suggestion generic = new Suggestion(
                "⚠ Exit " + exitCode,
                "Error running \"" + trimEllipsis(cmd, 34) + "\" — tap AI icon for diagnosis",
                null,
                false,
                true
            );
            postNotificationAndBar(generic, false);
        }

        // 2. Ask the loaded AI asynchronously with full grounded environment + package inventory
        long now = System.currentTimeMillis();
        if (now - mLastAiQueryMs < AI_QUERY_COOLDOWN_MS) return;
        mLastAiQueryMs = now;

        String envBrief = StudioSystemInventory.buildAiContextSummary(mActivity, getActiveEnvName(), session);
        String sysPrompt = "You are a precise Linux/Termux terminal diagnostic copilot.\n"
            + "RULES:\n"
            + "- ONLY suggest commands using tools listed in 'Installed tools', OR install a missing package using the exact 'Package manager' shown.\n"
            + "- NEVER use 'sudo' in Termux Native.\n"
            + "- Reply in EXACTLY 2 short lines:\n"
            + "TIP: <concise root cause & fix, max 95 chars>\n"
            + "CMD: <one exact shell command to fix it, or NONE>";
        String userPrompt = envBrief
            + "Failed command: " + StudioAiAppOptimizer.redactSecretsForAi(cmd) + "\n"
            + "Exit code: " + exitCode + "\n"
            + "Terminal error output:\n" + trimEllipsis(StudioAiAppOptimizer.redactSecretsForAi(tailOutput), 750);

        StudioLlamaBackend.getInstance().sendQuickCompletion(mActivity, sysPrompt, userPrompt, 180, (reply, err) -> {
            if (mDestroyed || !isActive() || reply == null || reply.trim().isEmpty()) return;
            Suggestion parsed = parseCopilotReply("⚠ AI Fix", reply, inventory);
            if (parsed != null) {
                postNotificationAndBar(parsed, true);
            }
        });
    }

    private void generateContextualTipAsync(@NonNull TerminalSession session) {
        long now = System.currentTimeMillis();
        if (now - mLastAiQueryMs < AI_QUERY_COOLDOWN_MS) return;
        mLastAiQueryMs = now;

        String ctx = getLiveTerminalContext();
        if (ctx == null || ctx.isEmpty()) return;

        StudioSystemInventory.Snapshot inventory = StudioSystemInventory.getSnapshot(mActivity, getActiveEnvName());
        String sysPrompt = "You are a sharp Termux/Linux copilot. Using the user's real installed tools, "
            + "working directory, and recent commands, offer ONE genuinely useful tip or next command.\n"
            + "Only suggest installed tools (or install via the shown package manager). Never use sudo in Termux Native.\n"
            + "Reply in EXACTLY 2 short lines:\n"
            + "TIP: <practical tip under 95 chars>\n"
            + "CMD: <single ready command, or NONE>";

        StudioLlamaBackend.getInstance().sendQuickCompletion(mActivity, sysPrompt, ctx, 110, (reply, err) -> {
            if (mDestroyed || !isActive() || reply == null || reply.trim().isEmpty()) return;
            Suggestion tip = parseCopilotReply("✦ AI Tip", reply, inventory);
            if (tip != null) {
                mPendingNotification = tip;
                mOnBadgeChanged.run();
            }
        });
    }

    @Nullable
    static Suggestion parseCopilotReply(@NonNull String badge,
                                        @NonNull String rawReply,
                                        @Nullable StudioSystemInventory.Snapshot inventory) {
        String stripped = StudioLlamaBackend.stripReasoningTags(rawReply);
        if (stripped.isEmpty()) return null;
        String tip = null;
        String cmd = null;
        for (String line : stripped.replace("\r\n", "\n").split("\n")) {
            String t = line.trim();
            if (t.toUpperCase(Locale.ROOT).startsWith("TIP:")) {
                tip = t.substring(4).trim();
            } else if (t.toUpperCase(Locale.ROOT).startsWith("CMD:")) {
                cmd = sanitizeSuggestedCommand(t.substring(4).trim(), inventory);
            }
        }
        if (tip == null || tip.isEmpty()) {
            String first = stripped.trim().split("\n")[0].trim();
            if (first.isEmpty()) return null;
            tip = trimEllipsis(first, 100);
        }
        return new Suggestion(badge, tip, cmd, null, false, null, true, false);
    }

    @Nullable
    static String sanitizeSuggestedCommand(@Nullable String rawCmd,
                                           @Nullable StudioSystemInventory.Snapshot inventory) {
        if (rawCmd == null) return null;
        String c = rawCmd.replace("`", "").trim();
        if (c.startsWith("$ ")) c = c.substring(2).trim();
        if (c.isEmpty() || "NONE".equalsIgnoreCase(c) || "N/A".equalsIgnoreCase(c)) return null;
        if (c.contains("\n") || c.length() > 180) return null;
        // Strip hallucinated 'sudo ' on native Termux where sudo is not installed
        if (inventory != null && "native".equalsIgnoreCase(inventory.envName)
            && c.startsWith("sudo ") && !inventory.isCommandInstalled("sudo")) {
            c = c.substring(5).trim();
        }
        if (c.isEmpty() || !StudioAiAppOptimizer.isCommandSafeForOneTap(c)) return null;
        return c;
    }

    @Nullable
    public static Suggestion buildHeuristicErrorFix(@NonNull String cmd,
                                                    int exitCode,
                                                    @NonNull String tailOutput,
                                                    @NonNull StudioSystemInventory.Snapshot inventory) {
        // 1. Missing Python module
        Matcher pyMod = PAT_PY_MODULE.matcher(tailOutput);
        if (pyMod.find()) {
            String mod = pyMod.group(1);
            if (mod != null && !mod.isEmpty()) {
                String pipCmd = inventory.isCommandInstalled("pip")
                    ? ("pip install " + mod)
                    : (inventory.isCommandInstalled("python3")
                        ? ("python3 -m pip install " + mod)
                        : inventory.buildInstallCommand("pip"));
                return new Suggestion("⚠ Missing Module", "Python module '" + mod + "' not installed",
                    pipCmd, false, true);
            }
        }
        // 2. Missing Node module
        Matcher nodeMod = PAT_NODE_MODULE.matcher(tailOutput);
        if (nodeMod.find()) {
            String mod = nodeMod.group(1);
            if (mod != null && !mod.isEmpty() && !mod.startsWith(".")) {
                String fix = inventory.isCommandInstalled("npm")
                    ? ("npm install " + mod)
                    : inventory.buildInstallCommand("npm");
                return new Suggestion("⚠ Missing Module", "Node package '" + mod + "' not found",
                    fix, false, true);
            }
        }
        // 3. Command not found -> check typo against INSTALLED commands first, else install command!
        Matcher cnf = PAT_CMD_NOT_FOUND.matcher(tailOutput);
        if (cnf.find()) {
            String missing = cnf.group(1);
            if (missing != null && !missing.isEmpty()) {
                // If it's a known installable tool (e.g. git, ffmpeg, nmap), offer exact package install!
                if (StudioSystemInventory.getKnownPackageForCommand(missing) != null
                    && !inventory.isCommandInstalled(missing)) {
                    return new Suggestion("⚠ Not Installed", "'" + missing + "' is not installed",
                        inventory.buildInstallCommand(missing), false, true);
                }
                String typo = findClosestInstalledCommand(missing, inventory.installedCommands);
                if (typo != null) {
                    String rest = cmd.length() > missing.length() ? cmd.substring(missing.length()) : "";
                    return new Suggestion("⚠ Typo Fix", "Did you mean '" + typo + "'?",
                        typo + rest, false, true);
                }
                return new Suggestion("⚠ Missing Tool", "'" + missing + "' is not installed",
                    inventory.buildInstallCommand(missing), false, true);
            }
        }
        // 4. Shared library missing
        Matcher lib = PAT_SHARED_LIB.matcher(tailOutput);
        if (lib.find()) {
            String so = lib.group(1);
            String fix = "native".equalsIgnoreCase(inventory.envName)
                ? "pkg upgrade -y"
                : ("alpine".equalsIgnoreCase(inventory.envName) ? "apk upgrade" : "apt update && apt upgrade -y");
            return new Suggestion("⚠ Missing Library", "Shared lib '" + so + "' missing — upgrade packages",
                fix, false, true);
        }
        // 5. Permission denied on script
        Matcher perm = PAT_PERM_DENIED.matcher(tailOutput);
        if (perm.find()) {
            String path = perm.group(1);
            if (path != null && (path.startsWith("./") || path.endsWith(".sh"))) {
                return new Suggestion("⚠ Permission", "Script is not executable",
                    "chmod +x " + path + " && " + cmd, false, true);
            }
        }
        // 6. Port already in use
        if (PAT_ADDR_IN_USE.matcher(tailOutput).find()) {
            String inspectCmd = inventory.isCommandInstalled("ss") ? "ss -tulpn" : "ps aux";
            return new Suggestion("⚠ Port Busy", "Port is already bound by another process",
                inspectCmd, false, true);
        }
        // 7. Unrecognized flag on aliased command (e.g. cat -> bat)
        Matcher opt = PAT_UNREC_OPT.matcher(tailOutput);
        if (opt.find() && cmd.startsWith("cat ") && tailOutput.contains("--paging")) {
            return new Suggestion("⚠ Alias Fix", "'bat' not installed — run raw cat instead",
                "command " + cmd, false, true);
        }
        // 8. Not a git repo
        if (tailOutput.contains("not a git repository") && inventory.isCommandInstalled("git")) {
            return new Suggestion("⚠ Git", "Current folder is not a Git repo", "git init", false, true);
        }
        // 9. Stale package index
        if (tailOutput.contains("Unable to locate package")) {
            String upd = "native".equalsIgnoreCase(inventory.envName)
                ? "pkg update -y"
                : ("alpine".equalsIgnoreCase(inventory.envName) ? "apk update" : "apt update");
            return new Suggestion("⚠ Packages", "Package index may be outdated", upd, false, true);
        }
        return null;
    }

    /** Backwards-compatible overload for unit tests. */
    @Nullable
    public static Suggestion buildHeuristicErrorFix(@NonNull String cmd,
                                                    int exitCode,
                                                    @NonNull String tailOutput,
                                                    @NonNull String envName) {
        StudioSystemInventory.Snapshot snap = StudioSystemInventory.createTestSnapshot(
            envName,
            new java.util.HashSet<>(Arrays.asList("ls", "cat", "git", "pkg", "apt", "apk", "pip", "python3", "chmod")),
            Collections.emptySet()
        );
        return buildHeuristicErrorFix(cmd, exitCode, tailOutput, snap);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Inventory-Grounded Ghost Text Prediction & Typo Auto-Correct Engine (Unit-Testable)          */
    /* -------------------------------------------------------------------------------------------- */

    @Nullable
    public static Suggestion computeLiveSuggestion(@NonNull String typedInput,
                                                   @NonNull StudioSystemInventory.Snapshot inventory,
                                                   @NonNull List<String> cwdEntries,
                                                   @NonNull Map<String, Integer> freqMap,
                                                   @NonNull Iterable<String> recentHistory) {
        if (typedInput.trim().length() < 2) return null;
        boolean endsWithSpace = typedInput.endsWith(" ");
        String trimmed = typedInput.trim();
        String[] parts = trimmed.split("\\s+");
        if (parts.length == 0) return null;

        String head = parts[0];
        boolean headInstalled = inventory.isCommandInstalled(head);

        // 1. Missing known tool check (e.g. user typed "git " or "git status" when git is NOT installed!)
        if (!headInstalled && (parts.length >= 2 || endsWithSpace || head.length() >= 3)) {
            String knownPkg = StudioSystemInventory.getKnownPackageForCommand(head);
            if (knownPkg != null && (parts.length >= 2 || endsWithSpace)) {
                String installCmd = inventory.buildInstallCommand(head);
                return new Suggestion(
                    "✦ Install Pkg",
                    "'" + head + "' not installed",
                    installCmd,
                    "  → " + installCmd,
                    true,
                    null,
                    false,
                    true
                );
            }
        }

        // 2. Installed-command typo auto-correct (ONLY suggests commands actually installed!)
        if (!headInstalled && head.length() >= 2 && head.length() <= 20) {
            boolean hasAnyPrefixMatch = hasInstalledPrefixMatch(head, inventory.installedCommands);
            if (!hasAnyPrefixMatch || endsWithSpace || parts.length >= 2) {
                String fix = findClosestInstalledCommand(head, inventory.installedCommands);
                if (fix != null && !fix.equals(head)) {
                    String rest = typedInput.length() > head.length() ? typedInput.substring(head.length()) : "";
                    String fullFix = (fix + rest).trim();
                    return new Suggestion(
                        "✦ Fix Typo",
                        fullFix,
                        fullFix,
                        "  → " + fullFix,
                        true,
                        null,
                        false,
                        true
                    );
                }
            }
        }

        // 3. Subcommand typo auto-correct & subcommand prefix completion (ONLY when head IS installed!)
        if (headInstalled && SUBCOMMAND_DICT.containsKey(head)) {
            List<String> subs = SUBCOMMAND_DICT.get(head);
            if (subs != null) {
                if (parts.length == 1 && endsWithSpace) {
                    // e.g. "pkg " -> ghost "install "
                    String topSub = subs.get(0);
                    String full = head + " " + topSub;
                    return new Suggestion("✦ Suggest", full, full, topSub, false, topSub, false, false);
                } else if (parts.length >= 2) {
                    String sub = parts[1];
                    if (parts.length == 2 && !endsWithSpace) {
                        // Prefix match on subcommand (e.g. "pkg in" -> ghost "stall")
                        for (String cand : subs) {
                            if (cand.startsWith(sub) && cand.length() > sub.length()) {
                                String suffix = cand.substring(sub.length());
                                String full = head + " " + cand;
                                return new Suggestion("✦ Complete", full, full, suffix, false, suffix, false, false);
                            }
                        }
                    }
                    if (!subs.contains(sub) && sub.length() >= 3) {
                        String fixedSub = findClosestCommand(sub, subs);
                        if (fixedSub != null && !fixedSub.equals(sub) && !fixedSub.startsWith(sub)) {
                            StringBuilder rebuilt = new StringBuilder(head).append(' ').append(fixedSub);
                            for (int i = 2; i < parts.length; i++) rebuilt.append(' ').append(parts[i]);
                            String fullFix = rebuilt.toString();
                            return new Suggestion(
                                "✦ Fix Typo",
                                fullFix,
                                fullFix,
                                "  → " + fullFix,
                                true,
                                null,
                                false,
                                true
                            );
                        }
                    }
                }
            }
        }

        // 4. Current-directory file/folder ghost-text completion (e.g. "cat de" -> ghost "mo.html")
        if (headInstalled && !cwdEntries.isEmpty() && FILE_ARG_COMMANDS.contains(head)
            && (parts.length >= 2 || endsWithSpace)) {
            String argPrefix = endsWithSpace ? "" : parts[parts.length - 1];
            if (!argPrefix.startsWith("-")) {
                String matchFile = findBestCwdMatch(head, argPrefix, cwdEntries);
                if (matchFile != null && matchFile.length() > argPrefix.length()) {
                    String suffix = matchFile.substring(argPrefix.length());
                    String full = typedInput + suffix;
                    return new Suggestion("✦ File", full, full, suffix, false, suffix, false, false);
                }
            }
        }

        // 5. Learned history inline prefix completion (filtered to commands actually installed!)
        String bestLearned = null;
        int bestScore = -1;
        for (Map.Entry<String, Integer> e : freqMap.entrySet()) {
            String cand = e.getKey();
            if (cand.length() > typedInput.length() && cand.startsWith(typedInput)
                && isCommandHeadAvailable(cand, inventory)) {
                int score = e.getValue() * 10;
                if (score > bestScore) {
                    bestScore = score;
                    bestLearned = cand;
                }
            }
        }
        if (bestLearned == null) {
            for (String r : recentHistory) {
                if (r.length() > typedInput.length() && r.startsWith(typedInput)
                    && isCommandHeadAvailable(r, inventory)) {
                    bestLearned = r;
                    break;
                }
            }
        }
        if (bestLearned != null) {
            String suffix = bestLearned.substring(typedInput.length());
            return new Suggestion("✦ Predict", bestLearned, bestLearned, suffix, false, suffix, false, false);
        }

        // 6. Installed binary / command prefix completion (e.g. "pyt" -> ghost "hon3", "proot-" -> "distro")
        if (parts.length == 1 && !endsWithSpace && head.length() >= 2) {
            String bestBin = findBestInstalledPrefixMatch(head, inventory.installedCommands);
            if (bestBin != null && bestBin.length() > head.length()) {
                String suffix = bestBin.substring(head.length());
                return new Suggestion("✦ Command", bestBin, bestBin, suffix, false, suffix, false, false);
            }
        }

        // 7. Environment-aware installed templates (e.g. "pkg u" -> "pdate && pkg upgrade -y", "python3 " -> "-m http.server 8080")
        for (String tmpl : getEnvironmentTemplates(inventory)) {
            if (tmpl.length() > typedInput.length() && tmpl.startsWith(typedInput)
                && isCommandHeadAvailable(tmpl, inventory)) {
                String suffix = tmpl.substring(typedInput.length());
                return new Suggestion("✦ Suggest", tmpl, tmpl, suffix, false, suffix, false, false);
            }
        }

        return null;
    }

    /** Backwards-compatible overload for existing unit tests. */
    @Nullable
    public static Suggestion computeLiveSuggestion(@NonNull String typedInput,
                                                   @NonNull Map<String, Integer> freqMap,
                                                   @NonNull Iterable<String> recentHistory) {
        StudioSystemInventory.Snapshot snap = StudioSystemInventory.createTestSnapshot(
            "native",
            new java.util.HashSet<>(Arrays.asList("ls", "cd", "cat", "git", "pkg", "apt", "pip", "python3", "curl", "tar", "chmod", "proot-distro")),
            Collections.emptySet()
        );
        return computeLiveSuggestion(typedInput, snap, Collections.emptyList(), freqMap, recentHistory);
    }

    @NonNull
    private static List<String> getEnvironmentTemplates(@NonNull StudioSystemInventory.Snapshot inv) {
        List<String> list = new ArrayList<>();
        String pm = inv.getPackageManager();
        if ("pkg".equals(pm)) {
            list.add("pkg update && pkg upgrade -y");
            list.add("pkg install -y ");
            list.add("pkg search ");
            list.add("pkg list-installed");
        } else if ("apk".equals(pm)) {
            list.add("apk update && apk upgrade");
            list.add("apk add ");
            list.add("apk search ");
        } else {
            list.add("apt update && apt upgrade -y");
            list.add("apt install -y ");
            list.add("apt search ");
        }
        list.addAll(Arrays.asList(
            "git status", "git diff", "git log --oneline -n 10", "git add .", "git commit -m \"\"",
            "git pull --rebase", "git push", "pip install ", "python3 -m http.server 8080",
            "ls -la", "find . -maxdepth 2", "df -h", "free -h", "ps aux", "ss -tulpn",
            "tar -xzvf ", "chmod +x ", "curl -fsSL ", "proot-distro list"
        ));
        return list;
    }

    private static boolean isCommandHeadAvailable(@NonNull String cmdLine,
                                                  @NonNull StudioSystemInventory.Snapshot inv) {
        String trimmed = cmdLine.trim();
        if (trimmed.isEmpty()) return false;
        int sp = trimmed.indexOf(' ');
        String head = sp > 0 ? trimmed.substring(0, sp) : trimmed;
        return inv.isCommandInstalled(head);
    }

    private static boolean hasInstalledPrefixMatch(@NonNull String prefix, @NonNull Set<String> installed) {
        for (String c : installed) {
            if (c.startsWith(prefix)) return true;
        }
        return false;
    }

    @Nullable
    private static String findBestInstalledPrefixMatch(@NonNull String prefix, @NonNull Set<String> installed) {
        String best = null;
        for (String c : installed) {
            if (c.length() > prefix.length() && c.startsWith(prefix)) {
                // Prefer shorter, cleaner command names (e.g. python3 over python3.12-config)
                if (best == null || c.length() < best.length()
                    || (c.length() == best.length() && c.compareTo(best) < 0)) {
                    best = c;
                }
            }
        }
        return best;
    }

    @Nullable
    private static String findBestCwdMatch(@NonNull String head,
                                           @NonNull String argPrefix,
                                           @NonNull List<String> cwdEntries) {
        boolean dirsOnly = "cd".equals(head);
        boolean pyOnly = "python".equals(head) || "python3".equals(head);
        boolean jsOnly = "node".equals(head);
        boolean shOnly = "sh".equals(head) || "bash".equals(head) || "source".equals(head);

        String fallback = null;
        for (String entry : cwdEntries) {
            if (argPrefix.isEmpty() && entry.startsWith(".")) continue;
            if (!entry.startsWith(argPrefix)) continue;
            boolean isDir = entry.endsWith("/");
            if (dirsOnly && !isDir) continue;
            if (pyOnly && entry.endsWith(".py")) return entry;
            if (jsOnly && (entry.endsWith(".js") || entry.endsWith(".mjs") || entry.endsWith(".ts"))) return entry;
            if (shOnly && entry.endsWith(".sh")) return entry;
            if (fallback == null) fallback = entry;
        }
        return fallback;
    }

    @Nullable
    static String findClosestInstalledCommand(@NonNull String token, @NonNull Set<String> installed) {
        int maxDist = token.length() <= 3 ? 1 : 2;
        String best = null;
        int bestDist = maxDist + 1;
        for (String c : installed) {
            if (c.length() < 2) continue;
            if (Math.abs(c.length() - token.length()) > maxDist) continue;
            int d = damerauLevenshtein(token, c);
            if (d > 0 && d < bestDist) {
                bestDist = d;
                best = c;
            } else if (d == bestDist && best != null && c.length() < best.length()) {
                best = c;
            }
        }
        return best;
    }

    @Nullable
    static String findClosestCommand(@NonNull String token, @NonNull List<String> candidates) {
        int maxDist = token.length() <= 3 ? 1 : 2;
        String best = null;
        int bestDist = maxDist + 1;
        for (String c : candidates) {
            if (Math.abs(c.length() - token.length()) > maxDist) continue;
            int d = damerauLevenshtein(token, c);
            if (d > 0 && d < bestDist) {
                bestDist = d;
                best = c;
            }
        }
        return best;
    }

    static int damerauLevenshtein(@NonNull String a, @NonNull String b) {
        int la = a.length(), lb = b.length();
        int[][] dp = new int[la + 1][lb + 1];
        for (int i = 0; i <= la; i++) dp[i][0] = i;
        for (int j = 0; j <= lb; j++) dp[0][j] = j;
        for (int i = 1; i <= la; i++) {
            for (int j = 1; j <= lb; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                int v = Math.min(Math.min(dp[i - 1][j] + 1, dp[i][j - 1] + 1), dp[i - 1][j - 1] + cost);
                if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
                    v = Math.min(v, dp[i - 2][j - 2] + 1);
                }
                dp[i][j] = v;
            }
        }
        return dp[la][lb];
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Slim Copilot Suggestion Bar UI & HUD Notification Dot                                        */
    /* -------------------------------------------------------------------------------------------- */

    private void postNotificationAndBar(@NonNull Suggestion suggestion, boolean showInBottomBar) {
        mPendingNotification = suggestion;
        mOnBadgeChanged.run();
        if (showInBottomBar) {
            showBarSuggestion(suggestion);
        }
    }

    private void showBarSuggestion(@NonNull Suggestion suggestion) {
        mMain.post(() -> {
            if (mCopilotBar == null || !isActive()) return;
            mCurrentBarSuggestion = suggestion;
            mCopilotBar.removeAllViews();

            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
            int accent = palette.primary;

            GradientDrawable barBg = new GradientDrawable();
            barBg.setColor(0xFF171B21);
            barBg.setStroke(dp(1), (accent & 0x00FFFFFF) | 0x44000000);
            mCopilotBar.setBackground(barBg);

            // Badge chip
            TextView badgeTv = new TextView(mActivity);
            badgeTv.setText(suggestion.badge);
            badgeTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            badgeTv.setTypeface(Typeface.DEFAULT_BOLD);
            badgeTv.setTextColor(suggestion.badge.startsWith("⚠") ? 0xFFFFB74D : palette.primaryLight);
            badgeTv.setPadding(dp(7), dp(3), dp(7), dp(3));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(suggestion.badge.startsWith("⚠") ? 0x33FF9800 : ((accent & 0x00FFFFFF) | 0x26000000));
            badgeBg.setCornerRadius(dp(99));
            badgeTv.setBackground(badgeBg);
            mCopilotBar.addView(badgeTv);

            // Suggestion text
            TextView textTv = new TextView(mActivity);
            String label = suggestion.command != null && !suggestion.isErrorOrTip
                ? (suggestion.badge.contains("Install")
                    ? (suggestion.summary + " → " + suggestion.command)
                    : suggestion.command)
                : (suggestion.command != null
                    ? (suggestion.summary + " → " + suggestion.command)
                    : suggestion.summary);
            textTv.setText(label);
            textTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            textTv.setTextColor(0xFFE6EDF3);
            textTv.setTypeface(suggestion.isErrorOrTip ? Typeface.DEFAULT : Typeface.MONOSPACE);
            textTv.setSingleLine(true);
            textTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textLp.leftMargin = dp(8);
            textLp.rightMargin = dp(6);
            mCopilotBar.addView(textTv, textLp);

            // Action chips
            if (suggestion.command != null && !suggestion.command.trim().isEmpty()) {
                final String cmd = suggestion.command.trim();
                TextView acceptBtn = makeBarAction(
                    suggestion.ghostDisplay != null ? "Tab" : "Insert",
                    0xFFE6EDF3,
                    0xFF262C36
                );
                acceptBtn.setOnClickListener(v -> {
                    if (!suggestion.replacesInput && suggestion.appendSuffix != null && !suggestion.appendSuffix.isEmpty()) {
                        applySuffixToPrompt(suggestion.appendSuffix, false, cmd);
                    } else {
                        applyCommandToPrompt(cmd, suggestion.replacesInput, false);
                    }
                });
                mCopilotBar.addView(acceptBtn);

                TextView runBtn = makeBarAction("Run", 0xFF0E1114, accent);
                runBtn.setTypeface(Typeface.DEFAULT_BOLD);
                LinearLayout.LayoutParams runLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                runLp.leftMargin = dp(5);
                runBtn.setLayoutParams(runLp);
                runBtn.setOnClickListener(v -> applyCommandToPrompt(cmd, suggestion.replacesInput || suggestion.ghostDisplay != null, true));
                mCopilotBar.addView(runBtn);
            } else {
                TextView askBtn = makeBarAction("Ask AI", 0xFF0E1114, accent);
                askBtn.setTypeface(Typeface.DEFAULT_BOLD);
                askBtn.setOnClickListener(v -> {
                    hideBar();
                    mAiPanelController.openSidebar();
                    onAiPanelOpened();
                });
                mCopilotBar.addView(askBtn);
            }

            TextView closeBtn = makeBarAction("✕", 0xFF9AA4B2, 0x00000000);
            LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            closeLp.leftMargin = dp(4);
            closeBtn.setLayoutParams(closeLp);
            closeBtn.setOnClickListener(v -> {
                clearGhostText();
                hideBar();
            });
            mCopilotBar.addView(closeBtn);

            mCopilotBar.setVisibility(View.VISIBLE);
            StudioFontHelper.applyGlobalFont(mActivity, mCopilotBar);
            if (!suggestion.isErrorOrTip) textTv.setTypeface(Typeface.MONOSPACE);
        });
    }

    private void hideBar() {
        mMain.post(() -> {
            mCurrentBarSuggestion = null;
            if (mCopilotBar != null) {
                mCopilotBar.setVisibility(View.GONE);
                mCopilotBar.removeAllViews();
            }
        });
    }

    private void applySuffixToPrompt(@NonNull String suffix, boolean executeNow, @NonNull String fullCmd) {
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null || !session.isRunning()) return;
        clearGhostText();
        hideBar();
        if (executeNow) mActiveCommand = fullCmd;
        session.write(suffix + (executeNow ? "\n" : ""));
    }

    private void applyCommandToPrompt(@NonNull String command, boolean replaceExistingLine, boolean executeNow) {
        TerminalSession session = mActivity.getCurrentSession();
        if (session == null || !session.isRunning()) return;
        clearGhostText();
        hideBar();
        if (executeNow) {
            mActiveCommand = command;
        }
        if (replaceExistingLine) {
            session.write("\u0015" + command + (executeNow ? "\n" : ""));
        } else {
            session.write(command + (executeNow ? "\n" : ""));
        }
        if (executeNow) {
            Toast.makeText(mActivity, "Copilot running: " + trimEllipsis(command, 32), Toast.LENGTH_SHORT).show();
        }
    }

    private TextView makeBarAction(@NonNull String label, int textColor, int bgColor) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTextColor(textColor);
        tv.setPadding(dp(8), dp(4), dp(8), dp(4));
        if (bgColor != 0) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(bgColor);
            bg.setCornerRadius(dp(99));
            tv.setBackground(bg);
        }
        return tv;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Grounded Live Context Provider for Atlas Chat                                                */
    /* -------------------------------------------------------------------------------------------- */

    @Override
    @Nullable
    public String getLiveTerminalContext() {
        if (mDestroyed || !StudioAiConfig.isAiFeaturesEnabled(mActivity)) return null;
        TerminalSession session = mActivity.getCurrentSession();
        StringBuilder sb = new StringBuilder();
        sb.append(StudioSystemInventory.buildAiContextSummary(mActivity, getActiveEnvName(), session));
        sb.append("App Health Monitor: ")
            .append(StudioAiHealthMonitor.getCompactAiContextSummary(mActivity))
            .append('\n');

        if (session != null) {
            TerminalEmulator emu = session.getEmulator();
            if (emu != null) {
                String currentInput = extractLivePromptInputWithFallback(emu);
                if (currentInput != null && !currentInput.trim().isEmpty()) {
                    sb.append("Currently typed in prompt: ")
                        .append(StudioAiAppOptimizer.redactSecretsForAi(currentInput.trim())).append('\n');
                }
            }
            String liveScreen = captureTailOutput(session, 24);
            if (!liveScreen.trim().isEmpty()) {
                sb.append("Live terminal screen (most recent lines):\n");
                sb.append(trimEllipsis(StudioAiAppOptimizer.redactSecretsForAi(liveScreen.trim()), 1400)).append('\n');
            }
        }
        if (!mRecentSummaries.isEmpty()) {
            sb.append("Recent commands:\n");
            for (String s : mRecentSummaries) {
                sb.append("- ").append(StudioAiAppOptimizer.redactSecretsForAi(s)).append('\n');
            }
        }
        if (mLastErrorSnippet != null && !mLastErrorSnippet.trim().isEmpty()) {
            sb.append("Last error output (exit ").append(mLastExitCode).append("):\n");
            sb.append(trimEllipsis(StudioAiAppOptimizer.redactSecretsForAi(mLastErrorSnippet.trim()), 500)).append('\n');
        }
        return sb.toString();
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Persistent Habit & Workflow Memory (studio_ai_memory.json)                                   */
    /* -------------------------------------------------------------------------------------------- */

    private synchronized void recordCommandInMemory(@NonNull String cmd, int exitCode) {
        if (!StudioAiConfig.isAiFeaturesEnabled(mActivity)) return;
        String clean = cmd.trim();
        if (clean.isEmpty() || clean.length() > 140 || clean.contains("\n")) return;
        String lower = clean.toLowerCase(Locale.ROOT);
        if (lower.contains("pass") || lower.contains("token") || lower.contains("api_key") || lower.contains("secret")) {
            return;
        }

        if (mRecentSummaries.size() >= 10) mRecentSummaries.removeFirst();
        mRecentSummaries.addLast(clean + " (exit " + exitCode + ")");

        if (exitCode == 0) {
            Integer cur = mCommandFreq.get(clean);
            mCommandFreq.put(clean, cur == null ? 1 : (cur + 1));

            if (mLastCompletedCommand != null && !mLastCompletedCommand.equals(clean)) {
                Map<String, Integer> nextMap = mTransitions.get(mLastCompletedCommand);
                if (nextMap == null) {
                    nextMap = new HashMap<>();
                    mTransitions.put(mLastCompletedCommand, nextMap);
                }
                Integer tc = nextMap.get(clean);
                nextMap.put(clean, tc == null ? 1 : (tc + 1));
            }
            mRecentCommands.remove(clean);
            if (mRecentCommands.size() >= MAX_RECENT_HISTORY) mRecentCommands.removeLast();
            mRecentCommands.addFirst(clean);
            saveMemoryAsync();
        }
    }

    @Nullable
    private synchronized String predictNextCommand(@NonNull String prevCmd) {
        Map<String, Integer> nextMap = mTransitions.get(prevCmd.trim());
        if (nextMap == null || nextMap.isEmpty()) return null;
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> e : nextMap.entrySet()) {
            if (e.getValue() > bestCount) {
                bestCount = e.getValue();
                best = e.getKey();
            }
        }
        return bestCount >= 2 ? best : null;
    }

    private void loadMemoryAsync() {
        mIoExecutor.execute(() -> {
            try {
                File f = new File(mActivity.getFilesDir(), MEMORY_FILE_NAME);
                if (!f.isFile()) {
                    mMemoryLoaded = true;
                    return;
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (FileInputStream fis = new FileInputStream(f)) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = fis.read(buf)) != -1) out.write(buf, 0, n);
                }
                JSONObject json = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
                synchronized (this) {
                    JSONObject freq = json.optJSONObject("freq");
                    if (freq != null) {
                        Iterator<String> it = freq.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            mCommandFreq.put(k, freq.optInt(k, 1));
                        }
                    }
                    JSONObject trans = json.optJSONObject("trans");
                    if (trans != null) {
                        Iterator<String> it = trans.keys();
                        while (it.hasNext()) {
                            String k = it.next();
                            JSONObject sub = trans.optJSONObject(k);
                            if (sub != null) {
                                Map<String, Integer> map = new HashMap<>();
                                Iterator<String> sit = sub.keys();
                                while (sit.hasNext()) {
                                    String sk = sit.next();
                                    map.put(sk, sub.optInt(sk, 1));
                                }
                                mTransitions.put(k, map);
                            }
                        }
                    }
                    JSONArray rec = json.optJSONArray("recent");
                    if (rec != null) {
                        for (int i = 0; i < rec.length() && i < MAX_RECENT_HISTORY; i++) {
                            String item = rec.optString(i, "");
                            if (!item.isEmpty()) mRecentCommands.addLast(item);
                        }
                    }
                    mMemoryLoaded = true;
                }
            } catch (Throwable ignored) {
                mMemoryLoaded = true;
            }
        });
    }

    private void saveMemoryAsync() {
        if (!mMemoryLoaded) return;
        mIoExecutor.execute(() -> {
            try {
                JSONObject json = new JSONObject();
                synchronized (this) {
                    JSONObject freq = new JSONObject();
                    List<Map.Entry<String, Integer>> entries = new ArrayList<>(mCommandFreq.entrySet());
                    Collections.sort(entries, (a, b) -> Integer.compare(b.getValue(), a.getValue()));
                    int limit = Math.min(120, entries.size());
                    for (int i = 0; i < limit; i++) {
                        freq.put(entries.get(i).getKey(), entries.get(i).getValue());
                    }
                    json.put("freq", freq);

                    JSONObject trans = new JSONObject();
                    int tCount = 0;
                    for (Map.Entry<String, Map<String, Integer>> e : mTransitions.entrySet()) {
                        if (++tCount > 80) break;
                        JSONObject sub = new JSONObject();
                        for (Map.Entry<String, Integer> se : e.getValue().entrySet()) {
                            sub.put(se.getKey(), se.getValue());
                        }
                        trans.put(e.getKey(), sub);
                    }
                    json.put("trans", trans);

                    JSONArray rec = new JSONArray();
                    for (String r : mRecentCommands) rec.put(r);
                    json.put("recent", rec);
                }
                File f = new File(mActivity.getFilesDir(), MEMORY_FILE_NAME);
                File tmp = new File(mActivity.getFilesDir(), MEMORY_FILE_NAME + ".tmp");
                try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
                    fos.write(json.toString().getBytes(StandardCharsets.UTF_8));
                    fos.getFD().sync();
                }
                if (!tmp.renameTo(f)) {
                    // Fallback direct overwrite if rename fails
                    try (FileOutputStream fos = new FileOutputStream(f, false)) {
                        fos.write(json.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            } catch (Throwable ignored) {}
        });
    }

    private static boolean isPackageChangeCommand(@NonNull String cmd) {
        String lower = cmd.toLowerCase(Locale.ROOT);
        if (lower.startsWith("sudo ")) lower = lower.substring(5).trim();
        return lower.startsWith("pkg ") || lower.startsWith("apt ") || lower.startsWith("apt-get ")
            || lower.startsWith("apk ") || lower.startsWith("dnf ") || lower.startsWith("yum ")
            || lower.startsWith("pacman ") || lower.startsWith("brew ")
            || lower.startsWith("pip ") || lower.startsWith("pip3 ")
            || lower.startsWith("npm ") || lower.startsWith("cargo ");
    }

    private static boolean isBenignExitOne(@Nullable String cmd) {
        if (cmd == null) return false;
        String t = cmd.trim();
        return t.startsWith("grep ") || t.startsWith("rg ") || t.startsWith("diff ") || t.startsWith("test ");
    }

    @NonNull
    private String getActiveEnvName() {
        String distro = StudioPrefsManager.getSharedPreferences(mActivity).getString("active_distro_name", null);
        return (distro != null && !distro.trim().isEmpty()) ? distro.trim() : "native";
    }

    @NonNull
    private static String captureTailOutput(@NonNull TerminalSession session, int maxLines) {
        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.getScreen() == null) return "";
        String full = emu.getScreen().getTranscriptTextWithoutJoinedLines();
        if (full == null || full.isEmpty()) return "";
        String[] lines = full.split("\n");
        int start = Math.max(0, lines.length - maxLines);
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < lines.length; i++) {
            String l = lines[i].trim();
            if (!l.isEmpty()) sb.append(l).append('\n');
        }
        return sb.toString();
    }

    private int dp(int v) {
        return StudioThemeEngine.dpToPx(mActivity, v);
    }

    @NonNull
    private static String trimEllipsis(@NonNull String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    public void onDestroy() {
        mDestroyed = true;
        clearGhostText();
        mMain.removeCallbacksAndMessages(null);
        mIoExecutor.shutdownNow();
    }
}
