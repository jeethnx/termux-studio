package com.termux.app.custom;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomsheet.BottomSheetBehavior;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.termux.R;
import com.termux.app.TermuxActivity;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The universal OpenSSH / SFTP / FTP server hub: a 32dp Material 3 bottom sheet (palette tinted,
 * studio font) with its own self-contained native security (completely independent of the Secret Vault):
 * <ol>
 *   <li>Active connections, each with Terminal / SFTP Files / Interface / Disconnect.</li>
 *   <li>Saved servers with Fingerprint-authenticated 1-tap Reconnect, SFTP Files, Secure Edit, and Forget.</li>
 *   <li>Every password and raw key input is hidden immediately with literal asterisks ({@code *}),
 *       including pasted text; encryption key paths remain visible while entering and are hidden as
 *       asterisks immediately after saving.</li>
 *   <li>Editing a saved server never reveals previous passwords or saved key paths — it displays an
 *       asterisk-per-character placeholder, preserves them automatically if untouched, and requires
 *       Fingerprint authentication to secure any changes.</li>
 * </ol>
 */
public final class RemoteServerSheet {

    private static final int MAX_INLINE_KEY_CHARS = 32768;

    private static final ExecutorService sDiscoveryExecutor = Executors.newSingleThreadExecutor();
    @Nullable private static WeakReference<BottomSheetDialog> sActiveDialog = null;

