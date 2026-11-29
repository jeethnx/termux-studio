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
 * Live terminal monitor for **Termux Studio Secret Vault**:
 * <ul>
 *   <li>Watches {@code ~/.ssh} and terminal output for newly issued encryption keys ({@code ssh-keygen},
 *       PEM blocks, {@code age-keygen}) and API keys ({@code sk-...}, {@code ghp_...}, {@code hf_...},
 *       {@code AIza...}, {@code AKIA...}), prompting to save them into the Vault.</li>
 *   <li>Detects terminal password, PIN, passphrase, and API key prompts and opens the improved
 *       Vault Auto-Fill popup (auto-fill matched secret, pick from Vault, or type manually — gated
 *       by Biometrics / Master PIN / Custom File PIN when locked).</li>
 *   <li>Detects when an encryption key or API key is needed ({@code Permission denied (publickey)},
 *       missing {@code *_API_KEY}/{@code *_TOKEN}) and offers instant Vault injection.</li>
 *   <li>Captures finalized manual password/PIN/API-key inputs in volatile memory, verifies success,
 *       auto-updates existing secrets, or prompts to name &amp; save new ones.</li>
 * </ul>
 */
public final class NativeSecretSafeMonitor implements TerminalSession.InputObserver {

    private static final String LOG_TAG = "NativeSecretSafeMonitor";

