package com.termux.app.custom;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxActivity;
import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * <b>Byte Mixer</b> — Universal Interactive Canvas, All-File / All-Media &amp; Sandboxed GUI/UI Engine.
 *
 * <p>Works natively across ALL environments (Termux, Debian, Ubuntu, Alpine, SSH) both via automatic
 * PTY stream/open interception AND via the on-demand {@code bytemixer} / {@code byte-mixer} CLI.</p>
 */
public final class StudioCodePreviewEngine {

    private static final int MAX_TEXT_CAPTURE_BYTES = 512 * 1024;
    private static final int MAX_BINARY_CAPTURE_BYTES = 8 * 1024 * 1024;
    private static final long STREAM_SETTLE_MS = 420L;
    private static final long MAX_HOLD_TIMEOUT_MS = 6500L;
    private static final long ENTER_WINDOW_MS = 8000L;

    private static final byte[] OSC_133_C_BEL = "\033]133;C\007".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OSC_133_C_ST  = "\033]133;C\033\\".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OSC_133_D_PREFIX = "\033]133;D".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OSC_133_A_PREFIX = "\033]133;A".getBytes(StandardCharsets.UTF_8);
    private static final Pattern ANSI_STRIP = Pattern.compile(
        "\\x1B\\[[0-9;?]*[ -/]*[@-~]|\\x1B\\][^\\x07\\x1B]*(?:\\x07|\\x1B\\\\)|\\x1B[@-Z\\\\-_]");

    /** Commands that manage/inspect files rather than opening content — NEVER trigger Byte Mixer prompt! */
    private static final Set<String> NON_OPEN_COMMANDS = new HashSet<>(Arrays.asList(
        "ls", "ll", "la", "dir", "rm", "rmdir", "mv", "cp", "mkdir", "touch", "chmod", "chown",
        "ln", "stat", "file", "wc", "du", "df", "free", "ps", "top", "htop", "kill", "pwd", "cd",
        "find", "locate", "which", "whereis", "type", "grep", "egrep", "fgrep", "rg", "git",
        "tar", "zip", "unzip", "gzip", "gunzip", "xz", "7z", "scp", "rsync", "ssh", "ping",
        "ip", "ss", "netstat", "md5sum", "sha256sum", "sha1sum", "cksum", "pkg", "apt", "apk",
        "pip", "npm", "npx", "cargo", "make", "cmake", "env", "export", "alias", "history", "man",
        "bytemixer", "byte-mixer", "usb-bridge", "adb-bridge", "nfc-bridge", "hw-bridge", "termux-nfc", "renew"
    ));

    /** Commands explicitly intended to open/view/dump a file. */
    private static final Set<String> FILE_OPEN_COMMANDS = new HashSet<>(Arrays.asList(
        "cat", "bat", "head", "tail", "less", "more", "open", "xdg-open", "termux-open",
        "view", "preview", "display", "play", "ffplay", "mpv"
    ));

    /** Explicit file-viewer verbs where the target file itself should trigger Byte Mixer even without stdout bytes. */
    private static final Set<String> EXPLICIT_VIEW_VERBS = new HashSet<>(Arrays.asList(
        "open", "xdg-open", "termux-open", "view", "preview", "display", "play"
    ));

    private static final class SessionCapture {
        boolean inCommand = false;
        long lastEnterMs = 0L;
        @Nullable String lastEnteredCommand = null;
        @Nullable File resolvedTargetFile = null;
        @Nullable StudioCodePreviewDialog.CodeType targetFileType = null;
        boolean commandDisallowed = false;

        boolean bufferingPotentialCode = false;
        boolean holdingForRender = false;
        boolean dialogOpen = false;
        @Nullable StudioCodePreviewDialog.CodeType detectedType = null;
        final ByteArrayOutputStream rawBuffer = new ByteArrayOutputStream(4096);
        final ByteArrayOutputStream deferredPromptBytes = new ByteArrayOutputStream(512);
        @Nullable Runnable settleRunnable = null;
        @Nullable Runnable maxTimeoutRunnable = null;
        @Nullable Dialog activeChoiceDialog = null;
        @Nullable StudioCodePreviewDialog activeViewerDialog = null;
    }

    private final TermuxActivity mActivity;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Map<String, SessionCapture> mCaptures = new HashMap<>();
    private boolean mDestroyed = false;

    public StudioCodePreviewEngine(@NonNull TermuxActivity activity) {
        mActivity = activity;
    }

    /**
     * Direct launcher used by {@code bytemixer [file | --canvas]} CLI and internal UI actions.
     * Opens any file type, media type, code GUI, or an interactive blank Canvas immediately!
     */
    @NonNull
    public static String openDirectFromBridge(@Nullable Activity fgActivity,
                                              @Nullable String rawArg,
                                              @Nullable String cwd) {
        if (fgActivity == null || fgActivity.isFinishing() || fgActivity.isDestroyed()) {
            return "ERR Byte Mixer requires Termux Studio in foreground";
        }
        String arg = rawArg == null ? "" : rawArg.trim();
        final StudioCodePreviewDialog.CodeType type;
        final File targetFile;
        final String displayTitle;
        final String textPayload;

        if (arg.isEmpty() || "--canvas".equalsIgnoreCase(arg) || "canvas".equalsIgnoreCase(arg)) {
            type = StudioCodePreviewDialog.CodeType.CANVAS;
            targetFile = null;
            displayTitle = "Byte Mixer Canvas";
            textPayload = "";
        } else {
            File f = resolveDirectFile(arg, cwd);
            if (f == null || !f.isFile()) {
                return "ERR File not found: " + arg;
            }
            targetFile = f;
            displayTitle = f.getName();
            type = detectFileType(f);
            textPayload = null;
        }

        new Handler(Looper.getMainLooper()).post(() -> {
            if (fgActivity.isFinishing() || fgActivity.isDestroyed()) return;
            StudioCodePreviewDialog dialog = new StudioCodePreviewDialog(
                fgActivity, type, textPayload, null, targetFile, displayTitle);
            dialog.preRenderAndShow(null, null);
        });
        return "OK Opened " + displayTitle + " in Byte Mixer (" + type.label + ")";
    }

    @Nullable
    private static File resolveDirectFile(@NonNull String rawArg, @Nullable String cwd) {
        String p = rawArg.replace("\"", "").replace("'", "").trim();
        if (p.startsWith("~/")) {
            p = TermuxConstants.TERMUX_HOME_DIR_PATH + p.substring(1);
        }
        File f = p.startsWith("/") ? new File(p)
            : new File((cwd != null && !cwd.isEmpty()) ? cwd : TermuxConstants.TERMUX_HOME_DIR_PATH, p);
        if (f.isFile()) return f;

        // Also check installed PRoot distro rootfs directories if launched from inside Debian/Ubuntu/Alpine
        for (String distro : StudioPrefsManager.SUPPORTED_DISTROS) {
            File rootfs = StudioEnvironmentBridge.findDistroRootfs(distro);
            if (rootfs != null) {
                File cand = p.startsWith("/") ? new File(rootfs, p.substring(1)) : new File(rootfs, "root/" + p);
                if (cand.isFile()) return cand;
            }
        }
        return null;
    }

