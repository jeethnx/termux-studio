package com.termux.app.custom;

import android.app.Activity;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import java.io.File;
import java.io.FileInputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Live monitor for **Native Secret Safe**:
 * <ul>
 *   <li>Watches {@code ~/.ssh} and terminal output for newly generated or regenerated keys, prompting
 *       the user to name new keys and automatically updating existing ones with a Toast.</li>
 *   <li>Detects terminal password prompts ({@code password:}, {@code passphrase}, {@code [sudo] password},
 *       {@code user@host's password:}, {@code passwd}, etc.).</li>
 *   <li>Automatically pastes matching saved passwords into the active terminal with a confirmation Toast
 *       (protected against retry loops).</li>
 *   <li>Captures finalized manual password input in volatile memory, verifies success, auto-updates
 *       existing saved passwords (with Toast), or prompts to name &amp; save new passwords.</li>
 * </ul>
 */
public final class NativeSecretSafeMonitor implements TerminalSession.InputObserver {

    private static final String LOG_TAG = "NativeSecretSafeMonitor";

    private static final Pattern PROMPT_SSH_USER_HOST = Pattern.compile("([A-Za-z0-9._-]+@[A-Za-z0-9._:-]+)'s\\s+password\\s*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROMPT_KEY_PASSPHRASE = Pattern.compile("Enter passphrase for key\\s+['\"]?([^'\"]+)['\"]?\\s*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROMPT_SUDO = Pattern.compile("\\[sudo\\]\\s+password\\s+for\\s+([A-Za-z0-9._-]+)\\s*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROMPT_GENERIC_PASSWORD = Pattern.compile("(?:^|\\s)(?:new\\s+|current\\s+|enter\\s+|retype\\s+new\\s+|unix\\s+)?(?:password|passphrase|pin)\\s*(?:for\\s+([^:]+))?\\s*:\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern KEY_SAVED_LINE = Pattern.compile("Your identification has been saved in\\s+(\\S+)", Pattern.CASE_INSENSITIVE);

    private static final String[] REJECT_MARKERS = new String[] {
        "permission denied", "sorry, try again", "authentication failed",
        "incorrect password", "bad decrypt", "invalid password",
        "wrong password", "su: authentication failure", "load key"
    };

    private static volatile NativeSecretSafeMonitor sInstance;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private WeakReference<Activity> mActivityRef = new WeakReference<>(null);
    @Nullable private FileObserver mSshObserver;

    // Known ~/.ssh key fingerprints so already-existing files do not spam prompts on startup
    private final Map<String, String> mKnownKeyFingerprints = new HashMap<>();
    private final Set<String> mPromptedFingerprints = new HashSet<>();

    // Transient password prompt & capture state (cleared immediately after Enter/cancel)
    private final Object mInputLock = new Object();
    @Nullable private String mActivePromptContext = null;
    @Nullable private String mActivePromptLabel = null;
    @Nullable private String mActivePromptSessionHandle = null;
    private final StringBuilder mPasswordBuffer = new StringBuilder();
    private volatile boolean mSuppressOwnAutoPaste = false;
    private final Map<String, Long> mLastAutoPasteMs = new HashMap<>();

    private NativeSecretSafeMonitor() {}

    @NonNull
    public static NativeSecretSafeMonitor getInstance() {
        if (sInstance == null) {
            synchronized (NativeSecretSafeMonitor.class) {
                if (sInstance == null) sInstance = new NativeSecretSafeMonitor();
            }
        }
        return sInstance;
    }

    public void attach(@NonNull Activity activity) {
        mActivityRef = new WeakReference<>(activity);
        TerminalSession.setInputObserver(this);
        seedExistingSshKeys();
        startSshFileObserver();
    }

    public void detach(@NonNull Activity activity) {
        if (mActivityRef.get() == activity) {
            mActivityRef.clear();
        }
        stopSshFileObserver();
    }

    private void seedExistingSshKeys() {
        try {
            File sshDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".ssh");
            File[] files = sshDir.isDirectory() ? sshDir.listFiles() : null;
            if (files == null) return;
            for (File f : files) {
                if (isCandidatePrivateKey(f)) {
                    String content = readSmallTextFile(f);
                    if (content != null && looksLikePrivateKey(content)) {
                        mKnownKeyFingerprints.put(f.getAbsolutePath(), NativeSecretSafeStore.sha256Short(content));
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private void startSshFileObserver() {
        stopSshFileObserver();
        try {
            File sshDir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".ssh");
            if (!sshDir.exists()) return;
            mSshObserver = new FileObserver(sshDir.getAbsolutePath(), FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
                @Override
                public void onEvent(int event, @Nullable String path) {
                    if (path == null || path.endsWith(".pub")) return;
                    File f = new File(sshDir, path);
                    mMainHandler.postDelayed(() -> inspectPotentialGeneratedKey(f), 350L);
                }
            };
            mSshObserver.startWatching();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed starting ~/.ssh observer: " + t.getMessage());
        }
    }

    private void stopSshFileObserver() {
        if (mSshObserver != null) {
            try { mSshObserver.stopWatching(); } catch (Throwable ignored) {}
            mSshObserver = null;
        }
    }

    /** Called whenever terminal screen output updates on the active session. */
    public void onTerminalOutput(@NonNull TerminalSession session) {
        Activity activity = mActivityRef.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.getScreen() == null) return;

        String tail = extractTailLines(emu, 6);
        if (tail.isEmpty()) return;

        // 1. Detect completed key generation lines (e.g. ssh-keygen)
        Matcher km = KEY_SAVED_LINE.matcher(tail);
        if (km.find()) {
            String keyPath = km.group(1);
            if (keyPath != null) {
                if (keyPath.startsWith("~/")) {
                    keyPath = TermuxConstants.TERMUX_HOME_DIR_PATH + keyPath.substring(1);
                }
                final File keyFile = new File(keyPath);
                mMainHandler.postDelayed(() -> inspectPotentialGeneratedKey(keyFile), 350L);
            }
        }

        // 2. Detect active password prompt on the last non-empty line
        String lastLine = getLastNonEmptyLine(tail);
        PromptMatch prompt = matchPasswordPrompt(lastLine);
        if (prompt == null) {
            // If prompt disappeared and we were not mid-typing, clear active prompt
            return;
        }

        synchronized (mInputLock) {
            boolean isNewPrompt = !prompt.contextKey.equals(mActivePromptContext)
                || !session.mHandle.equals(mActivePromptSessionHandle);
            mActivePromptContext = prompt.contextKey;
            mActivePromptLabel = prompt.defaultLabel;
            mActivePromptSessionHandle = session.mHandle;
            if (isNewPrompt) {
                mPasswordBuffer.setLength(0);
            }
        }

        // 3. Auto-paste saved password if available and not in cooldown (skip "new password" prompts!)
        String lowerLine = lastLine.toLowerCase(Locale.ROOT);
        boolean isChangingPassword = lowerLine.contains("new password") || lowerLine.contains("retype");
        if (!isChangingPassword) {
            tryAutoPastePassword(activity, session, prompt.contextKey);
        }
    }

    private volatile boolean mAuthPromptInFlight = false;

    private void tryAutoPastePassword(@NonNull Activity activity,
                                      @NonNull TerminalSession session,
                                      @NonNull String promptContext) {
        if (mAuthPromptInFlight) return;
        long now = System.currentTimeMillis();
        Long last = mLastAutoPasteMs.get(promptContext);
        if (last != null && (now - last) < 12_000L) return;

        NativeSecretSafeStore.SafeEntry saved = NativeSecretSafeStore.findPasswordForPrompt(activity, promptContext);
        if (saved == null || saved.secretValue.isEmpty()) return;

        mLastAutoPasteMs.put(promptContext, now);

        Runnable doPaste = () -> {
            synchronized (mInputLock) {
                mActivePromptContext = null;
                mPasswordBuffer.setLength(0);
            }
            mSuppressOwnAutoPaste = true;
            try {
                byte[] payload = (saved.secretValue + "\r").getBytes(StandardCharsets.UTF_8);
                session.write(payload, 0, payload.length);
            } finally {
                mSuppressOwnAutoPaste = false;
            }
            activity.runOnUiThread(() -> Toast.makeText(
                activity,
                NativeSecretSafeStore.isAuthLockRequired(activity)
                    ? "Authenticated \u00b7 Auto-pasted saved password for '" + saved.name + "'"
                    : "Auto-pasted saved password for '" + saved.name + "'",
                Toast.LENGTH_SHORT
            ).show());
        };

        if (NativeSecretSafeStore.isAuthLockRequired(activity)) {
            mAuthPromptInFlight = true;
            NativeSecretSafeDialog.authenticateForSafe(
                activity,
                "Auto-Fill Saved Credential",
                "Authenticate with Biometrics or Safe PIN to paste '" + saved.name + "'",
                () -> {
                    mAuthPromptInFlight = false;
                    doPaste.run();
                },
                () -> mAuthPromptInFlight = false
            );
        } else {
            doPaste.run();
        }
    }

    @Override
    public void onSessionInput(TerminalSession session, byte[] data, int offset, int count) {
        if (mSuppressOwnAutoPaste || data == null || count <= 0) return;

        String finalizedPassword = null;
        String finalizedContext = null;
        String finalizedLabel = null;

        synchronized (mInputLock) {
            if (mActivePromptContext == null || !session.mHandle.equals(mActivePromptSessionHandle)) {
                return;
            }
            for (int i = offset; i < offset + count; i++) {
                int b = data[i] & 0xFF;
                if (b == '\r' || b == '\n') {
                    if (mPasswordBuffer.length() > 0) {
                        finalizedPassword = mPasswordBuffer.toString();
                        finalizedContext = mActivePromptContext;
                        finalizedLabel = mActivePromptLabel;
                    }
                    mPasswordBuffer.setLength(0);
                    mActivePromptContext = null;
                    break;
                } else if (b == 0x03 || b == 0x1B) { // Ctrl+C / ESC -> abort
                    mPasswordBuffer.setLength(0);
                    mActivePromptContext = null;
                    break;
                } else if (b == 0x15) { // Ctrl+U -> clear line
                    mPasswordBuffer.setLength(0);
                } else if (b == 0x7F || b == 0x08) { // Backspace
                    if (mPasswordBuffer.length() > 0) {
                        mPasswordBuffer.deleteCharAt(mPasswordBuffer.length() - 1);
                    }
                } else if (b >= 0x20 && b < 0x7F && mPasswordBuffer.length() < 256) {
                    mPasswordBuffer.append((char) b);
                }
            }
        }

        if (finalizedPassword != null && finalizedContext != null) {
            final String pwd = finalizedPassword;
            final String ctx = finalizedContext;
            final String lbl = finalizedLabel != null ? finalizedLabel : ctx;
            // Wait ~950ms to confirm the password input finalized cleanly (not rejected)
            mMainHandler.postDelayed(() -> verifyAndSaveFinalizedPassword(session, ctx, lbl, pwd), 950L);
        }
    }

    private void verifyAndSaveFinalizedPassword(@NonNull TerminalSession session,
                                                @NonNull String contextKey,
                                                @NonNull String defaultLabel,
                                                @NonNull String passwordValue) {
        Activity activity = mActivityRef.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        TerminalEmulator emu = session.getEmulator();
        if (emu != null && emu.getScreen() != null) {
            String recent = extractTailLines(emu, 4).toLowerCase(Locale.ROOT);
            for (String bad : REJECT_MARKERS) {
                if (recent.contains(bad)) {
                    return; // Password was rejected — do not save bad password
                }
            }
        }

        String fp = NativeSecretSafeStore.sha256Short(passwordValue);
        NativeSecretSafeStore.SafeEntry existing = NativeSecretSafeStore.findByContext(
            activity, NativeSecretSafeStore.EntryType.PASSWORD, contextKey);

        if (existing != null) {
            if (!passwordValue.equals(existing.secretValue)) {
                NativeSecretSafeStore.SafeEntry updated = new NativeSecretSafeStore.SafeEntry(
                    existing.id, NativeSecretSafeStore.EntryType.PASSWORD, existing.name,
                    passwordValue, contextKey, fp, System.currentTimeMillis());
                NativeSecretSafeStore.upsertEntry(activity, updated);
                Toast.makeText(activity,
                    "Updated password for '" + existing.name + "' in Native Secret Safe",
                    Toast.LENGTH_LONG).show();
            }
            return;
        }

        // Brand-new password: ask the user to name it & save
        NativeSecretSafeDialog.promptNameAndSave(
            activity, NativeSecretSafeStore.EntryType.PASSWORD, defaultLabel, contextKey, passwordValue, fp);
    }

    private void inspectPotentialGeneratedKey(@NonNull File keyFile) {
        Activity activity = mActivityRef.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (!isCandidatePrivateKey(keyFile)) return;

        String content = readSmallTextFile(keyFile);
        if (content == null || !looksLikePrivateKey(content)) return;

        String absPath = keyFile.getAbsolutePath();
        String fp = NativeSecretSafeStore.sha256Short(content);
        String previousFp = mKnownKeyFingerprints.get(absPath);
        if (fp.equals(previousFp)) return;

        mKnownKeyFingerprints.put(absPath, fp);
        if (!mPromptedFingerprints.add(absPath + ":" + fp)) return;

        NativeSecretSafeStore.SafeEntry existing = NativeSecretSafeStore.findByContext(
            activity, NativeSecretSafeStore.EntryType.KEY, absPath);
        if (existing != null) {
            NativeSecretSafeStore.SafeEntry updated = new NativeSecretSafeStore.SafeEntry(
                existing.id, NativeSecretSafeStore.EntryType.KEY, existing.name,
                content, absPath, fp, System.currentTimeMillis());
            NativeSecretSafeStore.upsertEntry(activity, updated);
            Toast.makeText(activity,
                "Key '" + existing.name + "' updated in Native Secret Safe",
                Toast.LENGTH_LONG).show();
            return;
        }

        String defaultName = "SSH Key (" + keyFile.getName() + ")";
        NativeSecretSafeDialog.promptNameAndSave(
            activity, NativeSecretSafeStore.EntryType.KEY, defaultName, absPath, content, fp);
    }

    private static boolean isCandidatePrivateKey(@NonNull File f) {
        if (!f.isFile() || f.length() < 100 || f.length() > 32_768) return false;
        String name = f.getName();
        return !name.endsWith(".pub") && !name.equals("known_hosts") && !name.equals("config")
            && !name.equals("authorized_keys") && !name.endsWith(".old");
    }

    private static boolean looksLikePrivateKey(@NonNull String content) {
        return content.contains("BEGIN OPENSSH PRIVATE KEY")
            || content.contains("BEGIN RSA PRIVATE KEY")
            || content.contains("BEGIN EC PRIVATE KEY")
            || content.contains("BEGIN PRIVATE KEY")
            || content.contains("BEGIN PGP PRIVATE KEY BLOCK");
    }

    @Nullable
    private static String readSmallTextFile(@NonNull File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 32_768)];
            int n = fis.read(buf);
            if (n <= 0) return null;
            return new String(buf, 0, n, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class PromptMatch {
        final String contextKey;
        final String defaultLabel;

        PromptMatch(String contextKey, String defaultLabel) {
            this.contextKey = contextKey;
            this.defaultLabel = defaultLabel;
        }
    }

    @Nullable
    private static PromptMatch matchPasswordPrompt(@NonNull String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.length() > 160) return null;

        Matcher m = PROMPT_SSH_USER_HOST.matcher(trimmed);
        if (m.find()) {
            String target = m.group(1);
            return new PromptMatch("ssh:" + target, target);
        }
        m = PROMPT_KEY_PASSPHRASE.matcher(trimmed);
        if (m.find()) {
            String path = m.group(1);
            String shortName = new File(path).getName();
            return new PromptMatch("passphrase:" + shortName, "Passphrase (" + shortName + ")");
        }
        m = PROMPT_SUDO.matcher(trimmed);
        if (m.find()) {
            String user = m.group(1);
            return new PromptMatch("sudo:" + user, "sudo (" + user + ")");
        }
        m = PROMPT_GENERIC_PASSWORD.matcher(trimmed);
        if (m.find()) {
            String target = m.group(1);
            if (target != null && !target.trim().isEmpty()) {
                String clean = target.trim();
                return new PromptMatch("pwd:" + clean, clean);
            }
            return new PromptMatch("pwd:terminal", "Terminal Password");
        }
        return null;
    }

    @NonNull
    private static String extractTailLines(@NonNull TerminalEmulator emu, int maxLines) {
        try {
            int row = emu.getCursorRow();
            int start = Math.max(0, row - maxLines + 1);
            StringBuilder sb = new StringBuilder();
            for (int r = start; r <= row; r++) {
                String line = emu.getScreen().getSelectedText(0, r, emu.mColumns - 1, r);
                if (line != null) sb.append(line.trim()).append('\n');
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    @NonNull
    private static String getLastNonEmptyLine(@NonNull String text) {
        String[] lines = text.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            if (!lines[i].trim().isEmpty()) return lines[i].trim();
        }
        return "";
    }
}