    private static final Pattern PROMPT_SSH_USER_HOST = Pattern.compile("([A-Za-z0-9._-]+@[A-Za-z0-9._:-]+)'s\\s+password\\s*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROMPT_KEY_PASSPHRASE = Pattern.compile("Enter passphrase for key\\s+['\"]?([^'\"]+)['\"]?\\s*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROMPT_SUDO = Pattern.compile("\\[sudo\\]\\s+password\\s+for\\s+([A-Za-z0-9._-]+)\\s*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROMPT_API_KEY = Pattern.compile("(?:enter\\s+|paste\\s+|your\\s+)?([A-Za-z0-9_ -]{0,24}(?:api[_ ]?key|access[_ ]?token|bearer\\s+token|secret\\s+key))\\s*:\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROMPT_PIN = Pattern.compile("(?:^|\\s)(?:enter\\s+|verify\\s+|your\\s+)?pin(?:\\s+code)?(?:\\s+for\\s+([^:]+))?\\s*:\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PROMPT_GENERIC_PASSWORD = Pattern.compile("(?:^|\\s)(?:new\\s+|current\\s+|enter\\s+|retype\\s+new\\s+|unix\\s+)?(?:password|passphrase)\\s*(?:for\\s+([^:]+))?\\s*:\\s*$", Pattern.CASE_INSENSITIVE);

    private static final Pattern KEY_SAVED_LINE = Pattern.compile("Your identification has been saved in\\s+(\\S+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern ISSUED_AGE_KEY = Pattern.compile("(AGE-SECRET-KEY-1[0-9A-Z]{40,})");
    private static final Pattern ISSUED_API_KEY = Pattern.compile("\\b((?:sk-(?:proj-|ant-)?[A-Za-z0-9_-]{20,})|(?:ghp_[A-Za-z0-9]{30,})|(?:github_pat_[A-Za-z0-9_]{30,})|(?:hf_[A-Za-z0-9]{25,})|(?:AIza[0-9A-Za-z_-]{30,})|(?:AKIA[0-9A-Z]{16}))\\b");

    private static final Pattern NEED_SSH_KEY = Pattern.compile("Permission denied \\(publickey|no such identity|Could not open a connection to your authentication agent", Pattern.CASE_INSENSITIVE);
    private static final Pattern SSH_TARGET_IN_OUTPUT = Pattern.compile("([A-Za-z0-9._-]+)@([A-Za-z0-9._-]+)(?::(\\d{1,5}))?");
    private static final Pattern NEED_API_KEY = Pattern.compile("(?:missing|unset|invalid|required|please set)\\s+([A-Z][A-Z0-9_]*(?:API_KEY|TOKEN|SECRET))|([A-Z][A-Z0-9_]*(?:API_KEY|TOKEN))\\s+(?:is not set|not found|required|missing)", Pattern.CASE_INSENSITIVE);

    private static final String[] REJECT_MARKERS = new String[] {
        "permission denied", "sorry, try again", "authentication failed",
        "incorrect password", "bad decrypt", "invalid password",
        "wrong password", "su: authentication failure", "load key",
        "invalid api key", "incorrect pin"
    };

    private static volatile NativeSecretSafeMonitor sInstance;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private WeakReference<Activity> mActivityRef = new WeakReference<>(null);
    @Nullable private FileObserver mSshObserver;

    private final Map<String, String> mKnownKeyFingerprints = new HashMap<>();
    private final Set<String> mPromptedFingerprints = new HashSet<>();

    private final Object mInputLock = new Object();
    @Nullable private String mActivePromptContext = null;
    @Nullable private String mActivePromptLabel = null;
    @NonNull private NativeSecretSafeStore.EntryType mActivePromptType = NativeSecretSafeStore.EntryType.PASSWORD;
    @Nullable private String mActivePromptSessionHandle = null;
    private final StringBuilder mPasswordBuffer = new StringBuilder();
    private volatile boolean mSuppressOwnAutoPaste = false;
    private volatile boolean mPopupInFlight = false;
    private final Map<String, Long> mLastPromptCooldownMs = new HashMap<>();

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

    @Nullable
    public Activity getAttachedActivity() {
        return mActivityRef.get();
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
        // Server module manages its own encrypted credentials & fingerprint lock natively —
        // never intercept or save Server module credentials into the Secret Vault.
        if (RemoteServerManager.isManagedServerSession(session)) return;

        Activity activity = mActivityRef.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.getScreen() == null) return;

        String tail = extractTailLines(emu, 8);
        if (tail.isEmpty()) return;

        // 1. Detect newly issued encryption keys (ssh-keygen file or inline age-keygen)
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

        Matcher ageMatcher = ISSUED_AGE_KEY.matcher(tail);
        if (ageMatcher.find()) {
            String ageSecret = ageMatcher.group(1);
            if (ageSecret != null) {
                String fp = NativeSecretSafeStore.sha256Short(ageSecret);
                if (mPromptedFingerprints.add("age:" + fp)) {
                    NativeSecretSafeDialog.promptNameAndSave(
                        activity, NativeSecretSafeStore.EntryType.KEY,
                        "age Private Key", "age-keygen", ageSecret, fp);
                }
            }
        }

        // 2. Detect newly issued / printed API keys in terminal output
        Matcher apiMatcher = ISSUED_API_KEY.matcher(tail);
        if (apiMatcher.find()) {
            String token = apiMatcher.group(1);
            if (token != null) {
                String fp = NativeSecretSafeStore.sha256Short(token);
                if (mPromptedFingerprints.add("api:" + fp)) {
                    String provider = guessApiProvider(token);
                    NativeSecretSafeDialog.promptNameAndSave(
                        activity, NativeSecretSafeStore.EntryType.API_KEY,
                        provider + " API Key", "api:" + provider.toLowerCase(Locale.ROOT), token, fp);
                }
            }
        }

        // 3. Detect when an encryption key or API key is NEEDED
        detectKeyOrTokenNeeded(activity, session, tail);

        // 4. Detect active password / PIN / passphrase / API key prompt on last non-empty line
        String lastLine = getLastNonEmptyLine(tail);
        PromptMatch prompt = matchSecretPrompt(lastLine);
        if (prompt == null) return;

        synchronized (mInputLock) {
            boolean isNewPrompt = !prompt.contextKey.equals(mActivePromptContext)
                || !session.mHandle.equals(mActivePromptSessionHandle);
            mActivePromptContext = prompt.contextKey;
            mActivePromptLabel = prompt.defaultLabel;
            mActivePromptType = prompt.entryType;
            mActivePromptSessionHandle = session.mHandle;
            if (isNewPrompt) {
                mPasswordBuffer.setLength(0);
            }
        }

        String lowerLine = lastLine.toLowerCase(Locale.ROOT);
        boolean isCreatingNew = lowerLine.contains("new password")
            || lowerLine.contains("retype")
            || lowerLine.contains("confirm");
        if (!isCreatingNew) {
            offerVaultAutoFill(activity, session, prompt);
        }
    }

    private void detectKeyOrTokenNeeded(@NonNull Activity activity,
                                        @NonNull TerminalSession session,
                                        @NonNull String tail) {
        if (mPopupInFlight) return;
        long now = System.currentTimeMillis();

        Matcher apiNeed = NEED_API_KEY.matcher(tail);
        if (apiNeed.find()) {
            String envVar = apiNeed.group(1) != null ? apiNeed.group(1) : apiNeed.group(2);
            if (envVar != null && !envVar.isEmpty()) {
                String coolKey = "need_api:" + envVar;
                Long last = mLastPromptCooldownMs.get(coolKey);
                if (last == null || (now - last) > 25_000L) {
                    if (!NativeSecretSafeStore.listByType(activity, NativeSecretSafeStore.EntryType.API_KEY).isEmpty()) {
                        mLastPromptCooldownMs.put(coolKey, now);
                        mPopupInFlight = true;
                        NativeSecretSafeDialog.promptKeyNeeded(
                            activity,
                            "Terminal requires " + envVar,
                            chosen -> {
                                mPopupInFlight = false;
                                String escaped = chosen.secretValue.replace("'", "'\\''");
                                String exportCmd = "export " + envVar + "='" + escaped + "'\r";
                                writeToSessionSilently(session, exportCmd);
                                Toast.makeText(activity, "Exported '" + chosen.name + "' as " + envVar, Toast.LENGTH_SHORT).show();
                            },
                            () -> mPopupInFlight = false
                        );
                    }
                }
            }
            return;
        }

        if (NEED_SSH_KEY.matcher(tail).find()) {
            String coolKey = "need_ssh_key";
            Long last = mLastPromptCooldownMs.get(coolKey);
            if (last == null || (now - last) > 25_000L) {
                if (!NativeSecretSafeStore.listByType(activity, NativeSecretSafeStore.EntryType.KEY).isEmpty()) {
                    mLastPromptCooldownMs.put(coolKey, now);
                    mPopupInFlight = true;
                    final String detectedServerKey = extractSshServerKeyFromOutput(tail);
                    String subtitle = detectedServerKey != null
                        ? ("Bind a Vault key for " + detectedServerKey)
                        : "SSH authentication requires an encryption key";
                    NativeSecretSafeDialog.promptKeyNeeded(
                        activity,
                        subtitle,
                        chosen -> {
                            mPopupInFlight = false;
                            if (detectedServerKey != null) {
                                NativeSecretSafeStore.saveServerKeyBinding(
                                    activity,
                                    detectedServerKey,
                                    NativeSecretSafeStore.VAULT_KEY_PREFIX + chosen.id
                                );
                            }
                            injectPrivateKeyIntoSshAgent(activity, session, chosen, detectedServerKey);
                        },
                        () -> mPopupInFlight = false
                    );
                }
            }
        }
    }

    @Nullable
    private static String extractSshServerKeyFromOutput(@NonNull String tail) {
        String lastMatch = null;
        Matcher m = SSH_TARGET_IN_OUTPUT.matcher(tail);
        while (m.find()) {
            String u = m.group(1);
            String h = m.group(2);
            String pStr = m.group(3);
            if (u == null || h == null) continue;
            // Skip local Termux/proot prompt hosts like tj@debian, tj@ubuntu, u0_a@localhost
            String hl = h.toLowerCase(Locale.ROOT);
            if (hl.equals("localhost") || hl.equals("debian") || hl.equals("ubuntu")
                || hl.equals("alpine") || hl.equals("termux") || hl.equals("kali")) {
                continue;
            }
            int port = 22;
            if (pStr != null && !pStr.isEmpty()) {
                try {
                    int parsed = Integer.parseInt(pStr);
                    if (parsed >= 1 && parsed <= 65535) port = parsed;
                } catch (NumberFormatException ignored) {}
            }
            lastMatch = NativeSecretSafeStore.buildServerConnectionKey(u, h, port);
        }
        return lastMatch;
    }

    private void injectPrivateKeyIntoSshAgent(@NonNull Activity activity,
                                              @NonNull TerminalSession session,
                                              @NonNull NativeSecretSafeStore.SafeEntry keyEntry,
                                              @Nullable String boundServerKey) {
        try {
            File tmp = StudioBridgeSupport.tmpDir();
            if (!tmp.isDirectory()) return;
            File tmpKey = new File(tmp, ".vault_key_" + UUID.randomUUID().toString().substring(0, 8));
            String content = keyEntry.secretValue.endsWith("\n") ? keyEntry.secretValue : (keyEntry.secretValue + "\n");
            StudioBridgeSupport.writeFile(tmpKey, content.getBytes(StandardCharsets.UTF_8), 0600);
            // Short 60-second TTL (-t 60) prevents permanently leaking this key to unrelated future SSH servers.
            String cmd = "( [ -z \"$SSH_AUTH_SOCK\" ] && eval \"$(ssh-agent -s)\" >/dev/null; ssh-add -t 60 \""
                + tmpKey.getAbsolutePath() + "\" && rm -f \"" + tmpKey.getAbsolutePath() + "\" )\r";
            writeToSessionSilently(session, cmd);
            String toastMsg = boundServerKey != null
                ? ("Bound '" + keyEntry.name + "' to " + boundServerKey + " (loaded 60s)")
                : ("Loaded '" + keyEntry.name + "' into ssh-agent (60s TTL)");
            Toast.makeText(activity, toastMsg, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(activity, "Failed loading key: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void offerVaultAutoFill(@NonNull Activity activity,
                                    @NonNull TerminalSession session,
                                    @NonNull PromptMatch prompt) {
        if (mPopupInFlight) return;
        long now = System.currentTimeMillis();
        Long last = mLastPromptCooldownMs.get(prompt.contextKey);
        if (last != null && (now - last) < 12_000L) return;

        NativeSecretSafeStore.SafeEntry matched =
            NativeSecretSafeStore.findPasswordForPrompt(activity, prompt.contextKey);
        if (matched == null && prompt.entryType == NativeSecretSafeStore.EntryType.API_KEY) {
            java.util.List<NativeSecretSafeStore.SafeEntry> apis =
                NativeSecretSafeStore.listByType(activity, NativeSecretSafeStore.EntryType.API_KEY);
            if (!apis.isEmpty()) matched = apis.get(0);
        }

        // Only pop up if we have a match OR the vault already contains saved credentials to pick from
        boolean hasAnyCredentials = matched != null
            || !NativeSecretSafeStore.listByType(activity, NativeSecretSafeStore.EntryType.PASSWORD).isEmpty()
            || !NativeSecretSafeStore.listByType(activity, NativeSecretSafeStore.EntryType.PIN).isEmpty()
            || !NativeSecretSafeStore.listByType(activity, NativeSecretSafeStore.EntryType.API_KEY).isEmpty();
        if (!hasAnyCredentials) return;

        mLastPromptCooldownMs.put(prompt.contextKey, now);
        mPopupInFlight = true;

        NativeSecretSafeDialog.promptAutoFill(
            activity,
            prompt.defaultLabel,
            matched,
            chosen -> {
                mPopupInFlight = false;
                synchronized (mInputLock) {
                    mActivePromptContext = null;
                    mPasswordBuffer.setLength(0);
                }
                writeToSessionSilently(session, chosen.secretValue + "\r");
                activity.runOnUiThread(() -> Toast.makeText(
                    activity,
                    "Vault filled '" + chosen.name + "'",
                    Toast.LENGTH_SHORT
                ).show());
            },
            () -> mPopupInFlight = false
        );
    }

    private void writeToSessionSilently(@NonNull TerminalSession session, @NonNull String text) {
        mSuppressOwnAutoPaste = true;
        try {
            byte[] payload = text.getBytes(StandardCharsets.UTF_8);
            session.write(payload, 0, payload.length);
        } finally {
            mSuppressOwnAutoPaste = false;
        }
    }

    @Override
    public void onSessionInput(TerminalSession session, byte[] data, int offset, int count) {
        if (mSuppressOwnAutoPaste || data == null || count <= 0) return;

        String finalizedSecret = null;
        String finalizedContext = null;
        String finalizedLabel = null;
        NativeSecretSafeStore.EntryType finalizedType = NativeSecretSafeStore.EntryType.PASSWORD;

        synchronized (mInputLock) {
            if (mActivePromptContext == null || !session.mHandle.equals(mActivePromptSessionHandle)) {
                return;
            }
            for (int i = offset; i < offset + count; i++) {
                int b = data[i] & 0xFF;
                if (b == '\r' || b == '\n') {
                    if (mPasswordBuffer.length() > 0) {
                        finalizedSecret = mPasswordBuffer.toString();
                        finalizedContext = mActivePromptContext;
                        finalizedLabel = mActivePromptLabel;
                        finalizedType = mActivePromptType;
                    }
                    mPasswordBuffer.setLength(0);
                    mActivePromptContext = null;
                    break;
                } else if (b == 0x03 || b == 0x1B) {
                    mPasswordBuffer.setLength(0);
                    mActivePromptContext = null;
                    break;
                } else if (b == 0x15) {
                    mPasswordBuffer.setLength(0);
                } else if (b == 0x7F || b == 0x08) {
                    if (mPasswordBuffer.length() > 0) {
                        mPasswordBuffer.deleteCharAt(mPasswordBuffer.length() - 1);
                    }
                } else if (b >= 0x20 && b < 0x7F && mPasswordBuffer.length() < 256) {
                    mPasswordBuffer.append((char) b);
                }
            }
        }

        if (finalizedSecret != null && finalizedContext != null) {
            final String val = finalizedSecret;
            final String ctx = finalizedContext;
            final String lbl = finalizedLabel != null ? finalizedLabel : ctx;
            final NativeSecretSafeStore.EntryType type = finalizedType;
            mMainHandler.postDelayed(() -> verifyAndSaveFinalizedSecret(session, type, ctx, lbl, val), 950L);
        }
    }

    private void verifyAndSaveFinalizedSecret(@NonNull TerminalSession session,
                                              @NonNull NativeSecretSafeStore.EntryType type,
                                              @NonNull String contextKey,
                                              @NonNull String defaultLabel,
                                              @NonNull String secretValue) {
        Activity activity = mActivityRef.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;

        TerminalEmulator emu = session.getEmulator();
        if (emu != null && emu.getScreen() != null) {
            String recent = extractTailLines(emu, 4).toLowerCase(Locale.ROOT);
            for (String bad : REJECT_MARKERS) {
                if (recent.contains(bad)) return;
            }
        }

        String fp = NativeSecretSafeStore.sha256Short(secretValue);
        NativeSecretSafeStore.SafeEntry existing = NativeSecretSafeStore.findByContext(activity, type, contextKey);

        if (existing != null) {
            if (!secretValue.equals(existing.secretValue)) {
                NativeSecretSafeStore.SafeEntry updated = new NativeSecretSafeStore.SafeEntry(
                    existing.id, type, existing.name,
                    secretValue, contextKey, fp, System.currentTimeMillis());
                NativeSecretSafeStore.upsertEntry(activity, updated);
                Toast.makeText(activity,
                    "Updated '" + existing.name + "' in Secret Vault",
                    Toast.LENGTH_LONG).show();
            }
            return;
        }

        NativeSecretSafeDialog.promptNameAndSave(activity, type, defaultLabel, contextKey, secretValue, fp);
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
                "Encryption key '" + existing.name + "' updated in Secret Vault",
                Toast.LENGTH_LONG).show();
            return;
        }

        String defaultName = "SSH Key (" + keyFile.getName() + ")";
        NativeSecretSafeDialog.promptNameAndSave(
            activity, NativeSecretSafeStore.EntryType.KEY, defaultName, absPath, content, fp);
    }

    @NonNull
    private static String guessApiProvider(@NonNull String token) {
        if (token.startsWith("sk-ant-")) return "Anthropic";
        if (token.startsWith("sk-")) return "OpenAI";
        if (token.startsWith("ghp_") || token.startsWith("github_pat_")) return "GitHub";
        if (token.startsWith("hf_")) return "HuggingFace";
        if (token.startsWith("AIza")) return "Google";
        if (token.startsWith("AKIA")) return "AWS";
        return "Service";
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
        final NativeSecretSafeStore.EntryType entryType;

        PromptMatch(String contextKey, String defaultLabel, NativeSecretSafeStore.EntryType entryType) {
            this.contextKey = contextKey;
            this.defaultLabel = defaultLabel;
            this.entryType = entryType;
        }
    }

    @Nullable
    private static PromptMatch matchSecretPrompt(@NonNull String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.length() > 160) return null;

        Matcher m = PROMPT_SSH_USER_HOST.matcher(trimmed);
        if (m.find()) {
            String target = m.group(1);
            return new PromptMatch("ssh:" + target, target, NativeSecretSafeStore.EntryType.PASSWORD);
        }
        m = PROMPT_KEY_PASSPHRASE.matcher(trimmed);
        if (m.find()) {
            String path = m.group(1);
            String shortName = new File(path).getName();
            return new PromptMatch("passphrase:" + shortName, "Passphrase (" + shortName + ")", NativeSecretSafeStore.EntryType.PASSWORD);
        }
        m = PROMPT_SUDO.matcher(trimmed);
        if (m.find()) {
            String user = m.group(1);
            return new PromptMatch("sudo:" + user, "sudo (" + user + ")", NativeSecretSafeStore.EntryType.PASSWORD);
        }
        m = PROMPT_API_KEY.matcher(trimmed);
        if (m.find()) {
            String lbl = m.group(1) != null ? m.group(1).trim() : "API Key";
            return new PromptMatch("api:" + lbl.toLowerCase(Locale.ROOT), lbl, NativeSecretSafeStore.EntryType.API_KEY);
        }
        m = PROMPT_PIN.matcher(trimmed);
        if (m.find()) {
            String target = m.group(1);
            String clean = (target != null && !target.trim().isEmpty()) ? target.trim() : "Terminal PIN";
            return new PromptMatch("pin:" + clean.toLowerCase(Locale.ROOT), clean, NativeSecretSafeStore.EntryType.PIN);
        }
        m = PROMPT_GENERIC_PASSWORD.matcher(trimmed);
        if (m.find()) {
            String target = m.group(1);
            if (target != null && !target.trim().isEmpty()) {
                String clean = target.trim();
                return new PromptMatch("pwd:" + clean, clean, NativeSecretSafeStore.EntryType.PASSWORD);
            }
            return new PromptMatch("pwd:terminal", "Terminal Password", NativeSecretSafeStore.EntryType.PASSWORD);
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