    @NonNull
    public static StudioCodePreviewDialog.CodeType detectFileType(@NonNull File file) {
        byte[] head = new byte[64];
        int read = 0;
        try (FileInputStream fis = new FileInputStream(file)) {
            read = fis.read(head);
        } catch (Throwable ignored) {}

        if (read >= 4) {
            StudioCodePreviewDialog.CodeType magic = detectBinaryMagic(head, 0, read);
            if (magic != null) return magic;
        }
        StudioCodePreviewDialog.CodeType byExt = detectByExtension(file.getName());
        if (byExt != null) return byExt;

        if (read > 0 && looksLikeBinaryStream(head, 0, read)) {
            return StudioCodePreviewDialog.CodeType.BINARY;
        }
        return StudioCodePreviewDialog.CodeType.CODE;
    }

    @NonNull
    public static StudioCodePreviewDialog.CodeType classifyPayload(@Nullable String fileName,
                                                                   @Nullable byte[] data) {
        if (data != null && data.length >= 4) {
            StudioCodePreviewDialog.CodeType magic = detectBinaryMagic(data, 0, Math.min(data.length, 64));
            if (magic != null) return magic;
        }
        if (fileName != null && !fileName.isEmpty()) {
            StudioCodePreviewDialog.CodeType byExt = detectByExtension(fileName);
            if (byExt != null) return byExt;
        }
        if (data != null && data.length > 0 && looksLikeBinaryStream(data, 0, Math.min(data.length, 256))) {
            return StudioCodePreviewDialog.CodeType.BINARY;
        }
        if (data != null && data.length > 0) {
            String sample = new String(data, 0, Math.min(data.length, 8192), java.nio.charset.StandardCharsets.UTF_8);
            StudioCodePreviewDialog.CodeType doc = detectCompleteDocument(sample);
            if (doc != null) return doc;
        }
        return StudioCodePreviewDialog.CodeType.CODE;
    }

