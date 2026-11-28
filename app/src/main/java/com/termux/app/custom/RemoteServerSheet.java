package com.termux.app.custom;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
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
 * studio font) with:
 * <ol>
 *   <li>Active connections, each with Terminal / SFTP Files / Interface / Disconnect.</li>
 *   <li>Saved servers with 1-tap Connect, SFTP, Edit, and Forget (passwords are never saved).</li>
 *   <li>Optional quick-import from {@code ~/.ssh/config} when entries exist.</li>
 *   <li>Smart Add / Connect form supporting plain host details, {@code user@host:port}, URIs, or
 *   pasted {@code ssh} / {@code sftp} commands, plus 1-tap {@code ~/.ssh/} key chips and automatic
 *   OpenSSH/SFTP connection negotiation.</li>
 * </ol>
 * In quick-switch mode (several servers connected, floating pill tapped) only the active list is shown.
 */
public final class RemoteServerSheet {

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
    private ScrollView mScroll;

    // Async-cached discovery state so Vault decryption & disk scans never block the UI thread.
    private volatile List<NativeSecretSafeStore.SafeEntry> mCachedVaultKeys = Collections.emptyList();
    private volatile Map<String, String> mCachedVaultKeyNames = Collections.emptyMap();
    private volatile List<String> mCachedLocalKeys = Collections.emptyList();
    private volatile List<RemoteServerManager.SshConfigEntry> mCachedSshConfigEntries = Collections.emptyList();
    private volatile Map<String, String> mCachedActiveNotes = Collections.emptyMap();