    public static void show(@NonNull TermuxActivity activity, boolean quickSwitchOnly) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        BottomSheetDialog existing = sActiveDialog == null ? null : sActiveDialog.get();
        if (existing != null && existing.isShowing()) {
            return;
        }
        new RemoteServerSheet(activity, quickSwitchOnly).open();
    }

    private final TermuxActivity mActivity;
    private final boolean mQuickSwitchOnly;
    private final RemoteServerManager mManager;
    private final StudioThemeEngine.Palette mPalette;

    private BottomSheetDialog mDialog;
    private LinearLayout mActiveContainer;
    private LinearLayout mSavedContainer;
    private TextView mSavedLabel;
    private LinearLayout mSshConfigContainer;
    private TextView mSshConfigLabel;
    private TextView mFormSectionLabel;
    private ScrollView mScroll;

    // Async-cached discovery & non-sensitive credential length metadata (never touches Secret Vault).
    private volatile Map<String, RemoteServerSecurityStore.CredentialMeta> mCachedCredMeta = Collections.emptyMap();
    private volatile List<String> mCachedLocalKeys = Collections.emptyList();
    private volatile List<RemoteServerManager.SshConfigEntry> mCachedSshConfigEntries = Collections.emptyList();
    private volatile Map<String, String> mCachedActiveNotes = Collections.emptyMap();

    // Form state
    private String mProtocol = RemoteServerManager.PROTOCOL_SFTP;
    private String mAuthMode = RemoteServerManager.AUTH_AUTO;
    private String mEditingId = null;
    private int mEditingLocalPort = 0;
    private boolean mPasswordKeepingSaved = false;
    private boolean mKeyKeepingSaved = false;
    private boolean mSuppressWatcher = false;
    private boolean mAdvancedExpanded = false;

    private MaterialButton mSftpButton;
    private MaterialButton mFtpButton;
    private EditText mNameInput;
    private EditText mHostInput;
    private EditText mPortInput;
    private EditText mUserInput;
    private View mAuthModeSection;
    private LinearLayout mAuthModeChipsRow;
    private EditText mPasswordInput;
    private EditText mKeyInput;
    private View mKeyChipsSection;
    private LinearLayout mKeyChipsRow;
    private MaterialButton mAdvancedToggle;
    private LinearLayout mAdvancedContainer;
    private EditText mJumpHostInput;
    private EditText mExtraOptionsInput;
    private EditText mUiInput;
    private LinearLayout mEditActionsRow;
    private MaterialButton mConnectButton;
    private MaterialButton mConnectSftpButton;

    private final RemoteServerManager.Listener mListener = this::onConnectedServersUpdated;

    private void onConnectedServersUpdated(@NonNull List<RemoteServerManager.Server> connected) {
        if (mDialog == null || !mDialog.isShowing() || mActivity.isFinishing() || mActivity.isDestroyed()) return;
        rebuildLists();
        refreshDiscoveryAsync();
    }

    private RemoteServerSheet(@NonNull TermuxActivity activity, boolean quickSwitchOnly) {
        mActivity = activity;
        mQuickSwitchOnly = quickSwitchOnly;
        mManager = RemoteServerManager.getInstance(activity);
        mPalette = StudioThemeEngine.getActivePalette(activity);
    }

    private int dp(int value) {
        return StudioThemeEngine.dpToPx(mActivity, value);
    }

    private int color(int resId) {
        return ContextCompat.getColor(mActivity, resId);
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Sheet                                                                                    */
    /* ---------------------------------------------------------------------------------------- */

    private void open() {
        mDialog = new BottomSheetDialog(mActivity);

        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(22), dp(24), dp(32));

        root.addView(text(mQuickSwitchOnly ? "Connected servers" : "Servers", 22f, true, color(R.color.text_primary_charcoal)));
        TextView subtitle = text(mQuickSwitchOnly
            ? "Pick a server to jump into."
            : "OpenSSH, SFTP & FTP with native fingerprint security and masked credentials.", 13f, false, color(R.color.text_secondary_charcoal));
        subtitle.setPadding(0, dp(2), 0, dp(14));
        root.addView(subtitle);

        root.addView(sectionLabel("ACTIVE CONNECTIONS"));
        mActiveContainer = new LinearLayout(mActivity);
        mActiveContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(mActiveContainer);

        if (!mQuickSwitchOnly) {
            mSavedLabel = sectionLabel("SAVED SERVERS");
            root.addView(mSavedLabel);
            mSavedContainer = new LinearLayout(mActivity);
            mSavedContainer.setOrientation(LinearLayout.VERTICAL);
            root.addView(mSavedContainer);

            mSshConfigLabel = sectionLabel("FROM ~/.SSH/CONFIG");
            mSshConfigLabel.setVisibility(View.GONE);
            root.addView(mSshConfigLabel);
            mSshConfigContainer = new LinearLayout(mActivity);
            mSshConfigContainer.setOrientation(LinearLayout.VERTICAL);
            root.addView(mSshConfigContainer);

            mFormSectionLabel = sectionLabel("ADD / CONNECT SERVER");
            root.addView(mFormSectionLabel);
            buildForm(root);
        }

        mScroll = new ScrollView(mActivity);
        mScroll.setFillViewport(false);
        mScroll.addView(root);
        mDialog.setContentView(mScroll);

        rebuildLists();
        mManager.addListener(mListener);
        mManager.startPolling();
        mManager.refreshNow();
        sActiveDialog = new WeakReference<>(mDialog);
        mDialog.setOnDismissListener(d -> {
            mManager.removeListener(mListener);
            if (sActiveDialog != null && sActiveDialog.get() == mDialog) {
                sActiveDialog = null;
            }
        });

        if (mDialog.getWindow() != null) {
            mDialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        mDialog.show();
        styleSheetSurface();
        StudioFontHelper.applyGlobalFont(mActivity, mScroll);
        refreshDiscoveryAsync();
    }

    /** Loads native server credential length metadata, local ~/.ssh keys, and ~/.ssh/config off the UI thread. */
    private void refreshDiscoveryAsync() {
        final android.content.Context appCtx = mActivity.getApplicationContext();
        final List<RemoteServerManager.Server> connectedSnapshot = mManager.getConnected();
        sDiscoveryExecutor.execute(() -> {
            Map<String, RemoteServerSecurityStore.CredentialMeta> credMeta = mQuickSwitchOnly
                ? Collections.emptyMap()
                : RemoteServerSecurityStore.loadAllMeta(appCtx);
            List<String> localKeys = mQuickSwitchOnly
                ? Collections.emptyList()
                : RemoteServerManager.discoverLocalSshKeys();
            List<RemoteServerManager.SshConfigEntry> sshConfigs = mQuickSwitchOnly
                ? Collections.emptyList()
                : RemoteServerManager.discoverSshConfigHosts();
            Map<String, String> activeNotes = new HashMap<>();
            for (RemoteServerManager.Server s : connectedSnapshot) {
                if (s.isSftp()) {
                    String note = RemoteServerManager.getActiveConnectionNote(s);
                    if (note != null) activeNotes.put(s.id, note);
                }
            }
            mCachedCredMeta = credMeta;
            mCachedLocalKeys = localKeys;
            mCachedSshConfigEntries = sshConfigs;
            mCachedActiveNotes = activeNotes;
            mActivity.runOnUiThread(() -> {
                if (mDialog == null || !mDialog.isShowing() || mActivity.isFinishing() || mActivity.isDestroyed()) return;
                rebuildLists();
                refreshKeyChips();
            });
        });
    }

    @NonNull
    private RemoteServerSecurityStore.CredentialMeta resolveMetaForServer(@NonNull String serverId) {
        RemoteServerSecurityStore.CredentialMeta cached = mCachedCredMeta.get(serverId);
        if (cached != null) return cached;
        return RemoteServerSecurityStore.getCredentialMeta(mActivity, serverId);
    }

    @NonNull
    private String formatSavedCredentialSummary(@NonNull RemoteServerManager.Server server) {
        RemoteServerSecurityStore.CredentialMeta meta = mCachedCredMeta.get(server.id);
        if (meta == null) {
            meta = RemoteServerSecurityStore.getCredentialMeta(mActivity, server.id);
        }
        StringBuilder sb = new StringBuilder();
        if (server.isSftp()) {
            String modeLabel = authModeDisplayLabel(server.getEffectiveAuthMode());
            sb.append(modeLabel);
        }
        if (server.isSftp() && meta.hasKey()) {
            if (sb.length() > 0) sb.append(" \u00b7 ");
            sb.append("Key: ").append(RemoteServerSecurityStore.maskAsterisks(Math.min(meta.keyLength, 24)));
        }
        if (meta.hasPassword()) {
            if (sb.length() > 0) sb.append(" \u00b7 ");
            sb.append("Password: ").append(RemoteServerSecurityStore.maskAsterisks(Math.min(meta.passwordLength, 16)));
        }
        if (sb.length() == 0) {
            return "Interactive auth";
        }
        return sb.toString();
    }

    @NonNull
    private static String authModeDisplayLabel(@NonNull String mode) {
        if (RemoteServerManager.AUTH_KEY.equals(mode)) return "Key auth";
        if (RemoteServerManager.AUTH_PASSWORD.equals(mode)) return "Password auth";
        if (RemoteServerManager.AUTH_INTERACTIVE.equals(mode)) return "2FA / Interactive";
        return "Auto (Try All)";
    }

    /** 32dp top corners on the #1B1E23 surface; expanded straight away. */
    private void styleSheetSurface() {
        FrameLayout sheet = mDialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
        if (sheet == null) return;
        float radius = dp((int) StudioDialogs.CORNER_DP);
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.RECTANGLE);
        background.setColor(color(R.color.charcoal_surface));
        background.setCornerRadii(new float[]{radius, radius, radius, radius, 0f, 0f, 0f, 0f});
        sheet.setBackground(background);
        BottomSheetBehavior<FrameLayout> behavior = BottomSheetBehavior.from(sheet);
        behavior.setSkipCollapsed(true);
        behavior.setState(BottomSheetBehavior.STATE_EXPANDED);
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Lists                                                                                    */
    /* ---------------------------------------------------------------------------------------- */

    private void rebuildLists() {
        if (mActiveContainer == null) return;
        List<RemoteServerManager.Server> connected = mManager.getConnected();
        Set<String> connectedIds = new HashSet<>();
        for (RemoteServerManager.Server s : connected) connectedIds.add(s.id);

        mActiveContainer.removeAllViews();
        if (connected.isEmpty()) {
            mActiveContainer.addView(hint(mQuickSwitchOnly ? "No servers connected." : "No server connected yet."));
        }
        for (RemoteServerManager.Server server : connected) mActiveContainer.addView(activeCard(server));

        if (mSavedContainer != null) {
            mSavedContainer.removeAllViews();
            List<RemoteServerManager.Server> allSaved = mManager.getServers();
            List<RemoteServerManager.Server> saved = new ArrayList<>();
            for (RemoteServerManager.Server s : allSaved) if (!connectedIds.contains(s.id)) saved.add(s);
            mSavedLabel.setVisibility(saved.isEmpty() ? View.GONE : View.VISIBLE);
            for (RemoteServerManager.Server server : saved) mSavedContainer.addView(savedCard(server));
            rebuildSshConfigList(allSaved);
        }

        StudioFontHelper.applyGlobalFont(mActivity, mActiveContainer);
        if (mSavedContainer != null) StudioFontHelper.applyGlobalFont(mActivity, mSavedContainer);
        if (mSshConfigContainer != null) StudioFontHelper.applyGlobalFont(mActivity, mSshConfigContainer);
    }

    private void rebuildSshConfigList(@NonNull List<RemoteServerManager.Server> existingServers) {
        if (mSshConfigContainer == null || mSshConfigLabel == null) return;
        mSshConfigContainer.removeAllViews();
        List<RemoteServerManager.SshConfigEntry> entries = mCachedSshConfigEntries;
        if (entries.isEmpty()) {
            mSshConfigLabel.setVisibility(View.GONE);
            return;
        }

        List<RemoteServerManager.SshConfigEntry> fresh = new ArrayList<>();
        for (RemoteServerManager.SshConfigEntry entry : entries) {
            boolean alreadySaved = false;
            for (RemoteServerManager.Server s : existingServers) {
                if (s.isSftp() && s.host.equalsIgnoreCase(entry.host) && s.port == entry.port
                    && s.user.equals(entry.user)) {
                    alreadySaved = true;
                    break;
                }
            }
            if (!alreadySaved) fresh.add(entry);
        }

        if (fresh.isEmpty()) {
            mSshConfigLabel.setVisibility(View.GONE);
            return;
        }

        mSshConfigLabel.setVisibility(View.VISIBLE);
        HorizontalScrollView scroll = new HorizontalScrollView(mActivity);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (RemoteServerManager.SshConfigEntry entry : fresh) {
            String label = entry.alias + " (" + (entry.user.isEmpty() ? entry.host : entry.user + "@" + entry.host)
                + (entry.port != 22 ? ":" + entry.port : "") + ")";
            row.addView(chipButton(label, false, () -> {
                resetFormToNewMode();
                mProtocol = RemoteServerManager.PROTOCOL_SFTP;
                mAuthMode = RemoteServerManager.AUTH_AUTO;
                updateProtocolUi(false);
                mNameInput.setText(entry.alias);
                mHostInput.setText(entry.host);
                mPortInput.setText(String.valueOf(entry.port));
                mUserInput.setText(entry.user);
                setPasswordInputProgrammatically("", false);
                setKeyInputProgrammatically(entry.keyPath, false);
                mJumpHostInput.setText(entry.jumpHost);
                mExtraOptionsInput.setText("");
                mUiInput.setText("");
                setAdvancedExpanded(!entry.jumpHost.isEmpty());
                refreshAuthModeChips();
                refreshKeyChips();
                mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
            }));
        }
        scroll.addView(row);
        mSshConfigContainer.addView(scroll);
    }

    @NonNull
    private View activeCard(@NonNull RemoteServerManager.Server server) {
        LinearLayout card = card();
        card.addView(text(server.getDisplayName(), 17f, true, color(R.color.text_primary_charcoal)));

        String url = server.getUiUrl();
        String details = (server.isSftp() ? "SSH / SFTP" : "FTP") + " \u00b7 " + server.getEndpoint();
        TextView detailView = text(details, 12f, false, color(R.color.text_secondary_charcoal));
        detailView.setPadding(0, dp(2), 0, 0);
        card.addView(detailView);

        String note = server.isSftp() ? mCachedActiveNotes.get(server.id) : null;
        if (note != null) {
            TextView noteView = text(note, 11f, false, mPalette.primaryLight);
            noteView.setPadding(0, dp(2), 0, 0);
            card.addView(noteView);
        }

        if (server.isSftp()) {
            String extraSummary = formatAdvancedSummary(server);
            if (!extraSummary.isEmpty()) {
                TextView extraView = text(extraSummary, 11f, false, color(R.color.text_secondary_charcoal));
                extraView.setPadding(0, dp(2), 0, 0);
                card.addView(extraView);
            }
        }

        if (url != null) {
            TextView ui = text("Interface \u00b7 " + url, 12f, false, mPalette.primaryLight);
            ui.setPadding(0, dp(2), 0, 0);
            card.addView(ui);
        }

        List<MaterialButton> buttons = new ArrayList<>();
        if (server.isSftp()) {
            buttons.add(actionButton("Terminal", true, () -> {
                mDialog.dismiss();
                mManager.openShell(mActivity, server);
            }));
        }
        buttons.add(actionButton(server.isSftp() ? "SFTP Files" : "FTP Files", true, () -> {
            mDialog.dismiss();
            mManager.openFiles(mActivity, server);
        }));
        if (url != null) {
            buttons.add(actionButton("Interface", true, () -> {
                if (mManager.openSandbox(mActivity, server.id)) mDialog.dismiss();
            }));
        }
        buttons.add(actionButton("Disconnect", false, () -> {
            mManager.disconnect(server);
            Toast.makeText(mActivity, "Disconnecting " + server.getDisplayName() + "\u2026", Toast.LENGTH_SHORT).show();
        }));
        addButtonRows(card, buttons);
        return card;
    }

    @NonNull
    private static String formatAdvancedSummary(@NonNull RemoteServerManager.Server server) {
        StringBuilder sb = new StringBuilder();
        if (server.jumpHost != null && !server.jumpHost.isEmpty()) {
            sb.append("Jump: ").append(server.jumpHost);
        }
        if (server.extraOptions != null && !server.extraOptions.isEmpty()) {
            if (sb.length() > 0) sb.append(" \u00b7 ");
            sb.append("Flags: ").append(server.extraOptions);
        }
        return sb.toString();
    }

    @NonNull
    private View savedCard(@NonNull RemoteServerManager.Server server) {
        LinearLayout card = card();
        card.addView(text(server.getDisplayName(), 16f, true, color(R.color.text_primary_charcoal)));

        String info = (server.isSftp() ? "SSH / SFTP" : "FTP")
            + " \u00b7 " + server.getEndpoint()
            + " \u00b7 " + formatSavedCredentialSummary(server);
        TextView details = text(info, 12f, false, color(R.color.text_secondary_charcoal));
        details.setPadding(0, dp(2), 0, 0);
        card.addView(details);

        if (server.isSftp()) {
            String extraSummary = formatAdvancedSummary(server);
            if (!extraSummary.isEmpty()) {
                TextView extraView = text(extraSummary, 11f, false, color(R.color.text_secondary_charcoal));
                extraView.setPadding(0, dp(2), 0, 0);
                card.addView(extraView);
            }
        }

        List<MaterialButton> buttons = new ArrayList<>();
        buttons.add(actionButton("Connect", true, () -> reconnectSavedWithFingerprint(server, false)));
        if (server.isSftp()) {
            buttons.add(actionButton("SFTP Files", true, () -> reconnectSavedWithFingerprint(server, true)));
        }
        buttons.add(actionButton("Edit", false, () -> {
            prefill(server);
            mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
        }));
        buttons.add(actionButton("Forget", false, () -> {
            if (server.id.equals(mEditingId)) {
                resetFormToNewMode();
            }
            mManager.forgetServer(server.id);
            refreshDiscoveryAsync();
            rebuildLists();
        }));
        addButtonRows(card, buttons);
        return card;
    }

    private void reconnectSavedWithFingerprint(@NonNull RemoteServerManager.Server server, boolean sftpFiles) {
        String title = sftpFiles ? "Fingerprint to Open SFTP" : "Fingerprint to Reconnect";
        String subtitle = "Authenticate with fingerprint to reconnect to " + server.getDisplayName();
        RemoteServerSecurityStore.authenticateFingerprint(
            mActivity,
            title,
            subtitle,
            () -> {
                boolean started = mManager.connectSavedWithNativeCredentials(mActivity, server, sftpFiles);
                if (started && mDialog != null && mDialog.isShowing()) {
                    mDialog.dismiss();
                }
            },
            null
        );
    }

    private void addButtonRows(@NonNull LinearLayout card, @NonNull List<MaterialButton> buttons) {
        for (int i = 0; i < buttons.size(); i += 2) {
            LinearLayout row = new LinearLayout(mActivity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.topMargin = dp(8);
            row.addView(buttons.get(i));
            if (i + 1 < buttons.size()) row.addView(buttons.get(i + 1));
            card.addView(row, rowParams);
        }
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Form + Native Asterisk Masking                                                           */
    /* ---------------------------------------------------------------------------------------- */

    private void buildForm(@NonNull LinearLayout root) {
        mSftpButton = protocolButton("OpenSSH / SFTP (Auto Terminal + Files + Tunnel)", RemoteServerManager.PROTOCOL_SFTP);
        mFtpButton = protocolButton("FTP (File Session + Optional WebUI)", RemoteServerManager.PROTOCOL_FTP);
        root.addView(mSftpButton);
        root.addView(mFtpButton);

        mNameInput = input("Name (optional)", InputType.TYPE_CLASS_TEXT);
        mHostInput = input("Host / IP, user@host:port, or paste ssh/sftp command",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        mPortInput = input("Port", InputType.TYPE_CLASS_NUMBER);
        mUserInput = input("Username (optional if in ~/.ssh/config)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        // Password: ALWAYS masked immediately as literal '*' (including pasted text).
        mPasswordInput = input("Password or key passphrase (always hidden as *)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        RemoteServerSecurityStore.setAsteriskMasking(mPasswordInput, true);
        installPasswordMaskWatcher();

        // Key / Key Path: path visible while typing, raw pasted keys hidden immediately as '*',
        // and saved key paths hidden as '*' once saved.
        mKeyInput = input("SSH / Encryption key or path (path hidden as * after saving)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        installKeyMaskWatcher();

        mJumpHostInput = input("Jump Host / Bastion (-J user@bastion:22)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        mExtraOptionsInput = input("Extra SSH Flags (e.g. -4 -A -C -D 1080)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        mUiInput = input("Remote AI / Web Interface Port or URL (e.g. 8080, 11434, 7860, http://127.0.0.1:8080)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        mPortInput.setText("22");

        // Auto-parse pasted ssh / sftp commands or user@host:port when leaving the host field.
        mHostInput.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) tryApplyParsedHostInput();
        });

        root.addView(mNameInput);
        root.addView(mHostInput);
        root.addView(mPortInput);
        root.addView(mUserInput);

        // Universal SSH Auth Method selector (Auto tries all viable methods before giving up).
        LinearLayout authWrapper = new LinearLayout(mActivity);
        authWrapper.setOrientation(LinearLayout.VERTICAL);
        TextView authHint = text("Authentication Method", 11f, true, color(R.color.text_secondary_charcoal));
        authHint.setPadding(dp(4), dp(10), 0, dp(4));
        authWrapper.addView(authHint);
        HorizontalScrollView authScroll = new HorizontalScrollView(mActivity);
        authScroll.setHorizontalScrollBarEnabled(false);
        mAuthModeChipsRow = new LinearLayout(mActivity);
        mAuthModeChipsRow.setOrientation(LinearLayout.HORIZONTAL);
        authScroll.addView(mAuthModeChipsRow);
        authWrapper.addView(authScroll);
        mAuthModeSection = authWrapper;
        root.addView(mAuthModeSection);

        root.addView(mPasswordInput);
        root.addView(mKeyInput);

        // Quick-pick chips for locally discovered ~/.ssh private keys ONLY (no Secret Vault chips).
        LinearLayout chipsWrapper = new LinearLayout(mActivity);
        chipsWrapper.setOrientation(LinearLayout.VERTICAL);
        HorizontalScrollView chipsScroll = new HorizontalScrollView(mActivity);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        mKeyChipsRow = new LinearLayout(mActivity);
        mKeyChipsRow.setOrientation(LinearLayout.HORIZONTAL);
        chipsScroll.addView(mKeyChipsRow);
        LinearLayout.LayoutParams chipsLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipsLp.topMargin = dp(6);
        chipsWrapper.addView(chipsScroll, chipsLp);
        mKeyChipsSection = chipsWrapper;
        root.addView(mKeyChipsSection);

        // Collapsible Material 3 section for Jump Host (-J), Extra SSH Flags, and WebUI Tunnel.
        mAdvancedToggle = new MaterialButton(mActivity);
        mAdvancedToggle.setAllCaps(false);
        mAdvancedToggle.setTextSize(13f);
        mAdvancedToggle.setMinHeight(dp(44));
        mAdvancedToggle.setMinimumHeight(dp(44));
        mAdvancedToggle.setInsetTop(0);
        mAdvancedToggle.setInsetBottom(0);
        mAdvancedToggle.setCornerRadius(dp((int) StudioDialogs.CORNER_DP));
        mAdvancedToggle.setBackgroundTintList(ColorStateList.valueOf(color(R.color.charcoal_surface_high)));
        mAdvancedToggle.setTextColor(mPalette.primary);
        mAdvancedToggle.setStrokeColor(ColorStateList.valueOf(0x33FFFFFF));
        mAdvancedToggle.setStrokeWidth(dp(1));
        LinearLayout.LayoutParams advToggleLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        advToggleLp.topMargin = dp(10);
        mAdvancedToggle.setLayoutParams(advToggleLp);
        mAdvancedToggle.setOnClickListener(v -> setAdvancedExpanded(!mAdvancedExpanded));
        root.addView(mAdvancedToggle);

        mAdvancedContainer = new LinearLayout(mActivity);
        mAdvancedContainer.setOrientation(LinearLayout.VERTICAL);
        mAdvancedContainer.addView(mJumpHostInput);
        mAdvancedContainer.addView(mExtraOptionsInput);
        mAdvancedContainer.addView(mUiInput);
        root.addView(mAdvancedContainer);
        setAdvancedExpanded(false);

        // Edit-mode action row: Save Changes (requires Fingerprint auth) + Cancel Edit.
        mEditActionsRow = new LinearLayout(mActivity);
        mEditActionsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams editRowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        editRowLp.topMargin = dp(14);
        MaterialButton saveChangesButton = actionButton("Save Changes", true, this::onSaveChangesClicked);
        MaterialButton cancelEditButton = actionButton("Cancel Edit", false, this::resetFormToNewMode);
        mEditActionsRow.addView(saveChangesButton);
        mEditActionsRow.addView(cancelEditButton);
        mEditActionsRow.setVisibility(View.GONE);
        root.addView(mEditActionsRow, editRowLp);

        mConnectButton = StudioDialogs.pillButton(mActivity, "Connect (Auto SSH / SFTP)", 0);
        mConnectButton.setOnClickListener(v -> onConnectClicked(false));
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) mConnectButton.getLayoutParams();
        lp.topMargin = dp(12);
        root.addView(mConnectButton);

        mConnectSftpButton = actionButton("Connect Directly to SFTP Files", false, () -> onConnectClicked(true));
        LinearLayout.LayoutParams sftpLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sftpLp.topMargin = dp(6);
        mConnectSftpButton.setLayoutParams(sftpLp);
        root.addView(mConnectSftpButton);

        refreshAuthModeChips();
        refreshKeyChips();
        updateProtocolUi(false);
    }

    private void setAdvancedExpanded(boolean expanded) {
        mAdvancedExpanded = expanded;
        if (mAdvancedContainer != null) {
            mAdvancedContainer.setVisibility(expanded ? View.VISIBLE : View.GONE);
        }
        updateAdvancedToggleLabel();
    }

    private void updateAdvancedToggleLabel() {
        if (mAdvancedToggle == null) return;
        boolean sftp = RemoteServerManager.PROTOCOL_SFTP.equals(mProtocol);
        String prefix = mAdvancedExpanded ? "\u25be " : "\u25b8 ";
        mAdvancedToggle.setText(prefix + (sftp
            ? "Advanced SSH Options (Jump Host, Flags, WebUI)"
            : "Advanced Options (WebUI)"));
    }

    private void refreshAuthModeChips() {
        if (mAuthModeChipsRow == null || mAuthModeSection == null) return;
        mAuthModeChipsRow.removeAllViews();
        String[][] modes = new String[][]{
            {RemoteServerManager.AUTH_AUTO, "Auto (Try All)"},
            {RemoteServerManager.AUTH_KEY, "Key"},
            {RemoteServerManager.AUTH_PASSWORD, "Password"},
            {RemoteServerManager.AUTH_INTERACTIVE, "2FA / Interactive"}
        };
        for (String[] pair : modes) {
            final String mode = pair[0];
            final String label = pair[1];
            mAuthModeChipsRow.addView(chipButton(label, mode.equals(mAuthMode), () -> {
                mAuthMode = mode;
                refreshAuthModeChips();
            }));
        }
        StudioFontHelper.applyGlobalFont(mActivity, mAuthModeChipsRow);
        boolean sftp = RemoteServerManager.PROTOCOL_SFTP.equals(mProtocol);
        mAuthModeSection.setVisibility(sftp ? View.VISIBLE : View.GONE);
    }

    /**
     * Watches the password box so that:
     * <ul>
     *   <li>Every typed or pasted character stays immediately masked as literal {@code *}.</li>
     *   <li>When editing a saved server, touching the asterisk placeholder replaces the placeholder
     *       cleanly with only the newly typed/pasted characters (or clears it on Backspace) without
     *       ever exposing the previously saved password.</li>
     * </ul>
     */
    private void installPasswordMaskWatcher() {
        mPasswordInput.addTextChangedListener(new TextWatcher() {
            @Nullable private String pendingReplacement = null;

            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (mSuppressWatcher) return;
                if (mPasswordKeepingSaved) {
                    pendingReplacement = count > 0
                        ? s.subSequence(start, start + count).toString()
                        : "";
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (mSuppressWatcher) return;
                if (mPasswordKeepingSaved && pendingReplacement != null) {
                    String replacement = pendingReplacement;
                    pendingReplacement = null;
                    mPasswordKeepingSaved = false;
                    mSuppressWatcher = true;
                    try {
                        s.replace(0, s.length(), replacement);
                        mPasswordInput.setSelection(s.length());
                    } finally {
                        mSuppressWatcher = false;
                    }
                }
                RemoteServerSecurityStore.setAsteriskMasking(mPasswordInput, true);
            }
        });
    }

    /**
     * Watches the key input box so that:
     * <ul>
     *   <li>Saved encryption key paths shown during Edit remain masked as asterisk-per-character.</li>
     *   <li>When typing or pasting into the box: filesystem key paths (e.g. {@code ~/.ssh/id_ed25519})
     *       remain visible until saved; raw pasted/typed key strings are immediately hidden as {@code *}.</li>
     * </ul>
     */
    private void installKeyMaskWatcher() {
        mKeyInput.addTextChangedListener(new TextWatcher() {
            @Nullable private String pendingReplacement = null;

            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (mSuppressWatcher) return;
                if (mKeyKeepingSaved) {
                    pendingReplacement = count > 0
                        ? s.subSequence(start, start + count).toString()
                        : "";
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (mSuppressWatcher) return;
                if (mKeyKeepingSaved && pendingReplacement != null) {
                    String replacement = pendingReplacement;
                    pendingReplacement = null;
                    mKeyKeepingSaved = false;
                    mSuppressWatcher = true;
                    try {
                        s.replace(0, s.length(), replacement);
                        mKeyInput.setSelection(s.length());
                    } finally {
                        mSuppressWatcher = false;
                    }
                }
                if (mKeyKeepingSaved) {
                    RemoteServerSecurityStore.setAsteriskMasking(mKeyInput, true);
                } else {
                    String current = s.toString();
                    boolean visiblePath = RemoteServerSecurityStore.isKeyPathInput(current);
                    RemoteServerSecurityStore.setAsteriskMasking(mKeyInput, !visiblePath);
                }
            }
        });
    }

    private void setPasswordInputProgrammatically(@NonNull String text, boolean keepingSaved) {
        mSuppressWatcher = true;
        try {
            mPasswordKeepingSaved = keepingSaved;
            RemoteServerSecurityStore.setAsteriskMasking(mPasswordInput, true);
            mPasswordInput.setText(text);
            mPasswordInput.setSelection(text.length());
        } finally {
            mSuppressWatcher = false;
        }
    }

    private void setKeyInputProgrammatically(@NonNull String text, boolean keepingSaved) {
        mSuppressWatcher = true;
        try {
            mKeyKeepingSaved = keepingSaved;
            boolean mask = keepingSaved || !RemoteServerSecurityStore.isKeyPathInput(text);
            RemoteServerSecurityStore.setAsteriskMasking(mKeyInput, mask);
            mKeyInput.setText(text);
            mKeyInput.setSelection(text.length());
        } finally {
            mSuppressWatcher = false;
        }
    }

    private void refreshKeyChips() {
        if (mKeyChipsRow == null || mKeyChipsSection == null) return;
        mKeyChipsRow.removeAllViews();
        List<String> localKeys = mCachedLocalKeys;

        String current = mKeyInput == null ? "" : mKeyInput.getText().toString().trim();
        boolean noKeySelected = !mKeyKeepingSaved && current.isEmpty();
        mKeyChipsRow.addView(chipButton("No Key (Password)", noKeySelected, () -> {
            setKeyInputProgrammatically("", false);
            refreshKeyChips();
        }));
        for (String keyPath : localKeys) {
            String shortName = keyPath.startsWith("~/.ssh/") ? keyPath.substring(7) : keyPath;
            boolean selected = !mKeyKeepingSaved && keyPath.equals(current);
            mKeyChipsRow.addView(chipButton(shortName, selected, () -> {
                setKeyInputProgrammatically(keyPath, false);
                refreshKeyChips();
            }));
        }
        StudioFontHelper.applyGlobalFont(mActivity, mKeyChipsRow);
        boolean sftp = RemoteServerManager.PROTOCOL_SFTP.equals(mProtocol);
        mKeyChipsSection.setVisibility(sftp ? View.VISIBLE : View.GONE);
    }

    /**
     * If the user pasted an OpenSSH/SFTP command (e.g. {@code sftp -i ~/.ssh/id_ed25519 -o Port=22022 jeethnx@192.168.0.15})
     * or {@code user@host:port} into the Host box, unpack it into all matching fields.
     * @return {@code true} if the command explicitly started with {@code sftp}.
     */
    private boolean tryApplyParsedHostInput() {
        if (mHostInput == null) return false;
        String raw = mHostInput.getText().toString().trim();
        RemoteServerManager.ParsedConnection parsed = RemoteServerManager.parseCommandOrTarget(raw);
        if (parsed == null) return false;

        if (parsed.protocol != null && !parsed.protocol.equals(mProtocol)) {
            mProtocol = parsed.protocol;
            updateProtocolUi(false);
        }
        if (parsed.aliasName != null && !parsed.aliasName.isEmpty()
            && mNameInput.getText().toString().trim().isEmpty()) {
            mNameInput.setText(parsed.aliasName);
        }
        if (parsed.host != null && !parsed.host.isEmpty()) {
            mHostInput.setText(parsed.host);
        }
        if (parsed.port > 0) {
            mPortInput.setText(String.valueOf(parsed.port));
        }
        if (parsed.user != null && !parsed.user.isEmpty()) {
            mUserInput.setText(parsed.user);
        }
        if (parsed.password != null && !parsed.password.isEmpty()) {
            setPasswordInputProgrammatically(parsed.password, false);
        }
        if (parsed.keyPath != null && !parsed.keyPath.isEmpty()) {
            setKeyInputProgrammatically(parsed.keyPath, false);
            refreshKeyChips();
        }
        boolean expandAdvanced = false;
        if (parsed.jumpHost != null && !parsed.jumpHost.isEmpty()) {
            mJumpHostInput.setText(parsed.jumpHost);
            expandAdvanced = true;
        }
        if (parsed.extraOptions != null && !parsed.extraOptions.isEmpty()) {
            mExtraOptionsInput.setText(parsed.extraOptions);
            expandAdvanced = true;
        }
        if (parsed.uiSpec != null && !parsed.uiSpec.isEmpty()) {
            mUiInput.setText(parsed.uiSpec);
            expandAdvanced = true;
        }
        if (expandAdvanced) {
            setAdvancedExpanded(true);
        }
        return parsed.preferSftpFiles;
    }

    private void prefill(@NonNull RemoteServerManager.Server server) {
        mEditingId = server.id;
        mEditingLocalPort = server.localPort;
        mProtocol = server.protocol;
        mAuthMode = server.getEffectiveAuthMode();
        updateProtocolUi(false);

        RemoteServerSecurityStore.CredentialMeta meta = resolveMetaForServer(server.id);

        mNameInput.setText(server.name);
        mHostInput.setText(server.host);
        mPortInput.setText(String.valueOf(server.port));
        mUserInput.setText(server.user);

        // NEVER reveal previous password: show exact asterisk-per-character mask and preserve if untouched.
        if (meta.hasPassword()) {
            setPasswordInputProgrammatically(
                RemoteServerSecurityStore.maskAsterisks(meta.passwordLength), true);
        } else {
            setPasswordInputProgrammatically("", false);
        }

        // NEVER reveal saved encryption key path: show exact asterisk-per-character mask and preserve if untouched.
        if (server.isSftp() && meta.hasKey()) {
            setKeyInputProgrammatically(
                RemoteServerSecurityStore.maskAsterisks(meta.keyLength), true);
        } else {
            setKeyInputProgrammatically("", false);
        }

        String jump = server.jumpHost == null ? "" : server.jumpHost;
        String extra = server.extraOptions == null ? "" : server.extraOptions;
        String ui = server.uiSpec == null ? "" : server.uiSpec;
        mJumpHostInput.setText(jump);
        mExtraOptionsInput.setText(extra);
        mUiInput.setText(ui);
        setAdvancedExpanded(!jump.isEmpty() || !extra.isEmpty() || !ui.isEmpty());

        updateEditingUi();
        refreshAuthModeChips();
        refreshKeyChips();
    }

    private void resetFormToNewMode() {
        mEditingId = null;
        mEditingLocalPort = 0;
        mProtocol = RemoteServerManager.PROTOCOL_SFTP;
        mAuthMode = RemoteServerManager.AUTH_AUTO;
        if (mNameInput != null) mNameInput.setText("");
        if (mHostInput != null) mHostInput.setText("");
        if (mPortInput != null) mPortInput.setText("22");
        if (mUserInput != null) mUserInput.setText("");
        if (mPasswordInput != null) setPasswordInputProgrammatically("", false);
        if (mKeyInput != null) setKeyInputProgrammatically("", false);
        if (mJumpHostInput != null) mJumpHostInput.setText("");
        if (mExtraOptionsInput != null) mExtraOptionsInput.setText("");
        if (mUiInput != null) mUiInput.setText("");
        setAdvancedExpanded(false);
        updateEditingUi();
        updateProtocolUi(false);
        refreshAuthModeChips();
        refreshKeyChips();
    }

    private void updateEditingUi() {
        boolean editing = mEditingId != null;
        if (mFormSectionLabel != null) {
            mFormSectionLabel.setText(editing ? "EDIT SERVER (FINGERPRINT TO SAVE)" : "ADD / CONNECT SERVER");
        }
        if (mEditActionsRow != null) {
            mEditActionsRow.setVisibility(editing ? View.VISIBLE : View.GONE);
        }
        updateProtocolUi(false);
    }

    @Nullable
    private ValidatedForm validateAndBuildForm(boolean explicitSftpFiles) {
        boolean parsedPreferSftp = tryApplyParsedHostInput();
        boolean preferSftpFiles = explicitSftpFiles || parsedPreferSftp;

        String host = RemoteServerManager.stripBrackets(
            RemoteServerManager.sanitizeFieldInput(mHostInput.getText().toString()));
        String user = RemoteServerManager.sanitizeFieldInput(mUserInput.getText().toString());
        String ui = RemoteServerManager.sanitizeFieldInput(mUiInput.getText().toString());
        String portRaw = RemoteServerManager.sanitizeFieldInput(mPortInput.getText().toString());
        boolean sftp = RemoteServerManager.PROTOCOL_SFTP.equals(mProtocol);

        int port;
        if (portRaw.isEmpty()) {
            port = sftp ? 22 : 21;
        } else {
            try {
                port = Integer.parseInt(portRaw);
            } catch (NumberFormatException e) {
                port = -1;
            }
        }

        if (!RemoteServerManager.isValidHost(host)) {
            toast("Enter a valid host name, IP address, or ssh/sftp command");
            return null;
        }
        if (!RemoteServerManager.isValidPort(port)) {
            toast("Enter a port between 1 and 65535");
            return null;
        }
        if (sftp ? !RemoteServerManager.isValidOptionalUser(user) : !RemoteServerManager.isValidUser(user)) {
            toast("Enter a valid username");
            return null;
        }

        String rawKeyInput = mKeyKeepingSaved ? "" : mKeyInput.getText().toString();
        String trimmedKey = rawKeyInput.trim();
        if (sftp && !mKeyKeepingSaved && !trimmedKey.isEmpty()) {
            if (RemoteServerSecurityStore.isKeyPathInput(trimmedKey)) {
                String normalizedPath = RemoteServerManager.normalizeKeyPath(trimmedKey);
                if (!RemoteServerManager.isValidKeyPath(normalizedPath)) {
                    toast("The SSH key path contains unsupported characters");
                    return null;
                }
                rawKeyInput = normalizedPath;
            } else if (trimmedKey.length() > MAX_INLINE_KEY_CHARS) {
                toast("Encryption key exceeds maximum supported size");
                return null;
            }
        }

        String jumpHost = sftp && mJumpHostInput != null
            ? RemoteServerManager.sanitizeFieldInput(mJumpHostInput.getText().toString()) : "";
        String extraOptions = sftp && mExtraOptionsInput != null
            ? RemoteServerManager.sanitizeFieldInput(mExtraOptionsInput.getText().toString()) : "";

        if (sftp && !RemoteServerManager.isValidJumpHost(jumpHost)) {
            toast("Jump Host: enter host or user@bastion:port (comma-separated for hops)");
            return null;
        }
        if (sftp && !RemoteServerManager.isValidExtraOptions(extraOptions)) {
            toast("Extra SSH Flags contain unsupported shell characters");
            return null;
        }
        if (!RemoteServerManager.isValidUiSpec(ui)) {
            toast("Interface: enter a port (8080) or a URL (http://127.0.0.1:8080)");
            return null;
        }

        RemoteServerManager.Server server = mEditingId != null
            ? new RemoteServerManager.Server(mEditingId) : RemoteServerManager.newServer();
        server.localPort = mEditingId != null ? mEditingLocalPort : 0;
        server.name = RemoteServerManager.sanitizeFieldInput(mNameInput.getText().toString());
        server.protocol = mProtocol;
        server.host = host;
        server.port = port;
        server.user = user;
        server.keyPath = ""; // Encrypted natively in RemoteServerSecurityStore, never in plaintext prefs
        server.authMode = sftp ? RemoteServerManager.normalizeAuthMode(mAuthMode) : RemoteServerManager.AUTH_AUTO;
        server.jumpHost = jumpHost;
        server.extraOptions = extraOptions;
        server.uiSpec = ui;

        String newPassword = mPasswordKeepingSaved ? null : mPasswordInput.getText().toString();
        String newKey = (sftp && !mKeyKeepingSaved) ? rawKeyInput : null;

        return new ValidatedForm(
            server,
            newPassword,
            mPasswordKeepingSaved,
            newKey,
            sftp && mKeyKeepingSaved,
            sftp && preferSftpFiles,
            mEditingId != null
        );
    }

    private void onSaveChangesClicked() {
        ValidatedForm form = validateAndBuildForm(false);
        if (form == null) return;

        RemoteServerSecurityStore.authenticateFingerprint(
            mActivity,
            "Authenticate to Save Changes",
            "Verify fingerprint to secure changes for " + form.server.getDisplayName(),
            () -> {
                mManager.saveServerWithNativeSecurity(
                    form.server,
                    form.newPassword,
                    form.keepSavedPassword,
                    form.newKeyInput,
                    form.keepSavedKey
                );
                resetFormToNewMode();
                refreshDiscoveryAsync();
                rebuildLists();
                toast("Server changes secured");
            },
            null
        );
    }

    private void onConnectClicked(boolean explicitSftpFiles) {
        ValidatedForm form = validateAndBuildForm(explicitSftpFiles);
        if (form == null) return;

        boolean hasNewSecret = (form.newPassword != null && !form.newPassword.isEmpty())
            || (form.newKeyInput != null && !form.newKeyInput.trim().isEmpty());
        boolean requiresAuth = form.isEdit || hasNewSecret || form.keepSavedPassword || form.keepSavedKey;

        Runnable saveAndConnect = () -> {
            RemoteServerManager.Server saved = mManager.saveServerWithNativeSecurity(
                form.server,
                form.newPassword,
                form.keepSavedPassword,
                form.newKeyInput,
                form.keepSavedKey
            );
            boolean started = mManager.connectSavedWithNativeCredentials(mActivity, saved, form.preferSftpFiles);
            if (started) {
                resetFormToNewMode();
                if (mDialog != null && mDialog.isShowing()) mDialog.dismiss();
            }
        };

        if (requiresAuth) {
            String title = form.isEdit ? "Authenticate to Save & Connect" : "Secure Server Credentials";
            String subtitle = form.isEdit
                ? "Verify fingerprint to secure changes and connect to " + form.server.getDisplayName()
                : "Verify fingerprint to encrypt and save credentials for " + form.server.getDisplayName();
            RemoteServerSecurityStore.authenticateFingerprint(
                mActivity,
                title,
                subtitle,
                saveAndConnect,
                null
            );
        } else {
            saveAndConnect.run();
        }
    }

    private static final class ValidatedForm {
        @NonNull final RemoteServerManager.Server server;
        @Nullable final String newPassword;
        final boolean keepSavedPassword;
        @Nullable final String newKeyInput;
        final boolean keepSavedKey;
        final boolean preferSftpFiles;
        final boolean isEdit;

        ValidatedForm(@NonNull RemoteServerManager.Server server,
                      @Nullable String newPassword,
                      boolean keepSavedPassword,
                      @Nullable String newKeyInput,
                      boolean keepSavedKey,
                      boolean preferSftpFiles,
                      boolean isEdit) {
            this.server = server;
            this.newPassword = newPassword;
            this.keepSavedPassword = keepSavedPassword;
            this.newKeyInput = newKeyInput;
            this.keepSavedKey = keepSavedKey;
            this.preferSftpFiles = preferSftpFiles;
            this.isEdit = isEdit;
        }
    }

    private void toast(@NonNull String message) {
        Toast.makeText(mActivity, message, Toast.LENGTH_SHORT).show();
    }

    private void updateProtocolUi(boolean adjustPort) {
        boolean sftp = RemoteServerManager.PROTOCOL_SFTP.equals(mProtocol);
        boolean editing = mEditingId != null;
        styleProtocolButton(mSftpButton, sftp);
        styleProtocolButton(mFtpButton, !sftp);
        if (mAuthModeSection != null) mAuthModeSection.setVisibility(sftp ? View.VISIBLE : View.GONE);
        if (mKeyInput != null) mKeyInput.setVisibility(sftp ? View.VISIBLE : View.GONE);
        if (mKeyChipsSection != null) {
            boolean hasChips = mKeyChipsRow != null && mKeyChipsRow.getChildCount() > 0;
            mKeyChipsSection.setVisibility(sftp && hasChips ? View.VISIBLE : View.GONE);
        }
        if (mJumpHostInput != null) mJumpHostInput.setVisibility(sftp ? View.VISIBLE : View.GONE);
        if (mExtraOptionsInput != null) mExtraOptionsInput.setVisibility(sftp ? View.VISIBLE : View.GONE);
        updateAdvancedToggleLabel();
        if (mConnectButton != null) {
            if (editing) {
                mConnectButton.setText(sftp ? "Save & Connect (SSH / SFTP)" : "Save & Connect FTP");
            } else {
                mConnectButton.setText(sftp ? "Connect (Auto SSH / SFTP)" : "Connect FTP");
            }
        }
        if (mConnectSftpButton != null) {
            mConnectSftpButton.setVisibility(sftp ? View.VISIBLE : View.GONE);
        }
        if (mUserInput != null) {
            mUserInput.setHint(sftp ? "Username (optional if in ~/.ssh/config)" : "Username");
        }
        if (adjustPort && mPortInput != null) {
            String current = mPortInput.getText().toString().trim();
            if (current.isEmpty() || current.equals("21") || current.equals("22")) {
                mPortInput.setText(sftp ? "22" : "21");
            }
        }
    }



    /* ---------------------------------------------------------------------------------------- */
    /* View helpers                                                                             */
    /* ---------------------------------------------------------------------------------------- */

    @NonNull
    private TextView text(@NonNull String value, float sizeSp, boolean bold, int color) {
        TextView view = new TextView(mActivity);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        if (bold) view.setTypeface(view.getTypeface(), Typeface.BOLD);
        return view;
    }

    @NonNull
    private TextView sectionLabel(@NonNull String value) {
        TextView view = text(value, 12f, true, mPalette.primary);
        view.setLetterSpacing(0.08f);
        view.setPadding(dp(4), dp(18), 0, dp(8));
        return view;
    }

    @NonNull
    private TextView hint(@NonNull String value) {
        TextView view = text(value, 13f, false, color(R.color.text_secondary_charcoal));
        view.setPadding(dp(4), 0, 0, dp(4));
        return view;
    }

    @NonNull
    private LinearLayout card() {
        LinearLayout card = new LinearLayout(mActivity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(18), dp(22), dp(14));
        card.setBackground(StudioDialogs.roundedSurface(mActivity, color(R.color.charcoal_surface_high)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(5);
        lp.bottomMargin = dp(5);
        card.setLayoutParams(lp);
        return card;
    }

    @NonNull
    private MaterialButton chipButton(@NonNull String label, boolean selected, @NonNull Runnable action) {
        MaterialButton chip = new MaterialButton(mActivity);
        chip.setText(label);
        chip.setAllCaps(false);
        chip.setTextSize(12f);
        chip.setMinHeight(dp(36));
        chip.setMinimumHeight(dp(36));
        chip.setMinWidth(0);
        chip.setMinimumWidth(0);
        chip.setInsetTop(0);
        chip.setInsetBottom(0);
        chip.setPadding(dp(14), dp(6), dp(14), dp(6));
        chip.setCornerRadius(dp(999));
        if (selected) {
            chip.setBackgroundTintList(ColorStateList.valueOf(mPalette.container));
            chip.setTextColor(mPalette.onContainer);
            chip.setStrokeColor(ColorStateList.valueOf(mPalette.primary));
            chip.setStrokeWidth(dp(1));
        } else {
            chip.setBackgroundTintList(ColorStateList.valueOf(color(R.color.charcoal_surface_high)));
            chip.setTextColor(color(R.color.text_secondary_charcoal));
            chip.setStrokeColor(ColorStateList.valueOf(0x33FFFFFF));
            chip.setStrokeWidth(dp(1));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(dp(6));
        chip.setLayoutParams(lp);
        chip.setOnClickListener(v -> action.run());
        return chip;
    }

    @NonNull
    private MaterialButton actionButton(@NonNull String label, boolean filled, @NonNull Runnable action) {
        MaterialButton button = new MaterialButton(mActivity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(13f);
        button.setMinHeight(dp(52));
        button.setMinimumHeight(dp(52));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setCornerRadius(dp((int) StudioDialogs.CORNER_DP));
        if (filled) {
            button.setBackgroundTintList(ColorStateList.valueOf(mPalette.container));
            button.setTextColor(mPalette.onContainer);
        } else {
            button.setBackgroundTintList(ColorStateList.valueOf(color(R.color.charcoal_surface)));
            button.setTextColor(mPalette.primary);
            button.setStrokeColor(ColorStateList.valueOf(mPalette.primary));
            button.setStrokeWidth(dp(1));
        }
        button.setRippleColor(ColorStateList.valueOf((mPalette.primary & 0x00FFFFFF) | 0x33000000));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        button.setLayoutParams(lp);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    @NonNull
    private MaterialButton protocolButton(@NonNull String label, @NonNull String protocol) {
        MaterialButton button = new MaterialButton(mActivity);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14f);
        button.setMinHeight(dp(56));
        button.setMinimumHeight(dp(56));
        button.setInsetTop(0);
        button.setInsetBottom(0);
        button.setCornerRadius(dp((int) StudioDialogs.CORNER_DP));
        button.setStrokeWidth(dp(2));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(4);
        button.setLayoutParams(lp);
        button.setOnClickListener(v -> {
            if (!protocol.equals(mProtocol)) {
                mProtocol = protocol;
                updateProtocolUi(true);
            }
        });
        return button;
    }

    private void styleProtocolButton(@Nullable MaterialButton button, boolean selected) {
        if (button == null) return;
        button.setBackgroundTintList(ColorStateList.valueOf(selected ? mPalette.container : color(R.color.charcoal_surface_high)));
        button.setTextColor(selected ? mPalette.onContainer : color(R.color.text_primary_charcoal));
        button.setStrokeColor(ColorStateList.valueOf(selected ? mPalette.primary : 0x00000000));
    }

    @NonNull
    private EditText input(@NonNull String hint, int inputType) {
        EditText input = new EditText(mActivity);
        input.setHint(hint);
        input.setInputType(inputType);
        input.setSingleLine(true);
        input.setTextColor(color(R.color.text_primary_charcoal));
        input.setHintTextColor(color(R.color.text_secondary_charcoal));
        input.setHighlightColor((mPalette.primary & 0x00FFFFFF) | 0x55000000);
        input.setTextSize(14f);
        input.setPadding(dp(22), dp(15), dp(22), dp(15));
        input.setBackground(StudioDialogs.roundedSurface(mActivity, color(R.color.charcoal_surface_high)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        input.setLayoutParams(lp);
        return input;
    }
}