    public void onSessionInput(@NonNull TerminalSession session, @NonNull byte[] data, int offset, int count) {
        if (mDestroyed) return;
        SessionCapture cap = getOrCreate(session);
        for (int i = offset; i < offset + count; i++) {
            byte b = data[i];
            if (b == 0x03) { // Ctrl+C — abort any hold immediately
                mHandler.post(() -> abortHold(session, cap));
                return;
            }
            if (b == '\r' || b == '\n') {
                cap.lastEnterMs = System.currentTimeMillis();
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    snapshotCommandOnEnter(session, cap);
                } else {
                    mHandler.post(() -> snapshotCommandOnEnter(session, cap));
                }
            }
        }
    }

    private void snapshotCommandOnEnter(@NonNull TerminalSession session, @NonNull SessionCapture cap) {
        TerminalEmulator emu = session.getEmulator();
        if (emu == null) return;
        String typed = emu.getActivePromptInput();
        if (typed == null) return;
        String clean = typed.trim();
        if (clean.isEmpty()) return;

        cap.lastEnteredCommand = clean;
        cap.commandDisallowed = isDisallowedCommand(clean);
        cap.resolvedTargetFile = null;
        cap.targetFileType = null;

        if (!cap.commandDisallowed) {
            String activeDistro = StudioPrefsManager.getSharedPreferences(mActivity).getString("active_distro_name", null);
            File target = resolveOpenedLocalFile(clean, StudioSystemInventory.resolveSessionCwd(session), activeDistro);
            if (target != null && target.isFile()) {
                StudioCodePreviewDialog.CodeType extType = detectByExtension(target.getName());
                if (extType == null && isExplicitViewVerb(clean)) {
                    extType = detectFileType(target);
                }
                if (extType != null) {
                    cap.resolvedTargetFile = target;
                    cap.targetFileType = extType;
                }
            }
        }
    }

    public void onShellCommandStarted(@NonNull TerminalSession session) {
        SessionCapture cap = getOrCreate(session);
        cap.inCommand = true;
    }

    public void onShellCommandFinished(@NonNull TerminalSession session) {
        SessionCapture cap = getOrCreate(session);
        cap.inCommand = false;
    }

    /**
     * Main-thread interceptor invoked from {@link TerminalSession}.
     * Returns {@code true} if the bytes were consumed/held by Byte Mixer.
     */
    public boolean onSessionOutput(@NonNull TerminalSession session, @NonNull byte[] data, int length) {
        if (mDestroyed || length <= 0) return false;
        if (!StudioPrefsManager.isCodePreviewEngineEnabled(mActivity)) {
            SessionCapture existing = mCaptures.get(session.mHandle);
            if (existing != null && (existing.holdingForRender || existing.bufferingPotentialCode)) {
                abortHold(session, existing);
            }
            return false;
        }
        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.isAlternateBufferActive()) {
            return false;
        }

        // Only intercept the visible foreground session
        TerminalSession current = mActivity.getCurrentSession();
        if (current != null && !current.mHandle.equals(session.mHandle)) {
            return false;
        }

        SessionCapture cap = getOrCreate(session);

        // If choice prompt or viewer dialog is open, hold returning prompt bytes cleanly
        if (cap.dialogOpen) {
            cap.deferredPromptBytes.write(data, 0, length);
            return true;
        }

        // Scan for OSC 133;C (command start)
        int oscCEnd = findOscEnd(data, 0, length, OSC_133_C_BEL, OSC_133_C_ST);
        int payloadStart = 0;
        if (oscCEnd >= 0) {
            session.injectOutputBytes(data, 0, oscCEnd);
            cap.inCommand = true;
            payloadStart = oscCEnd;
            if (payloadStart >= length) {
                return true;
            }
        }

        // Only inspect when a command is executing AND it isn't a non-opening utility (ls/rm/git/etc.)
        boolean eligible = !cap.commandDisallowed && (
            cap.inCommand
                || cap.holdingForRender
                || cap.bufferingPotentialCode
                || (System.currentTimeMillis() - cap.lastEnterMs <= ENTER_WINDOW_MS)
        );
        if (!eligible) {
            if (payloadStart > 0) {
                session.injectOutputBytes(data, payloadStart, length - payloadStart);
                return true;
            }
            return false;
        }

        // Check for OSC 133;D (command finished + prompt returning) or OSC 133;A (Alpine ash prompt start)
        int oscDStart = indexOfBytes(data, payloadStart, length, OSC_133_D_PREFIX);
        if (oscDStart < 0 && (cap.holdingForRender || cap.bufferingPotentialCode)) {
            oscDStart = indexOfBytes(data, payloadStart, length, OSC_133_A_PREFIX);
        }
        int codeEnd = (oscDStart >= 0) ? oscDStart : length;
        int codeLen = Math.max(0, codeEnd - payloadStart);

        // Initial inspection
        if (!cap.holdingForRender && !cap.bufferingPotentialCode) {
            if (codeLen == 0) {
                if (oscDStart >= 0) {
                    if (cap.resolvedTargetFile != null && cap.resolvedTargetFile.isFile()
                        && cap.targetFileType != null && isExplicitViewVerb(cap.lastEnteredCommand)) {
                        startHold(session, cap, cap.targetFileType);
                        cap.deferredPromptBytes.write(data, oscDStart, length - oscDStart);
                        cap.inCommand = false;
                        promptUserTerminalOrEngine(session, cap);
                        return true;
                    }
                    cap.inCommand = false;
                }
                if (payloadStart > 0) {
                    session.injectOutputBytes(data, payloadStart, length - payloadStart);
                    return true;
                }
                return false;
            }

            // 1. Check BINARY magic headers first (Images, PDF, Audio, Video, Archives, SQLite) on raw bytes!
            StudioCodePreviewDialog.CodeType binaryType = detectBinaryMagic(data, payloadStart, codeLen);
            if (binaryType == null && cap.resolvedTargetFile != null && cap.targetFileType != null
                && cap.targetFileType.isBinary && hasNonWhitespaceBytes(data, payloadStart, codeLen)
                && (looksLikeBinaryStream(data, payloadStart, codeLen) || isExplicitViewVerb(cap.lastEnteredCommand))
                && !looksLikeShellErrorOutput(data, payloadStart, codeLen)) {
                binaryType = cap.targetFileType;
            }
            if (binaryType != null) {
                startHold(session, cap, binaryType);
                writeCapped(cap.rawBuffer, data, payloadStart, codeLen, MAX_BINARY_CAPTURE_BYTES);
                if (oscDStart >= 0) {
                    cap.deferredPromptBytes.write(data, oscDStart, length - oscDStart);
                    cap.inCommand = false;
                    promptUserTerminalOrEngine(session, cap);
                } else {
                    scheduleSettle(session, cap, STREAM_SETTLE_MS);
                }
                return true;
            }

            // 2. Check text/code streaming start (HTML, SVG, XML) or explicit file target (CSV, JS/UI, CSS, Code)
            String probe = stripAnsi(new String(data, payloadStart, Math.min(codeLen, 2048), StandardCharsets.UTF_8));
            StudioCodePreviewDialog.CodeType instantType = detectStreamingStart(probe);
            if (instantType == null && cap.resolvedTargetFile != null && cap.targetFileType != null
                && !cap.targetFileType.isBinary
                && !looksLikeShellErrorOutput(data, payloadStart, codeLen)
                && hasNonWhitespaceBytes(data, payloadStart, codeLen)) {
                instantType = cap.targetFileType;
            }
            if (instantType != null) {
                startHold(session, cap, instantType);
                writeCapped(cap.rawBuffer, data, payloadStart, codeLen, MAX_TEXT_CAPTURE_BYTES);
                if (oscDStart >= 0) {
                    cap.deferredPromptBytes.write(data, oscDStart, length - oscDStart);
                    cap.inCommand = false;
                    promptUserTerminalOrEngine(session, cap);
                } else if (isDocumentComplete(instantType, cap.rawBuffer)) {
                    scheduleSettle(session, cap, 160L);
                } else {
                    scheduleSettle(session, cap, STREAM_SETTLE_MS);
                }
                return true;
            }

            // 3. Single-chunk complete command output (JSON, Markdown, XML, CSV, or explicit open/view)
            if (oscDStart >= 0) {
                StudioCodePreviewDialog.CodeType completeType = detectCompleteDocument(probe);
                if (completeType != null) {
                    startHold(session, cap, completeType);
                    writeCapped(cap.rawBuffer, data, payloadStart, codeLen, MAX_TEXT_CAPTURE_BYTES);
                    cap.deferredPromptBytes.write(data, oscDStart, length - oscDStart);
                    cap.inCommand = false;
                    promptUserTerminalOrEngine(session, cap);
                    return true;
                }
                if (cap.resolvedTargetFile != null && cap.resolvedTargetFile.isFile()
                    && cap.targetFileType != null && isExplicitViewVerb(cap.lastEnteredCommand)) {
                    startHold(session, cap, cap.targetFileType);
                    cap.deferredPromptBytes.write(data, oscDStart, length - oscDStart);
                    cap.inCommand = false;
                    promptUserTerminalOrEngine(session, cap);
                    return true;
                }
                cap.inCommand = false;
                if (payloadStart > 0) {
                    session.injectOutputBytes(data, payloadStart, length - payloadStart);
                    return true;
                }
                return false;
            }

            // 4. Potential start of JSON / Markdown / split HTML tag
            if (couldStartRenderableCode(probe)) {
                cap.bufferingPotentialCode = true;
                cap.rawBuffer.reset();
                writeCapped(cap.rawBuffer, data, payloadStart, codeLen, MAX_TEXT_CAPTURE_BYTES);
                schedulePotentialCheck(session, cap);
                return true;
            }

            // Not renderable -> pass straight through with zero overhead
            if (payloadStart > 0) {
                session.injectOutputBytes(data, payloadStart, length - payloadStart);
                return true;
            }
            return false;
        }

        // Currently buffering potential text code
        if (cap.bufferingPotentialCode && !cap.holdingForRender) {
            if (codeLen > 0) {
                writeCapped(cap.rawBuffer, data, payloadStart, codeLen, MAX_TEXT_CAPTURE_BYTES);
            }
            String text = stripAnsi(new String(cap.rawBuffer.toByteArray(), StandardCharsets.UTF_8));
            StudioCodePreviewDialog.CodeType instantType = detectStreamingStart(text);
            if (instantType != null) {
                cap.bufferingPotentialCode = false;
                startHold(session, cap, instantType);
                if (oscDStart >= 0) {
                    cap.deferredPromptBytes.write(data, oscDStart, length - oscDStart);
                    cap.inCommand = false;
                    promptUserTerminalOrEngine(session, cap);
                } else {
                    scheduleSettle(session, cap, STREAM_SETTLE_MS);
                }
                return true;
            }
            if (oscDStart >= 0) {
                cap.bufferingPotentialCode = false;
                cancelTimers(cap);
                StudioCodePreviewDialog.CodeType completeType = detectCompleteDocument(text);
                if (completeType != null) {
                    startHold(session, cap, completeType);
                    cap.deferredPromptBytes.write(data, oscDStart, length - oscDStart);
                    cap.inCommand = false;
                    promptUserTerminalOrEngine(session, cap);
                    return true;
                }
                byte[] buffered = cap.rawBuffer.toByteArray();
                cap.rawBuffer.reset();
                cap.inCommand = false;
                if (buffered.length > 0) session.injectOutputBytes(buffered, 0, buffered.length);
                session.injectOutputBytes(data, oscDStart, length - oscDStart);
                return true;
            }
            if (cap.rawBuffer.size() > 16 * 1024) {
                flushUnmatchedBuffer(session, cap);
                return true;
            }
            schedulePotentialCheck(session, cap);
            return true;
        }

        // Currently holdingForRender (accumulating bytes before choice prompt)
        if (cap.holdingForRender) {
            int maxCap = (cap.detectedType != null && cap.detectedType.isBinary)
                ? MAX_BINARY_CAPTURE_BYTES : MAX_TEXT_CAPTURE_BYTES;
            if (codeLen > 0) {
                writeCapped(cap.rawBuffer, data, payloadStart, codeLen, maxCap);
            }
            if (oscDStart >= 0) {
                cap.deferredPromptBytes.write(data, oscDStart, length - oscDStart);
                cap.inCommand = false;
                promptUserTerminalOrEngine(session, cap);
            } else if (cap.detectedType != null && isDocumentComplete(cap.detectedType, cap.rawBuffer)) {
                scheduleSettle(session, cap, 180L);
            } else {
                scheduleSettle(session, cap, STREAM_SETTLE_MS);
            }
            return true;
        }

        return false;
    }

    private void startHold(@NonNull TerminalSession session,
                           @NonNull SessionCapture cap,
                           @NonNull StudioCodePreviewDialog.CodeType type) {
        cap.holdingForRender = true;
        cap.detectedType = type;
        cancelTimers(cap);
        cap.maxTimeoutRunnable = () -> {
            if (cap.holdingForRender && !cap.dialogOpen) {
                promptUserTerminalOrEngine(session, cap);
            }
        };
        mHandler.postDelayed(cap.maxTimeoutRunnable, MAX_HOLD_TIMEOUT_MS);
    }

    private void schedulePotentialCheck(@NonNull TerminalSession session, @NonNull SessionCapture cap) {
        if (cap.settleRunnable != null) mHandler.removeCallbacks(cap.settleRunnable);
        cap.settleRunnable = () -> {
            if (!cap.bufferingPotentialCode || cap.holdingForRender) return;
            String text = stripAnsi(new String(cap.rawBuffer.toByteArray(), StandardCharsets.UTF_8));
            StudioCodePreviewDialog.CodeType completeType = detectCompleteDocument(text);
            if (completeType != null) {
                cap.bufferingPotentialCode = false;
                startHold(session, cap, completeType);
                promptUserTerminalOrEngine(session, cap);
            } else {
                flushUnmatchedBuffer(session, cap);
            }
        };
        mHandler.postDelayed(cap.settleRunnable, 220L);
    }

    private void scheduleSettle(@NonNull TerminalSession session, @NonNull SessionCapture cap, long delayMs) {
        if (cap.settleRunnable != null) mHandler.removeCallbacks(cap.settleRunnable);
        cap.settleRunnable = () -> {
            if (cap.holdingForRender && !cap.dialogOpen) {
                promptUserTerminalOrEngine(session, cap);
            }
        };
        mHandler.postDelayed(cap.settleRunnable, delayMs);
    }

    private void flushUnmatchedBuffer(@NonNull TerminalSession session, @NonNull SessionCapture cap) {
        cancelTimers(cap);
        cap.bufferingPotentialCode = false;
        byte[] buffered = cap.rawBuffer.toByteArray();
        cap.rawBuffer.reset();
        if (buffered.length > 0) {
            session.injectOutputBytes(buffered, 0, buffered.length);
        }
    }

    /**
     * Prompts the user with a sleek, minimalist choice dialog:
     * <b>Open in Terminal</b> vs <b>Open in Byte Mixer</b> (plus a 1-tap <b>Turn off Byte Mixer</b> option).
     */
    private void promptUserTerminalOrEngine(@NonNull TerminalSession session, @NonNull SessionCapture cap) {
        cancelTimers(cap);
        if (cap.dialogOpen) return;
        if (mActivity.isFinishing() || mActivity.isDestroyed()) {
            abortHold(session, cap);
            return;
        }

        final StudioCodePreviewDialog.CodeType finalType = cap.detectedType != null
            ? cap.detectedType : StudioCodePreviewDialog.CodeType.CODE;
        final byte[] capturedBytes = cap.rawBuffer.toByteArray();
        final File matchedFile = (cap.resolvedTargetFile != null && cap.resolvedTargetFile.isFile()
            && (cap.targetFileType == null || cap.targetFileType == finalType))
            ? cap.resolvedTargetFile : null;

        if (capturedBytes.length == 0 && matchedFile == null) {
            abortHold(session, cap);
            return;
        }

        cap.dialogOpen = true;

        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        final int accent = palette.primary;

        Dialog choiceDialog = new Dialog(mActivity);
        choiceDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        choiceDialog.setCancelable(true);
        choiceDialog.setCanceledOnTouchOutside(true);
        cap.activeChoiceDialog = choiceDialog;

        LinearLayout card = new LinearLayout(mActivity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(20), dp(22), dp(16));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF1B1E23);
        cardBg.setCornerRadius(dp(28));
        cardBg.setStroke(dp(1), (accent & 0x00FFFFFF) | 0x66000000);
        card.setBackground(cardBg);
        card.setClipToOutline(true);

        // Top row: format badge + title
        LinearLayout topRow = new LinearLayout(mActivity);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = new TextView(mActivity);
        badge.setText(finalType.label);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(0xFF0E1114);
        badge.setPadding(dp(9), dp(3), dp(9), dp(3));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(accent);
        badgeBg.setCornerRadius(dp(99));
        badge.setBackground(badgeBg);
        topRow.addView(badge);

        TextView titleTv = new TextView(mActivity);
        titleTv.setText("Open in Byte Mixer?");
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(0xFFE6EDF3);
        titleTv.setMaxLines(1);
        titleTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.leftMargin = dp(10);
        topRow.addView(titleTv, tLp);
        card.addView(topRow);

        // Subtitle with filename/size + Canvas/Sandbox hint
        long byteSize = matchedFile != null ? matchedFile.length() : capturedBytes.length;
        String sourceDesc = matchedFile != null
            ? (matchedFile.getName() + " · " + StudioCodePreviewDialog.formatBytes(byteSize))
            : (finalType.label + " output · " + StudioCodePreviewDialog.formatBytes(byteSize));
        String detail = finalType.isBinary
            ? (sourceDesc + "\nRender media/canvas & inspect hex in Byte Mixer instead of dumping raw bytes.")
            : (sourceDesc + "\nOpen in Byte Mixer (Canvas / Sandboxed UI / Raw Code) or dump into Terminal.");

        TextView subTv = new TextView(mActivity);
        subTv.setText(detail);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f);
        subTv.setTextColor(0xFF9BA3AF);
        subTv.setLineSpacing(dp(2), 1.12f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(10);
        subLp.bottomMargin = dp(16);
        card.addView(subTv, subLp);

        // Action row: [Open in Terminal] [Open in Byte Mixer]
        LinearLayout btnRow = new LinearLayout(mActivity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);

        final boolean[] decided = {false};

        TextView btnTerminal = makeChoicePill("Open in Terminal", 0xFFE6EDF3, 0xFF262B33, 0x33FFFFFF);
        btnTerminal.setMaxLines(1);
        btnTerminal.setOnClickListener(v -> {
            decided[0] = true;
            choiceDialog.dismiss();
            releaseToTerminal(session, cap);
        });
        btnRow.addView(btnTerminal);

        TextView btnEngine = makeChoicePill("Open in Byte Mixer", 0xFF0E1114, accent, 0);
        btnEngine.setTypeface(Typeface.DEFAULT_BOLD);
        btnEngine.setMaxLines(1);
        LinearLayout.LayoutParams engLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        engLp.leftMargin = dp(8);
        btnEngine.setLayoutParams(engLp);
        btnEngine.setOnClickListener(v -> {
            decided[0] = true;
            choiceDialog.dismiss();
            launchViewerDialog(session, cap, finalType, capturedBytes, matchedFile);
        });
        btnRow.addView(btnEngine);
        card.addView(btnRow);

        // Subtle footer link to disable the toggleable Byte Mixer prompt if desired
        TextView disableLink = new TextView(mActivity);
        disableLink.setText("Turn off Byte Mixer");
        disableLink.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        disableLink.setTextColor(0xFF7D8590);
        disableLink.setGravity(Gravity.CENTER);
        disableLink.setPadding(dp(4), dp(12), dp(4), dp(2));
        disableLink.setOnClickListener(v -> {
            decided[0] = true;
            StudioPrefsManager.getSharedPreferences(mActivity).edit()
                .putBoolean(StudioPrefsManager.KEY_STUDIO_CODE_PREVIEW_ENGINE, false)
                .apply();
            Toast.makeText(mActivity, "Byte Mixer auto-prompt turned off (re-enable in Settings or use 'bytemixer')", Toast.LENGTH_SHORT).show();
            choiceDialog.dismiss();
            releaseToTerminal(session, cap);
        });
        card.addView(disableLink);

        StudioFontHelper.applyGlobalFont(mActivity, card);
        choiceDialog.setContentView(card);
        choiceDialog.setOnDismissListener(d -> {
            cap.activeChoiceDialog = null;
            if (!decided[0]) {
                releaseToTerminal(session, cap);
            }
        });

        try {
            choiceDialog.show();
            Window w = choiceDialog.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.width = Math.min(dp(370), mActivity.getResources().getDisplayMetrics().widthPixels - dp(32));
                lp.dimAmount = 0.65f;
                w.setAttributes(lp);
                w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            }
        } catch (Throwable t) {
            releaseToTerminal(session, cap);
        }
    }

    private void releaseToTerminal(@NonNull TerminalSession session, @NonNull SessionCapture cap) {
        cap.dialogOpen = false;
        cap.holdingForRender = false;
        cap.bufferingPotentialCode = false;
        cap.detectedType = null;

        byte[] raw = cap.rawBuffer.toByteArray();
        cap.rawBuffer.reset();
        if (raw.length > 0) session.injectOutputBytes(raw, 0, raw.length);

        byte[] def = cap.deferredPromptBytes.toByteArray();
        cap.deferredPromptBytes.reset();
        if (def.length > 0) session.injectOutputBytes(def, 0, def.length);
    }

    private void launchViewerDialog(@NonNull TerminalSession session,
                                    @NonNull SessionCapture cap,
                                    @NonNull StudioCodePreviewDialog.CodeType finalType,
                                    @NonNull byte[] capturedBytes,
                                    @Nullable File matchedFile) {
        StudioLoadingOverlay.showGlobal(mActivity, StudioLoadingOverlay.REASON_CODE_PREVIEW);
        cap.rawBuffer.reset();

        final StudioCodePreviewDialog viewer;
        final String receiptDetail;
        if (finalType.isBinary) {
            String title = matchedFile != null ? matchedFile.getName() : finalType.label;
            byte[] binaryPayload = matchedFile != null ? null : unmanglePtyOnlcr(capturedBytes);
            viewer = new StudioCodePreviewDialog(mActivity, finalType, null,
                binaryPayload, matchedFile, title);
            long sz = matchedFile != null ? matchedFile.length() : binaryPayload.length;
            receiptDetail = StudioCodePreviewDialog.formatBytes(sz);
        } else {
            String rawCaptured = capturedBytes.length > 0
                ? new String(capturedBytes, StandardCharsets.UTF_8) : "";
            String cleanCode = rawCaptured.isEmpty() ? null : extractCleanDocument(finalType, stripAnsi(rawCaptured));
            viewer = new StudioCodePreviewDialog(mActivity, finalType, cleanCode,
                null, matchedFile, matchedFile != null ? matchedFile.getName() : null);
            receiptDetail = cleanCode != null ? (countLines(cleanCode) + " lines")
                : (matchedFile != null ? StudioCodePreviewDialog.formatBytes(matchedFile.length()) : "ready");
        }
        cap.activeViewerDialog = viewer;

        viewer.preRenderAndShow(
            () -> StudioLoadingOverlay.hideGlobal(mActivity, StudioLoadingOverlay.REASON_CODE_PREVIEW),
            () -> {
                cap.dialogOpen = false;
                cap.holdingForRender = false;
                cap.detectedType = null;
                cap.activeViewerDialog = null;
                StudioLoadingOverlay.hideGlobal(mActivity, StudioLoadingOverlay.REASON_CODE_PREVIEW);

                String summary = "\r\n\033[2m[Byte Mixer · " + finalType.label
                    + " · " + receiptDetail + " mixed]\033[0m\r\n";
                byte[] summaryBytes = summary.getBytes(StandardCharsets.UTF_8);
                session.injectOutputBytes(summaryBytes, 0, summaryBytes.length);

                byte[] deferred = cap.deferredPromptBytes.toByteArray();
                cap.deferredPromptBytes.reset();
                if (deferred.length > 0) {
                    session.injectOutputBytes(deferred, 0, deferred.length);
                }
            }
        );
    }

    private void abortHold(@NonNull TerminalSession session, @NonNull SessionCapture cap) {
        cancelTimers(cap);
        StudioLoadingOverlay.hideGlobal(mActivity, StudioLoadingOverlay.REASON_CODE_PREVIEW);
        if (cap.activeChoiceDialog != null) {
            try { cap.activeChoiceDialog.dismiss(); } catch (Throwable ignored) {}
            cap.activeChoiceDialog = null;
        }
        if (cap.activeViewerDialog != null) {
            cap.activeViewerDialog.dismissSafely();
            cap.activeViewerDialog = null;
        }
        releaseToTerminal(session, cap);
    }

    private TextView makeChoicePill(@NonNull String label, int textColor, int bgColor, int strokeColor) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTextColor(textColor);
        tv.setPadding(dp(13), dp(9), dp(13), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(99));
        if (strokeColor != 0) bg.setStroke(dp(1), strokeColor);
        tv.setBackground(bg);
        return tv;
    }

    private int dp(int v) {
        return StudioThemeEngine.dpToPx(mActivity, v);
    }

    private void cancelTimers(@NonNull SessionCapture cap) {
        if (cap.settleRunnable != null) {
            mHandler.removeCallbacks(cap.settleRunnable);
            cap.settleRunnable = null;
        }
        if (cap.maxTimeoutRunnable != null) {
            mHandler.removeCallbacks(cap.maxTimeoutRunnable);
            cap.maxTimeoutRunnable = null;
        }
    }

    private SessionCapture getOrCreate(@NonNull TerminalSession session) {
        SessionCapture cap = mCaptures.get(session.mHandle);
        if (cap == null) {
            cap = new SessionCapture();
            mCaptures.put(session.mHandle, cap);
        }
        return cap;
    }

    public void onDestroy() {
        mDestroyed = true;
        mHandler.removeCallbacksAndMessages(null);
        for (SessionCapture cap : mCaptures.values()) {
            if (cap.activeChoiceDialog != null) {
                try { cap.activeChoiceDialog.dismiss(); } catch (Throwable ignored) {}
                cap.activeChoiceDialog = null;
            }
            if (cap.activeViewerDialog != null) {
                cap.activeViewerDialog.dismissSafely();
                cap.activeViewerDialog = null;
            }
        }
        mCaptures.clear();
        StudioLoadingOverlay.hideGlobal(mActivity, StudioLoadingOverlay.REASON_CODE_PREVIEW);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Universal Binary Magic Header, File Extension & Code Heuristics (Unit-Testable)              */
    /* -------------------------------------------------------------------------------------------- */

    /** Detects Images, PDF, Audio, Video, Archives, and SQLite directly from leading raw/PTY bytes. */
    @Nullable
    public static StudioCodePreviewDialog.CodeType detectBinaryMagic(@NonNull byte[] data, int offset, int length) {
        if (length < 4) return null;
        int start = offset;
        int end = offset + length;
        int skipped = 0;
        while (start < end && skipped < 4 && (data[start] == '\r' || data[start] == '\n')) {
            start++;
            skipped++;
        }
        int rem = end - start;
        if (rem < 4) return null;

        int b0 = data[start] & 0xFF;
        int b1 = data[start + 1] & 0xFF;
        int b2 = data[start + 2] & 0xFF;
        int b3 = data[start + 3] & 0xFF;

        // PNG: 89 50 4E 47 0D 0A 1A 0A (raw) OR 89 50 4E 47 0D 0D 0A (PTY ONLCR)
        if (rem >= 7 && b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47
            && (data[start + 4] & 0xFF) == 0x0D
            && ((data[start + 5] & 0xFF) == 0x0A
                || ((data[start + 5] & 0xFF) == 0x0D && (data[start + 6] & 0xFF) == 0x0A))) {
            return StudioCodePreviewDialog.CodeType.PNG;
        }
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) {
            return StudioCodePreviewDialog.CodeType.JPEG;
        }
        // GIF: GIF87a or GIF89a
        if (rem >= 6 && b0 == 'G' && b1 == 'I' && b2 == 'F' && b3 == '8'
            && (data[start + 4] == '7' || data[start + 4] == '9') && data[start + 5] == 'a') {
            return StudioCodePreviewDialog.CodeType.GIF;
        }
        // PDF: %PDF-
        if (rem >= 5 && b0 == '%' && b1 == 'P' && b2 == 'D' && b3 == 'F' && data[start + 4] == '-') {
            return StudioCodePreviewDialog.CodeType.PDF;
        }
        // RIFF container: WEBP, WAV, AVI
        if (rem >= 12 && b0 == 'R' && b1 == 'I' && b2 == 'F' && b3 == 'F') {
            if (data[start + 8] == 'W' && data[start + 9] == 'E'
                && data[start + 10] == 'B' && data[start + 11] == 'P') {
                return StudioCodePreviewDialog.CodeType.WEBP;
            }
            if (data[start + 8] == 'W' && data[start + 9] == 'A'
                && data[start + 10] == 'V' && data[start + 11] == 'E') {
                return StudioCodePreviewDialog.CodeType.WAV;
            }
            if (data[start + 8] == 'A' && data[start + 9] == 'V'
                && data[start + 10] == 'I' && data[start + 11] == ' ') {
                return StudioCodePreviewDialog.CodeType.MKV;
            }
        }
        // BMP: BM + plausible header
        if (rem >= 54 && b0 == 'B' && b1 == 'M'
            && data[start + 6] == 0 && data[start + 7] == 0
            && data[start + 8] == 0 && data[start + 9] == 0) {
            return StudioCodePreviewDialog.CodeType.BMP;
        }
        // ICO: 00 00 01 00
        if (rem >= 6 && b0 == 0x00 && b1 == 0x00 && b2 == 0x01 && b3 == 0x00 && (data[start + 4] & 0xFF) > 0) {
            return StudioCodePreviewDialog.CodeType.ICO;
        }
        // MP3: ID3 tag or MPEG sync frame FF FB / FF F3 / FF F2
        if ((b0 == 'I' && b1 == 'D' && b2 == '3')
            || (b0 == 0xFF && (b1 == 0xFB || b1 == 0xF3 || b1 == 0xF2))) {
            return StudioCodePreviewDialog.CodeType.MP3;
        }
        // OGG / OPUS: OggS
        if (b0 == 'O' && b1 == 'g' && b2 == 'g' && b3 == 'S') {
            return StudioCodePreviewDialog.CodeType.OGG;
        }
        // FLAC: fLaC
        if (b0 == 'f' && b1 == 'L' && b2 == 'a' && b3 == 'C') {
            return StudioCodePreviewDialog.CodeType.FLAC;
        }
        // ISO BMFF (ftyp at offset 4): MP4, M4A, MOV, HEIC, AVIF, 3GP
        if (rem >= 12 && data[start + 4] == 'f' && data[start + 5] == 't'
            && data[start + 6] == 'y' && data[start + 7] == 'p') {
            String brand = new String(data, start + 8, 4, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
            if (brand.startsWith("heic") || brand.startsWith("heix") || brand.startsWith("mif1")
                || brand.startsWith("avif")) {
                return StudioCodePreviewDialog.CodeType.HEIF;
            }
            if (brand.startsWith("m4a")) {
                return StudioCodePreviewDialog.CodeType.M4A;
            }
            return StudioCodePreviewDialog.CodeType.MP4;
        }
        // Matroska / WebM EBML: 1A 45 DF A3
        if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) {
            String probe = new String(data, start, Math.min(rem, 64), StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
            return probe.contains("webm")
                ? StudioCodePreviewDialog.CodeType.WEBM
                : StudioCodePreviewDialog.CodeType.MKV;
        }
        // SQLite 3: "SQLite format 3\0"
        if (rem >= 16 && b0 == 'S' && b1 == 'Q' && b2 == 'L' && b3 == 'i'
            && data[start + 4] == 't' && data[start + 5] == 'e') {
            return StudioCodePreviewDialog.CodeType.SQLITE;
        }
        // ZIP / JAR / APK: PK\x03\x04
        if (b0 == 'P' && b1 == 'K' && b2 == 0x03 && b3 == 0x04) {
            return StudioCodePreviewDialog.CodeType.ARCHIVE;
        }
        // GZIP: 1F 8B 08
        if (b0 == 0x1F && b1 == 0x8B && b2 == 0x08) {
            return StudioCodePreviewDialog.CodeType.ARCHIVE;
        }
        return null;
    }

    private static boolean hasNonWhitespaceBytes(@NonNull byte[] data, int offset, int length) {
        int end = Math.min(data.length, offset + length);
        for (int i = offset; i < end; i++) {
            byte b = data[i];
            if (b != '\r' && b != '\n' && b != ' ' && b != '\t') return true;
        }
        return false;
    }

    /** Reverses Linux PTY ONLCR (0x0A -> 0x0D 0x0A) for binary streams captured without a local file. */
    @NonNull
    static byte[] unmanglePtyOnlcr(@NonNull byte[] ptyBytes) {
        int start = 0;
        while (start < ptyBytes.length && start < 4 && (ptyBytes[start] == '\r' || ptyBytes[start] == '\n')) {
            start++;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(ptyBytes.length);
        for (int i = start; i < ptyBytes.length; i++) {
            if (ptyBytes[i] == 0x0D && i + 1 < ptyBytes.length && ptyBytes[i + 1] == 0x0A) {
                continue;
            }
            out.write(ptyBytes[i]);
        }
        return out.toByteArray();
    }

    @Nullable
    public static StudioCodePreviewDialog.CodeType detectByExtension(@Nullable String fileName) {
        if (fileName == null) return null;
        String lower = fileName.toLowerCase(Locale.ROOT);
        // Images
        if (lower.endsWith(".png")) return StudioCodePreviewDialog.CodeType.PNG;
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return StudioCodePreviewDialog.CodeType.JPEG;
        if (lower.endsWith(".gif")) return StudioCodePreviewDialog.CodeType.GIF;
        if (lower.endsWith(".webp")) return StudioCodePreviewDialog.CodeType.WEBP;
        if (lower.endsWith(".bmp")) return StudioCodePreviewDialog.CodeType.BMP;
        if (lower.endsWith(".ico")) return StudioCodePreviewDialog.CodeType.ICO;
        if (lower.endsWith(".heic") || lower.endsWith(".heif") || lower.endsWith(".avif")
            || lower.endsWith(".tif") || lower.endsWith(".tiff")) return StudioCodePreviewDialog.CodeType.HEIF;
        // Audio
        if (lower.endsWith(".mp3")) return StudioCodePreviewDialog.CodeType.MP3;
        if (lower.endsWith(".wav")) return StudioCodePreviewDialog.CodeType.WAV;
        if (lower.endsWith(".ogg") || lower.endsWith(".opus")) return StudioCodePreviewDialog.CodeType.OGG;
        if (lower.endsWith(".flac")) return StudioCodePreviewDialog.CodeType.FLAC;
        if (lower.endsWith(".m4a") || lower.endsWith(".aac")) return StudioCodePreviewDialog.CodeType.M4A;
        // Video
        if (lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".3gp")) return StudioCodePreviewDialog.CodeType.MP4;
        if (lower.endsWith(".webm")) return StudioCodePreviewDialog.CodeType.WEBM;
        if (lower.endsWith(".mkv") || lower.endsWith(".avi")) return StudioCodePreviewDialog.CodeType.MKV;
        // Documents, Data, Archives, SQLite
        if (lower.endsWith(".pdf")) return StudioCodePreviewDialog.CodeType.PDF;
        if (lower.endsWith(".sqlite") || lower.endsWith(".sqlite3") || lower.endsWith(".db")) return StudioCodePreviewDialog.CodeType.SQLITE;
        if (lower.endsWith(".zip") || lower.endsWith(".jar") || lower.endsWith(".apk")
            || lower.endsWith(".tar") || lower.endsWith(".gz") || lower.endsWith(".tgz")) return StudioCodePreviewDialog.CodeType.ARCHIVE;
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return StudioCodePreviewDialog.CodeType.HTML;
        if (lower.endsWith(".svg")) return StudioCodePreviewDialog.CodeType.SVG;
        if (lower.endsWith(".css") || lower.endsWith(".scss")) return StudioCodePreviewDialog.CodeType.CSS;
        if (lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".cjs")
            || lower.endsWith(".jsx") || lower.endsWith(".ts") || lower.endsWith(".tsx")) {
            return StudioCodePreviewDialog.CodeType.JAVASCRIPT;
        }
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) return StudioCodePreviewDialog.CodeType.MARKDOWN;
        if (lower.endsWith(".json")) return StudioCodePreviewDialog.CodeType.JSON;
        if (lower.endsWith(".csv") || lower.endsWith(".tsv")) return StudioCodePreviewDialog.CodeType.CSV;
        if (lower.endsWith(".xml") || lower.endsWith(".plist")) return StudioCodePreviewDialog.CodeType.XML;
        if (lower.endsWith(".yaml") || lower.endsWith(".yml") || lower.endsWith(".toml")
            || lower.endsWith(".ini")) return StudioCodePreviewDialog.CodeType.YAML;
        if (lower.endsWith(".py")) return StudioCodePreviewDialog.CodeType.PYTHON;
        if (lower.endsWith(".sh") || lower.endsWith(".bash") || lower.endsWith(".zsh")) return StudioCodePreviewDialog.CodeType.SHELL;
        if (lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".kts")) return StudioCodePreviewDialog.CodeType.JAVA_KT;
        if (lower.endsWith(".c") || lower.endsWith(".cpp") || lower.endsWith(".cc")
            || lower.endsWith(".h") || lower.endsWith(".hpp") || lower.endsWith(".rs")
            || lower.endsWith(".go")) return StudioCodePreviewDialog.CodeType.C_CPP;
        return null;
    }

    static boolean isDisallowedCommand(@NonNull String cmdLine) {
        String[] parts = cmdLine.trim().split("\\s+");
        if (parts.length == 0) return false;
        int idx = 0;
        if ("command".equals(parts[0]) && parts.length > 1) idx = 1;
        String head = parts[idx];
        int slash = head.lastIndexOf('/');
        if (slash >= 0) head = head.substring(slash + 1);
        return NON_OPEN_COMMANDS.contains(head);
    }

    static boolean isExplicitViewVerb(@Nullable String cmdLine) {
        if (cmdLine == null) return false;
        String[] parts = cmdLine.trim().split("\\s+");
        if (parts.length < 2) return false;
        String head = parts[0];
        int slash = head.lastIndexOf('/');
        if (slash >= 0) head = head.substring(slash + 1);
        return EXPLICIT_VIEW_VERBS.contains(head);
    }

    /** Returns true when raw PTY output contains non-printable control/binary bytes typical of a media/PDF dump. */
    static boolean looksLikeBinaryStream(@NonNull byte[] data, int offset, int length) {
        int end = Math.min(data.length, offset + Math.min(length, 512));
        int nonText = 0;
        for (int i = offset; i < end; i++) {
            int b = data[i] & 0xFF;
            if (b < 0x09 || (b >= 0x0E && b < 0x1B) || (b >= 0x1C && b < 0x20) || b == 0x7F || b >= 0x80) {
                nonText++;
                if (nonText >= 2) return true;
            }
        }
        return false;
    }

    /** Returns true when output looks like a shell error message so we never mask command failures with a viewer dialog. */
    static boolean looksLikeShellErrorOutput(@NonNull byte[] data, int offset, int length) {
        String sample = stripAnsi(new String(data, offset, Math.min(length, 256), StandardCharsets.UTF_8))
            .trim().toLowerCase(Locale.ROOT);
        return sample.contains("command not found")
            || sample.contains("no such file")
            || sample.contains("permission denied")
            || sample.contains("cannot open")
            || sample.contains("is a directory")
            || sample.startsWith("bash:")
            || sample.startsWith("sh:")
            || sample.startsWith("ash:")
            || sample.startsWith("zsh:")
            || sample.startsWith("cat:")
            || sample.startsWith("bat:");
    }

    @Nullable
    static File resolveOpenedLocalFile(@NonNull String cmdLine, @NonNull String cwd) {
        return resolveOpenedLocalFile(cmdLine, cwd, null);
    }

    @Nullable
    static File resolveOpenedLocalFile(@NonNull String cmdLine, @NonNull String cwd, @Nullable String activeDistro) {
        if (cmdLine.contains("|") || cmdLine.contains(">")) return null;
        String[] parts = cmdLine.trim().split("\\s+");
        if (parts.length < 2) return null;
        int idx = 0;
        if ("command".equals(parts[0]) && parts.length > 2) idx = 1;
        String head = parts[idx];
        int slash = head.lastIndexOf('/');
        if (slash >= 0) head = head.substring(slash + 1);
        if (!FILE_OPEN_COMMANDS.contains(head)) return null;

        File rootfs = null;
        if (activeDistro != null && !activeDistro.isEmpty() && !"native".equalsIgnoreCase(activeDistro)) {
            rootfs = StudioEnvironmentBridge.findDistroRootfs(activeDistro.toLowerCase(Locale.ROOT));
        }

        for (int i = idx + 1; i < parts.length; i++) {
            String arg = parts[i];
            if (arg.startsWith("-")) continue;
            arg = arg.replace("\"", "").replace("'", "");
            if (arg.startsWith("~/")) {
                if (rootfs != null) {
                    File inDistroRoot = new File(rootfs, "root/" + arg.substring(2));
                    if (inDistroRoot.isFile()) return inDistroRoot;
                }
                arg = TermuxConstants.TERMUX_HOME_DIR_PATH + arg.substring(1);
            }
            File f = arg.startsWith("/") ? new File(arg) : new File(cwd, arg);
            if (f.isFile()) return f;
            if (rootfs != null) {
                File distroFile = arg.startsWith("/")
                    ? new File(rootfs, arg.substring(1))
                    : new File(rootfs, "root/" + arg);
                if (distroFile.isFile()) return distroFile;
            }
        }
        return null;
    }

    @Nullable
    public static StudioCodePreviewDialog.CodeType detectStreamingStart(@Nullable String cleanText) {
        if (cleanText == null) return null;
        String trimmed = cleanText.trim();
        if (trimmed.isEmpty()) return null;
        String lower = trimmed.toLowerCase(Locale.ROOT);

        if (lower.startsWith("<!doctype html") || lower.startsWith("<html")
            || lower.contains("<!doctype html") || lower.contains("<html")) {
            return StudioCodePreviewDialog.CodeType.HTML;
        }
        if (lower.startsWith("<svg") && lower.contains(">")) {
            return StudioCodePreviewDialog.CodeType.SVG;
        }
        if (lower.startsWith("<?xml")) {
            return lower.contains("<svg")
                ? StudioCodePreviewDialog.CodeType.SVG
                : StudioCodePreviewDialog.CodeType.XML;
        }
        if ((lower.startsWith("<div") || lower.startsWith("<section") || lower.startsWith("<main")
            || lower.startsWith("<header") || lower.startsWith("<article") || lower.startsWith("<table")
            || lower.startsWith("<canvas") || lower.startsWith("<style"))
            && (lower.contains("</div") || lower.contains("</section") || lower.contains("</canvas")
                || lower.contains("</table") || lower.contains("</style") || lower.contains("<h1")
                || lower.contains("<p>"))) {
            return StudioCodePreviewDialog.CodeType.HTML;
        }
        return null;
    }

    static boolean couldStartRenderableCode(@Nullable String cleanText) {
        if (cleanText == null) return false;
        String trimmed = cleanText.trim();
        if (trimmed.isEmpty()) return false;
        char c = trimmed.charAt(0);
        if (c == '<' || c == '{' || c == '[') return true;
        return trimmed.startsWith("# ") || trimmed.startsWith("## ");
    }

    @Nullable
    public static StudioCodePreviewDialog.CodeType detectCompleteDocument(@Nullable String cleanText) {
        if (cleanText == null) return null;
        String trimmed = cleanText.trim();
        if (trimmed.length() < 12) return null;

        StudioCodePreviewDialog.CodeType streamType = detectStreamingStart(trimmed);
        if (streamType != null) return streamType;

        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
            || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            if (trimmed.length() >= 20) {
                try {
                    if (trimmed.startsWith("{")) {
                        JSONObject obj = new JSONObject(trimmed);
                        if (obj.length() > 0) return StudioCodePreviewDialog.CodeType.JSON;
                    } else {
                        JSONArray arr = new JSONArray(trimmed);
                        if (arr.length() > 0) return StudioCodePreviewDialog.CodeType.JSON;
                    }
                } catch (Throwable ignored) {}
            }
        }

        if (trimmed.startsWith("<") && trimmed.endsWith(">") && trimmed.contains("</")) {
            if (trimmed.toLowerCase(Locale.ROOT).contains("<svg")) {
                return StudioCodePreviewDialog.CodeType.SVG;
            }
            return StudioCodePreviewDialog.CodeType.XML;
        }

        if ((trimmed.startsWith("# ") || trimmed.startsWith("## "))
            && countLines(trimmed) >= 3
            && (trimmed.contains("\n## ") || trimmed.contains("\n- ") || trimmed.contains("\n* ")
                || trimmed.contains("```") || trimmed.contains("**") || trimmed.contains("\n|"))) {
            return StudioCodePreviewDialog.CodeType.MARKDOWN;
        }

        return null;
    }

    private static boolean isDocumentComplete(@NonNull StudioCodePreviewDialog.CodeType type,
                                              @NonNull ByteArrayOutputStream buffer) {
        if (type.isBinary) return false;
        String s = new String(buffer.toByteArray(), StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
        if (type == StudioCodePreviewDialog.CodeType.HTML) return s.contains("</html>");
        if (type == StudioCodePreviewDialog.CodeType.SVG) return s.contains("</svg>");
        return false;
    }

    @NonNull
    static String extractCleanDocument(@Nullable StudioCodePreviewDialog.CodeType type, @NonNull String text) {
        String trimmed = text.replace("\r\n", "\n").replace("\r", "\n").trim();
        if (type == StudioCodePreviewDialog.CodeType.HTML) {
            String lower = trimmed.toLowerCase(Locale.ROOT);
            int start = lower.indexOf("<!doctype html");
            if (start < 0) start = lower.indexOf("<html");
            int end = lower.lastIndexOf("</html>");
            if (start >= 0 && end > start) return trimmed.substring(start, end + "</html>".length());
            if (start >= 0) return trimmed.substring(start);
        } else if (type == StudioCodePreviewDialog.CodeType.SVG) {
            String lower = trimmed.toLowerCase(Locale.ROOT);
            int start = lower.indexOf("<svg");
            int end = lower.lastIndexOf("</svg>");
            if (start >= 0 && end > start) return trimmed.substring(start, end + "</svg>".length());
        }
        return trimmed;
    }

    private static void writeCapped(@NonNull ByteArrayOutputStream out, byte[] data, int offset, int len, int maxBytes) {
        int remaining = maxBytes - out.size();
        if (remaining > 0 && len > 0) {
            out.write(data, offset, Math.min(len, remaining));
        }
    }

    @NonNull
    static String stripAnsi(@NonNull String input) {
        return ANSI_STRIP.matcher(input).replaceAll("");
    }

    private static int findOscEnd(byte[] data, int offset, int length, byte[] pat1, byte[] pat2) {
        int idx1 = indexOfBytes(data, offset, length, pat1);
        if (idx1 >= 0) return idx1 + pat1.length;
        int idx2 = indexOfBytes(data, offset, length, pat2);
        if (idx2 >= 0) return idx2 + pat2.length;
        return -1;
    }

    private static int indexOfBytes(byte[] data, int offset, int length, byte[] pattern) {
        int max = length - pattern.length;
        for (int i = offset; i <= max; i++) {
            boolean match = true;
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    match = false;
                    break;
                }
            }
            if (match) return i;
        }
        return -1;
    }

    private static int countLines(String s) {
        int n = 1;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') n++;
        }
        return n;
    }
}