    // Form state
    private String mProtocol = RemoteServerManager.PROTOCOL_SFTP;
    private String mEditingId = null;
    private int mEditingLocalPort = 0;
    private MaterialButton mSftpButton;
    private MaterialButton mFtpButton;
    private EditText mNameInput;
    private EditText mHostInput;
    private EditText mPortInput;
    private EditText mUserInput;
    private EditText mPasswordInput;
    private EditText mKeyInput;
    private View mKeyChipsSection;
    private LinearLayout mKeyChipsRow;
    private EditText mUiInput;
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
            : "Universal OpenSSH, SFTP & FTP connections, remote terminals and web tunnels.", 13f, false, color(R.color.text_secondary_charcoal));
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

            root.addView(sectionLabel("ADD / CONNECT SERVER"));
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

    /** Loads Vault keys, local ~/.ssh keys, ~/.ssh/config hosts, and active meta notes off the UI thread. */
    private void refreshDiscoveryAsync() {
        final android.content.Context appCtx = mActivity.getApplicationContext();
        final List<RemoteServerManager.Server> connectedSnapshot = mManager.getConnected();
        sDiscoveryExecutor.execute(() -> {
            List<NativeSecretSafeStore.SafeEntry> vaultKeys = mQuickSwitchOnly
                ? Collections.emptyList()
                : NativeSecretSafeStore.listByType(appCtx, NativeSecretSafeStore.EntryType.KEY);
            Map<String, String> vaultNames = new HashMap<>();
            for (NativeSecretSafeStore.SafeEntry e : vaultKeys) {
                vaultNames.put(e.id, e.name);
            }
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
            mCachedVaultKeys = vaultKeys;
            mCachedVaultKeyNames = vaultNames;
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
    private String formatKeyLabelFast(@Nullable String keyRef) {
        if (keyRef == null || keyRef.trim().isEmpty()) return "Password auth (no key)";
        String trimmed = keyRef.trim();
        if (NativeSecretSafeStore.isVaultKeyRef(trimmed)) {
            String id = trimmed.substring(NativeSecretSafeStore.VAULT_KEY_PREFIX.length());
            String name = mCachedVaultKeyNames.get(id);
            return name != null ? ("Vault key: " + name) : "Vault key";
        }
        String shortName = trimmed.startsWith("~/.ssh/") ? trimmed.substring(7) : trimmed;
        return "Key: " + shortName;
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
                mEditingId = null;
                mEditingLocalPort = 0;
                mProtocol = RemoteServerManager.PROTOCOL_SFTP;
                updateProtocolUi(false);
                mNameInput.setText(entry.alias);
                mHostInput.setText(entry.host);
                mPortInput.setText(String.valueOf(entry.port));
                mUserInput.setText(entry.user);
                mPasswordInput.setText("");
                mKeyInput.setText(entry.keyPath);
                mUiInput.setText("");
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
            TextView noteView = text(note, 11f, false, color(R.color.text_secondary_charcoal));
            noteView.setPadding(0, dp(2), 0, 0);
            card.addView(noteView);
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
    private View savedCard(@NonNull RemoteServerManager.Server server) {
        LinearLayout card = card();
        card.addView(text(server.getDisplayName(), 16f, true, color(R.color.text_primary_charcoal)));
        StringBuilder info = new StringBuilder((server.isSftp() ? "SSH / SFTP" : "FTP") + " \u00b7 " + server.getEndpoint());
        if (server.isSftp()) {
            String effectiveKey = server.keyPath;
            if (effectiveKey == null || effectiveKey.isEmpty()) {
                String serverKey = NativeSecretSafeStore.buildServerConnectionKey(server.user, server.host, server.port);
                effectiveKey = NativeSecretSafeStore.getServerKeyBinding(mActivity, serverKey);
            }
            info.append(" \u00b7 ").append(formatKeyLabelFast(effectiveKey));
        }
        TextView details = text(info.toString(), 12f, false, color(R.color.text_secondary_charcoal));
        details.setPadding(0, dp(2), 0, 0);
        card.addView(details);

        List<MaterialButton> buttons = new ArrayList<>();
        buttons.add(actionButton("Connect", true, () -> launchServerWithSafeGate(server, null, false)));
        if (server.isSftp()) {
            buttons.add(actionButton("SFTP Files", true, () -> launchServerWithSafeGate(server, null, true)));
        }
        buttons.add(actionButton("Edit", false, () -> {
            prefill(server);
            mScroll.post(() -> mScroll.fullScroll(View.FOCUS_DOWN));
            if (mPasswordInput != null) mPasswordInput.requestFocus();
        }));
        buttons.add(actionButton("Forget", false, () -> {
            mManager.forgetServer(server.id);
            rebuildLists();
        }));
        addButtonRows(card, buttons);
        return card;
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
    /* Form                                                                                     */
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
        mPasswordInput = input("Password or key passphrase (optional, memory only)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        mKeyInput = input("SSH key (optional \u00b7 saved per server, blank = password)",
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
        root.addView(mPasswordInput);
        root.addView(mKeyInput);

        // Quick-pick chips for locally discovered ~/.ssh private keys.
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

        root.addView(mUiInput);

        mConnectButton = StudioDialogs.pillButton(mActivity, "Connect (Auto SSH / SFTP)", 0);
        mConnectButton.setOnClickListener(v -> onConnectClicked(false));
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) mConnectButton.getLayoutParams();
        lp.topMargin = dp(14);
        root.addView(mConnectButton);

        mConnectSftpButton = actionButton("Connect Directly to SFTP Files", false, () -> onConnectClicked(true));
        LinearLayout.LayoutParams sftpLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sftpLp.topMargin = dp(6);
        mConnectSftpButton.setLayoutParams(sftpLp);
        root.addView(mConnectSftpButton);

        refreshKeyChips();
        updateProtocolUi(false);
    }

    private void refreshKeyChips() {
        if (mKeyChipsRow == null || mKeyChipsSection == null) return;
        mKeyChipsRow.removeAllViews();
        List<NativeSecretSafeStore.SafeEntry> vaultKeys = mCachedVaultKeys;
        List<String> localKeys = mCachedLocalKeys;

        String current = mKeyInput == null ? "" : mKeyInput.getText().toString().trim();
        mKeyChipsRow.addView(chipButton("No Key (Password)", current.isEmpty(), () -> {
            mKeyInput.setText("");
            refreshKeyChips();
        }));
        for (NativeSecretSafeStore.SafeEntry vk : vaultKeys) {
            String ref = NativeSecretSafeStore.VAULT_KEY_PREFIX + vk.id;
            boolean selected = ref.equals(current);
            mKeyChipsRow.addView(chipButton("Vault: " + vk.name, selected, () -> {
                mKeyInput.setText(ref);
                refreshKeyChips();
            }));
        }
        for (String keyPath : localKeys) {
            String shortName = keyPath.startsWith("~/.ssh/") ? keyPath.substring(7) : keyPath;
            boolean selected = keyPath.equals(current);
            mKeyChipsRow.addView(chipButton(shortName, selected, () -> {
                mKeyInput.setText(keyPath);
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
        if (parsed.host != null && !parsed.host.isEmpty()) {
            mHostInput.setText(parsed.host);
        }
        if (parsed.port > 0) {
            mPortInput.setText(String.valueOf(parsed.port));
        }
        if (parsed.user != null && !parsed.user.isEmpty()) {
            mUserInput.setText(parsed.user);
        }
        if (parsed.keyPath != null && !parsed.keyPath.isEmpty()) {
            mKeyInput.setText(parsed.keyPath);
            refreshKeyChips();
        }
        if (parsed.uiSpec != null && !parsed.uiSpec.isEmpty()) {
            mUiInput.setText(parsed.uiSpec);
        }
        return parsed.preferSftpFiles;
    }

    private void prefill(@NonNull RemoteServerManager.Server server) {
        mEditingId = server.id;
        mEditingLocalPort = server.localPort;
        mProtocol = server.protocol;
        updateProtocolUi(false);
        mNameInput.setText(server.name);
        mHostInput.setText(server.host);
        mPortInput.setText(String.valueOf(server.port));
        mUserInput.setText(server.user);
        mPasswordInput.setText("");
        mKeyInput.setText(server.keyPath);
        mUiInput.setText(server.uiSpec);
        refreshKeyChips();
    }

    private void onConnectClicked(boolean explicitSftpFiles) {
        boolean parsedPreferSftp = tryApplyParsedHostInput();
        boolean preferSftpFiles = explicitSftpFiles || parsedPreferSftp;

        String host = RemoteServerManager.stripBrackets(
            RemoteServerManager.sanitizeFieldInput(mHostInput.getText().toString()));
        String user = RemoteServerManager.sanitizeFieldInput(mUserInput.getText().toString());
        String key = RemoteServerManager.normalizeKeyPath(mKeyInput.getText().toString());
        String ui = RemoteServerManager.sanitizeFieldInput(mUiInput.getText().toString());
        String password = mPasswordInput.getText().toString();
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
            return;
        }
        if (!RemoteServerManager.isValidPort(port)) {
            toast("Enter a port between 1 and 65535");
            return;
        }
        if (sftp ? !RemoteServerManager.isValidOptionalUser(user) : !RemoteServerManager.isValidUser(user)) {
            toast("Enter a valid username");
            return;
        }
        if (sftp && !RemoteServerManager.isValidKeyPath(key)) {
            toast("The SSH key path contains unsupported characters");
            return;
        }
        if (!RemoteServerManager.isValidUiSpec(ui)) {
            toast("Interface: enter a port (8080) or a URL (http://127.0.0.1:8080)");
            return;
        }

        RemoteServerManager.Server server = mEditingId != null
            ? new RemoteServerManager.Server(mEditingId) : RemoteServerManager.newServer();
        server.localPort = mEditingId != null ? mEditingLocalPort : 0;
        server.name = RemoteServerManager.sanitizeFieldInput(mNameInput.getText().toString());
        server.protocol = mProtocol;
        server.host = host;
        server.port = port;
        server.user = user;
        server.keyPath = sftp ? key : "";
        server.uiSpec = ui;

        launchServerWithSafeGate(server, password, sftp && preferSftpFiles);
    }

    private void launchServerWithSafeGate(@NonNull RemoteServerManager.Server server,
                                          @Nullable String password,
                                          boolean sftpFiles) {
        Runnable execute = () -> {
            boolean started = sftpFiles
                ? mManager.connectSftpFiles(mActivity, server, password)
                : mManager.connect(mActivity, server, password);
            if (started) {
                if (mPasswordInput != null) mPasswordInput.setText("");
                if (mDialog != null && mDialog.isShowing()) mDialog.dismiss();
            }
        };

        String effectiveKey = server.keyPath;
        if ((effectiveKey == null || effectiveKey.isEmpty()) && server.isSftp()) {
            String serverKey = NativeSecretSafeStore.buildServerConnectionKey(server.user, server.host, server.port);
            effectiveKey = NativeSecretSafeStore.getServerKeyBinding(mActivity, serverKey);
        }
        boolean usesBoundKey = server.isSftp()
            && effectiveKey != null && !effectiveKey.isEmpty();
        if (usesBoundKey && NativeSecretSafeStore.isAuthLockRequired(mActivity)) {
            NativeSecretSafeDialog.authenticateForSafe(
                mActivity,
                "Unlock Bound SSH Key",
                "Authenticate with Biometrics or Vault PIN to use "
                    + NativeSecretSafeStore.formatKeyDisplayLabel(mActivity, effectiveKey)
                    + " for " + server.getDisplayName(),
                execute,
                null
            );
        } else {
            execute.run();
        }
    }

    private void toast(@NonNull String message) {
        Toast.makeText(mActivity, message, Toast.LENGTH_SHORT).show();
    }

    private void updateProtocolUi(boolean adjustPort) {
        boolean sftp = RemoteServerManager.PROTOCOL_SFTP.equals(mProtocol);
        styleProtocolButton(mSftpButton, sftp);
        styleProtocolButton(mFtpButton, !sftp);
        if (mKeyInput != null) mKeyInput.setVisibility(sftp ? View.VISIBLE : View.GONE);
        if (mKeyChipsSection != null) {
            boolean hasChips = mKeyChipsRow != null && mKeyChipsRow.getChildCount() > 0;
            mKeyChipsSection.setVisibility(sftp && hasChips ? View.VISIBLE : View.GONE);
        }
        if (mConnectButton != null) {
            mConnectButton.setText(sftp ? "Connect (Auto SSH / SFTP)" : "Connect FTP");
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
