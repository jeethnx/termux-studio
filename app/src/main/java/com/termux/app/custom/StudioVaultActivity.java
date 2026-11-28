package com.termux.app.custom;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Full-page **Termux Studio Secret Vault** UI replacing the legacy popup dialog.
 * <ul>
 *   <li>Stores PINs, Passwords, Encryption Keys, API Keys, Scripts, and Imported Locked Files.</li>
 *   <li>Folder view at root -> medium-sized extra-white thick-lined blunted-corner file icons
 *       with labels underneath inside each folder.</li>
 *   <li>Toggleable 3 view modes: Grid, List, and Preview (showing file paths underneath).</li>
 *   <li>Search bar supporting both file-path queries and standard keyword searches.</li>
 *   <li>PIN-protected encrypted backup export/restore ({@code .tsvault}).</li>
 *   <li>Vault {@code -v} terminal flag toggle + user-preferred editor/runner commands.</li>
 *   <li>AI Backup Passcode (recovery wake word) and manually-armed Panic Self-Destruct wake word.</li>
 * </ul>
 */
public class StudioVaultActivity extends AppCompatActivity {

    public static final String EXTRA_INITIAL_FOLDER = "initial_folder";

    private static final int COLOR_BG = 0xFF101318;
    private static final int COLOR_SURFACE = 0xFF1B1E23;
    private static final int COLOR_SURFACE_ELEVATED = 0xFF232830;
    private static final int COLOR_BORDER = 0xFF2D333B;
    private static final int COLOR_TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int COLOR_TEXT_SECONDARY = 0xFF9AA4B2;
    private static final int COLOR_DANGER = 0xFFFF453A;
    private static final int MAX_IMPORT_BYTES = 2 * 1024 * 1024; // 2 MB encrypted vault file limit
    private static final long CLIPBOARD_AUTO_CLEAR_MS = 45_000L;

    private StudioThemeEngine.Palette mPalette;
    private float mDensity;
    private boolean mUnlocked = false;
    @Nullable private String mCurrentFolder = null;
    private String mSearchQuery = "";
    private String mViewMode = NativeSecretSafeStore.VIEW_MODE_GRID;
    private final android.os.Handler mMainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    @Nullable private Runnable mPendingClipboardClear;
    @Nullable private String mLastCopiedSecret;

    private TextView mHeaderTitle;
    private TextView mHeaderSubtitle;
    private EditText mSearchInput;
    private TextView mSearchClearBtn;
    private LinearLayout mViewGridBtn;
    private LinearLayout mViewListBtn;
    private LinearLayout mViewPreviewBtn;
    private TextView mFlagChip;
    private LinearLayout mSubStrip;
    private TextView mBreadcrumbBar;
    private LinearLayout mContentContainer;
    private Button mAddPrimaryBtn;
    private Button mGenerateBtn;
    private Button mImportFileBtn;

    @Nullable private String mPendingBackupPin;
    @Nullable private NativeSecretSafeStore.SafeEntry mPendingExportEntry;

    private final ActivityResultLauncher<Intent> mImportFileLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
            Uri uri = result.getData().getData();
            if (uri != null) handleImportPickedFile(uri);
        });

    private final ActivityResultLauncher<Intent> mBackupCreateLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            String pin = mPendingBackupPin;
            mPendingBackupPin = null;
            if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || pin == null) return;
            Uri uri = result.getData().getData();
            if (uri != null) writeEncryptedBackupToUri(uri, pin);
        });

    private final ActivityResultLauncher<Intent> mBackupRestoreLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
            Uri uri = result.getData().getData();
            if (uri != null) promptRestorePinForUri(uri);
        });

    private final ActivityResultLauncher<Intent> mExportEntryLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            NativeSecretSafeStore.SafeEntry entry = mPendingExportEntry;
            mPendingExportEntry = null;
            if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || entry == null) return;
            Uri uri = result.getData().getData();
            if (uri != null) exportEntryToUri(uri, entry);
        });

    public static void launch(@NonNull Context context) {
        launch(context, null);
    }

    public static void launch(@NonNull Context context, @Nullable String initialFolder) {
        Intent intent = new Intent(context, StudioVaultActivity.class);
        if (initialFolder != null && !initialFolder.isEmpty()) {
            intent.putExtra(EXTRA_INITIAL_FOLDER, initialFolder);
        }
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        StudioThemeEngine.applyThemeOverlay(this);
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        StudioThemeEngine.applySystemBars(this, COLOR_BG);

        mPalette = StudioThemeEngine.getActivePalette(this);
        mDensity = getResources().getDisplayMetrics().density;
        mViewMode = NativeSecretSafeStore.getViewMode(this);
        mCurrentFolder = getIntent() != null ? getIntent().getStringExtra(EXTRA_INITIAL_FOLDER) : null;

        setContentView(buildRootLayout());
        StudioFontHelper.applyGlobalFont(this, getWindow().getDecorView());

        handleStartupSecurityGate();
    }

    @Override
    protected void onResume() {
        super.onResume();
        StudioThemeEngine.applySystemBars(this, COLOR_BG);
        if (mUnlocked) {
            refreshHeaderAndContent();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (mPendingClipboardClear != null) {
            mMainHandler.removeCallbacks(mPendingClipboardClear);
            mPendingClipboardClear = null;
        }
    }

    private void copySecretWithAutoClear(@NonNull String label, @NonNull String secret) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        cm.setPrimaryClip(ClipData.newPlainText(label, secret));
        mLastCopiedSecret = secret;
        if (mPendingClipboardClear != null) {
            mMainHandler.removeCallbacks(mPendingClipboardClear);
        }
        mPendingClipboardClear = () -> clearClipboardIfMatches(secret);
        mMainHandler.postDelayed(mPendingClipboardClear, CLIPBOARD_AUTO_CLEAR_MS);
        Toast.makeText(this, "Copied '" + label + "' (auto-clears in 45s)", Toast.LENGTH_SHORT).show();
    }

    private void clearClipboardIfMatches(@Nullable String expectedSecret) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            if (expectedSecret != null && cm.hasPrimaryClip()) {
                ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0) {
                    CharSequence cur = cd.getItemAt(0).getText();
                    if (cur != null && !expectedSecret.contentEquals(cur)) return;
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                cm.clearPrimaryClip();
            } else {
                cm.setPrimaryClip(ClipData.newPlainText("", ""));
            }
            mLastCopiedSecret = null;
        } catch (Throwable ignored) {}
    }

    private void lockVaultNow() {
        clearClipboardIfMatches(mLastCopiedSecret);
        if (NativeSecretSafeStore.isAuthLockRequired(this)) {
            mUnlocked = false;
            mContentContainer.removeAllViews();
            handleStartupSecurityGate();
        } else {
            Toast.makeText(this, "Enable Master PIN Lock in Security to lock Vault", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onBackPressed() {
        if (!TextUtils.isEmpty(mSearchQuery) && mSearchInput != null) {
            mSearchInput.setText("");
            return;
        }
        if (mCurrentFolder != null) {
            mCurrentFolder = null;
            refreshHeaderAndContent();
            return;
        }
        super.onBackPressed();
    }

    private void handleStartupSecurityGate() {
        // First-time onboarding: ask user to set a Vault Master PIN
        if (!NativeSecretSafeStore.isVaultInitialized(this) && !NativeSecretSafeStore.hasSafePin(this)) {
            NativeSecretSafeDialog.promptSetMasterPin(
                this,
                true,
                false,
                () -> {
                    NativeSecretSafeStore.setVaultInitialized(this, true);
                    mUnlocked = true;
                    refreshHeaderAndContent();
                },
                () -> {
                    // User chose to skip PIN for now — still mark initialized so we don't spam every launch
                    NativeSecretSafeStore.setVaultInitialized(this, true);
                    mUnlocked = true;
                    refreshHeaderAndContent();
                }
            );
            return;
        }

        if (NativeSecretSafeStore.isAuthLockRequired(this)) {
            NativeSecretSafeDialog.authenticateForSafe(
                this,
                "Unlock Secret Vault",
                "Authenticate with Biometrics or Vault Master PIN",
                () -> {
                    mUnlocked = true;
                    refreshHeaderAndContent();
                },
                this::finish
            );
        } else {
            mUnlocked = true;
            refreshHeaderAndContent();
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* Root Full-Page Layout Construction                                                   */
    /* ------------------------------------------------------------------------------------ */

    @NonNull
    private View buildRootLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 1. Seamless Material 3 Top App Bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(COLOR_BG);
        topBar.setPadding(dp(14), dp(14), dp(14), dp(6));

        TextView backBtn = new TextView(this);
        backBtn.setText("\u2190");
        backBtn.setTextColor(COLOR_TEXT_PRIMARY);
        backBtn.setTextSize(19f);
        backBtn.setGravity(Gravity.CENTER);
        GradientDrawable backBg = new GradientDrawable();
        backBg.setColor(COLOR_SURFACE);
        backBg.setCornerRadius(dp(999));
        backBg.setStroke(dp(1), COLOR_BORDER);
        backBtn.setBackground(backBg);
        backBtn.setOnClickListener(v -> onBackPressed());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(dp(38), dp(38));
        backLp.setMargins(0, 0, dp(12), 0);
        topBar.addView(backBtn, backLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mHeaderTitle = new TextView(this);
        mHeaderTitle.setText("Secret Vault");
        mHeaderTitle.setTextColor(COLOR_TEXT_PRIMARY);
        mHeaderTitle.setTextSize(20f);
        mHeaderTitle.setTypeface(Typeface.DEFAULT_BOLD);
        mHeaderTitle.setSingleLine(true);
        mHeaderTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mHeaderTitle);

        mHeaderSubtitle = new TextView(this);
        mHeaderSubtitle.setTextColor(mPalette.primaryLight);
        mHeaderSubtitle.setTextSize(11f);
        mHeaderSubtitle.setSingleLine(true);
        mHeaderSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(mHeaderSubtitle);
        topBar.addView(titleCol);

        // Compact curved action pills (Backup & Security)
        LinearLayout backupBtn = createTopActionButton(StudioVaultIcons.Kind.BACKUP, "Backup");
        backupBtn.setOnClickListener(v -> showBackupRestoreDialog());
        LinearLayout.LayoutParams topBtnLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topBtnLp.setMargins(dp(6), 0, 0, 0);
        topBar.addView(backupBtn, topBtnLp);

        LinearLayout secBtn = createTopActionButton(StudioVaultIcons.Kind.SHIELD, "Security");
        secBtn.setOnClickListener(v -> showVaultSecurityDialog());
        topBar.addView(secBtn, topBtnLp);

        root.addView(topBar);

        // 2. Floating Material 3 Search Capsule (supports file-path and standard queries)
        LinearLayout searchWrap = new LinearLayout(this);
        searchWrap.setOrientation(LinearLayout.HORIZONTAL);
        searchWrap.setGravity(Gravity.CENTER_VERTICAL);
        searchWrap.setPadding(dp(16), dp(6), dp(12), dp(6));
        GradientDrawable searchBg = new GradientDrawable();
        searchBg.setColor(COLOR_SURFACE);
        searchBg.setCornerRadius(dp(999));
        searchBg.setStroke(dp(1), COLOR_BORDER);
        searchWrap.setBackground(searchBg);
        LinearLayout.LayoutParams searchWrapLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        searchWrapLp.setMargins(dp(14), dp(8), dp(14), dp(10));

        mSearchInput = new EditText(this);
        mSearchInput.setHint("Search secrets, files, or paths (/scripts/..., ~/...)");
        mSearchInput.setHintTextColor(COLOR_TEXT_SECONDARY);
        mSearchInput.setTextColor(COLOR_TEXT_PRIMARY);
        mSearchInput.setTextSize(13.5f);
        mSearchInput.setSingleLine(true);
        mSearchInput.setBackground(null);
        mSearchInput.setPadding(dp(2), dp(6), dp(4), dp(6));
        mSearchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                mSearchQuery = s != null ? s.toString().trim() : "";
                if (mSearchClearBtn != null) {
                    mSearchClearBtn.setVisibility(mSearchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                }
                if (mUnlocked) {
                    refreshBreadcrumbVisibility();
                    renderVaultContent();
                }
            }
        });
        searchWrap.addView(mSearchInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mSearchClearBtn = new TextView(this);
        mSearchClearBtn.setText("\u2715");
        mSearchClearBtn.setTextColor(COLOR_TEXT_SECONDARY);
        mSearchClearBtn.setTextSize(14f);
        mSearchClearBtn.setPadding(dp(8), dp(4), dp(4), dp(4));
        mSearchClearBtn.setVisibility(View.GONE);
        mSearchClearBtn.setOnClickListener(v -> mSearchInput.setText(""));
        searchWrap.addView(mSearchClearBtn);

        root.addView(searchWrap, searchWrapLp);

        // 3. Single Tidy Controls Row: Segmented View Switcher (Grid | List | Preview) + Compact -v Flag Pill
        LinearLayout controlsRow = new LinearLayout(this);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);
        controlsRow.setPadding(dp(14), 0, dp(14), dp(10));

        LinearLayout segWrap = new LinearLayout(this);
        segWrap.setOrientation(LinearLayout.HORIZONTAL);
        segWrap.setGravity(Gravity.CENTER_VERTICAL);
        segWrap.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable segBg = new GradientDrawable();
        segBg.setColor(COLOR_SURFACE);
        segBg.setCornerRadius(dp(999));
        segBg.setStroke(dp(1), COLOR_BORDER);
        segWrap.setBackground(segBg);

        mViewGridBtn = createViewModeChip(StudioVaultIcons.Kind.VIEW_GRID, "Grid", NativeSecretSafeStore.VIEW_MODE_GRID);
        mViewListBtn = createViewModeChip(StudioVaultIcons.Kind.VIEW_LIST, "List", NativeSecretSafeStore.VIEW_MODE_LIST);
        mViewPreviewBtn = createViewModeChip(StudioVaultIcons.Kind.VIEW_PREVIEW, "Preview", NativeSecretSafeStore.VIEW_MODE_PREVIEW);

        LinearLayout.LayoutParams modeLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        segWrap.addView(mViewGridBtn, modeLp);
        segWrap.addView(mViewListBtn, modeLp);
        segWrap.addView(mViewPreviewBtn, modeLp);
        controlsRow.addView(segWrap);

        View spacer = new View(this);
        controlsRow.addView(spacer, new LinearLayout.LayoutParams(0, dp(1), 1f));

        // Compact -v Flag Pill (tap toggles ON/OFF, long-press edits preferred commands)
        mFlagChip = new TextView(this);
        mFlagChip.setTextSize(11.5f);
        mFlagChip.setTypeface(Typeface.DEFAULT_BOLD);
        mFlagChip.setPadding(dp(12), dp(7), dp(12), dp(7));
        mFlagChip.setOnClickListener(v -> {
            boolean nowOn = !NativeSecretSafeStore.isVaultFlagEnabled(this);
            NativeSecretSafeStore.setVaultFlagEnabled(this, nowOn);
            refreshFlagChips();
            Toast.makeText(this,
                nowOn ? "Vault -v flag ON (long-press to edit commands)" : "Vault -v flag OFF",
                Toast.LENGTH_SHORT).show();
        });
        mFlagChip.setOnLongClickListener(v -> {
            showPreferredCommandsDialog();
            return true;
        });
        controlsRow.addView(mFlagChip);
        root.addView(controlsRow);

        // 4. Contextual Breadcrumb (shown cleanly only inside a folder or when searching)
        mSubStrip = new LinearLayout(this);
        mSubStrip.setOrientation(LinearLayout.HORIZONTAL);
        mSubStrip.setGravity(Gravity.CENTER_VERTICAL);
        mSubStrip.setPadding(dp(16), 0, dp(16), dp(8));

        mBreadcrumbBar = new TextView(this);
        mBreadcrumbBar.setTextColor(mPalette.primaryLight);
        mBreadcrumbBar.setTextSize(12f);
        mBreadcrumbBar.setTypeface(Typeface.MONOSPACE);
        mBreadcrumbBar.setSingleLine(true);
        mBreadcrumbBar.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        mBreadcrumbBar.setOnClickListener(v -> {
            if (mCurrentFolder != null) {
                mCurrentFolder = null;
                refreshHeaderAndContent();
            }
        });
        mSubStrip.addView(mBreadcrumbBar, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mSubStrip.setVisibility(View.GONE);
        root.addView(mSubStrip);

        // 5. Scrollable Main Vault Area (Folder View or Folder Contents or Search Results)
        ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        mContentContainer = new LinearLayout(this);
        mContentContainer.setOrientation(LinearLayout.VERTICAL);
        mContentContainer.setPadding(dp(14), dp(2), dp(14), dp(18));
        scrollView.addView(mContentContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scrollView, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 6. Floating Curved Material 3 Bottom Pill Bar (+ Add, Generate, Import)
        LinearLayout bottomWrap = new LinearLayout(this);
        bottomWrap.setOrientation(LinearLayout.HORIZONTAL);
        bottomWrap.setGravity(Gravity.CENTER_VERTICAL);
        bottomWrap.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable bottomBg = new GradientDrawable();
        bottomBg.setColor(COLOR_SURFACE);
        bottomBg.setCornerRadius(dp(26));
        bottomBg.setStroke(dp(1), COLOR_BORDER);
        bottomWrap.setBackground(bottomBg);
        LinearLayout.LayoutParams bottomLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bottomLp.setMargins(dp(14), dp(4), dp(14), dp(12));

        mAddPrimaryBtn = createActionButton("+ Add", mPalette.primary, 0xFF0A0D10);
        mAddPrimaryBtn.setOnClickListener(v -> showAddEntryDialog());
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(0, dp(42), 1.15f);
        addLp.setMargins(0, 0, dp(8), 0);
        bottomWrap.addView(mAddPrimaryBtn, addLp);

        mGenerateBtn = createActionButton("Generate", COLOR_SURFACE_ELEVATED, COLOR_TEXT_PRIMARY);
        mGenerateBtn.setOnClickListener(v -> showSecretGeneratorDialog());
        LinearLayout.LayoutParams genLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        genLp.setMargins(0, 0, dp(8), 0);
        bottomWrap.addView(mGenerateBtn, genLp);

        mImportFileBtn = createActionButton("Import", COLOR_SURFACE_ELEVATED, COLOR_TEXT_PRIMARY);
        mImportFileBtn.setOnClickListener(v -> showImportFileOptionsDialog());
        LinearLayout.LayoutParams impLp = new LinearLayout.LayoutParams(0, dp(42), 0.95f);
        bottomWrap.addView(mImportFileBtn, impLp);

        root.addView(bottomWrap, bottomLp);
        return root;
    }

    @NonNull
    private LinearLayout createTopActionButton(@NonNull StudioVaultIcons.Kind kind, @NonNull String label) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE_ELEVATED);
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), COLOR_BORDER);
        box.setBackground(bg);

        ImageView iv = new ImageView(this);
        iv.setImageDrawable(StudioVaultIcons.createExtraWhite(kind));
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        ivLp.setMargins(0, 0, dp(5), 0);
        box.addView(iv, ivLp);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(COLOR_TEXT_PRIMARY);
        tv.setTextSize(11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(tv);
        return box;
    }

    @NonNull
    private LinearLayout createViewModeChip(@NonNull StudioVaultIcons.Kind kind,
                                            @NonNull String label,
                                            @NonNull String modeValue) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(12), dp(6), dp(12), dp(6));

        ImageView iv = new ImageView(this);
        iv.setImageDrawable(StudioVaultIcons.createExtraWhite(kind));
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(15), dp(15));
        ivLp.setMargins(0, 0, dp(5), 0);
        chip.addView(iv, ivLp);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(COLOR_TEXT_PRIMARY);
        tv.setTextSize(11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        chip.addView(tv);

        chip.setOnClickListener(v -> {
            mViewMode = modeValue;
            NativeSecretSafeStore.setViewMode(this, modeValue);
            updateViewModeChips();
            renderVaultContent();
        });
        return chip;
    }

    @NonNull
    private Button createActionButton(@NonNull String text, int bgColor, int textColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(textColor);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(999));
        if (bgColor == COLOR_SURFACE_ELEVATED) {
            bg.setStroke(dp(1), COLOR_BORDER);
        }
        b.setBackground(bg);
        return b;
    }

    /* ------------------------------------------------------------------------------------ */
    /* UI State Refresh & Rendering (Folders, Grid, List, Preview)                          */
    /* ------------------------------------------------------------------------------------ */

    private void refreshHeaderAndContent() {
        mHeaderTitle.setText(mCurrentFolder == null ? "Secret Vault" : mCurrentFolder);
        boolean panicArmed = NativeSecretSafeStore.isPanicSelfDestructArmed(this);
        String backend = NativeSecretSafeStore.getHardwareBackendName(this);
        String encState = NativeSecretSafeStore.isEncryptionEnabled(this)
            ? backend + " \u00b7 AES-256-GCM" : "Standard Storage";
        mHeaderSubtitle.setText(panicArmed ? encState + " \u00b7 PANIC ARMED" : encState);
        mHeaderSubtitle.setTextColor(panicArmed ? COLOR_DANGER : mPalette.primaryLight);

        refreshBreadcrumbVisibility();

        if (mCurrentFolder == null) {
            mAddPrimaryBtn.setText("+ Add");
        } else if (NativeSecretSafeStore.FOLDER_API_KEYS.equals(mCurrentFolder)) {
            mAddPrimaryBtn.setText("+ API Key");
        } else if (NativeSecretSafeStore.FOLDER_SCRIPTS.equals(mCurrentFolder)) {
            mAddPrimaryBtn.setText("+ Script");
        } else if (NativeSecretSafeStore.FOLDER_PINS.equals(mCurrentFolder)) {
            mAddPrimaryBtn.setText("+ PIN");
        } else if (NativeSecretSafeStore.FOLDER_PASSWORDS.equals(mCurrentFolder)) {
            mAddPrimaryBtn.setText("+ Password");
        } else if (NativeSecretSafeStore.FOLDER_KEYS.equals(mCurrentFolder)) {
            mAddPrimaryBtn.setText("+ Key");
        } else {
            mAddPrimaryBtn.setText("+ File");
        }

        updateViewModeChips();
        refreshFlagChips();
        renderVaultContent();
    }

    private void refreshBreadcrumbVisibility() {
        if (mSubStrip == null || mBreadcrumbBar == null) return;
        if (!TextUtils.isEmpty(mSearchQuery)) {
            mBreadcrumbBar.setText("search:// " + mSearchQuery);
            mSubStrip.setVisibility(View.VISIBLE);
        } else if (mCurrentFolder != null) {
            mBreadcrumbBar.setText("\u2190 vault://" + mCurrentFolder + "/");
            mSubStrip.setVisibility(View.VISIBLE);
        } else {
            mSubStrip.setVisibility(View.GONE);
        }
    }

    private void updateViewModeChips() {
        styleModeChip(mViewGridBtn, NativeSecretSafeStore.VIEW_MODE_GRID.equals(mViewMode));
        styleModeChip(mViewListBtn, NativeSecretSafeStore.VIEW_MODE_LIST.equals(mViewMode));
        styleModeChip(mViewPreviewBtn, NativeSecretSafeStore.VIEW_MODE_PREVIEW.equals(mViewMode));
    }

    private void styleModeChip(@Nullable LinearLayout chip, boolean active) {
        if (chip == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(active ? ((mPalette.primary & 0x00FFFFFF) | 0x38000000) : 0x00000000);
        bg.setCornerRadius(dp(999));
        if (active) bg.setStroke(dp(1), mPalette.primary);
        chip.setBackground(bg);
    }

    private void refreshFlagChips() {
        boolean flagOn = NativeSecretSafeStore.isVaultFlagEnabled(this);
        mFlagChip.setText(flagOn ? "-v ON" : "-v OFF");
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(flagOn ? ((mPalette.primary & 0x00FFFFFF) | 0x33000000) : COLOR_SURFACE);
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), flagOn ? mPalette.primary : COLOR_BORDER);
        mFlagChip.setBackground(bg);
        mFlagChip.setTextColor(flagOn ? COLOR_TEXT_PRIMARY : COLOR_TEXT_SECONDARY);
    }

    private void renderVaultContent() {
        mContentContainer.removeAllViews();

        // Search mode: show matching entries across all folders
        if (!TextUtils.isEmpty(mSearchQuery)) {
            List<NativeSecretSafeStore.SafeEntry> results =
                NativeSecretSafeStore.searchEntries(this, mSearchQuery);
            if (results.isEmpty()) {
                addEmptyNotice("No matching secrets, files, or paths for \"" + mSearchQuery + "\".");
            } else {
                renderEntryCollection(results);
            }
            StudioFontHelper.applyGlobalFont(this, mContentContainer);
            return;
        }

        // Root Folder View
        if (mCurrentFolder == null) {
            renderFolderView();
            StudioFontHelper.applyGlobalFont(this, mContentContainer);
            return;
        }

        // Inside-Folder File View
        List<NativeSecretSafeStore.SafeEntry> items =
            NativeSecretSafeStore.listByFolder(this, mCurrentFolder);
        if (items.isEmpty()) {
            addEmptyNotice("Folder '" + mCurrentFolder + "' is empty.\nTap "
                + mAddPrimaryBtn.getText() + " or Import File below, or use the -v flag in terminal.");
        } else {
            renderEntryCollection(items);
        }
        StudioFontHelper.applyGlobalFont(this, mContentContainer);
    }

    private void renderFolderView() {
        List<String> folders = NativeSecretSafeStore.listFolders(this);
        List<NativeSecretSafeStore.SafeEntry> all = NativeSecretSafeStore.listAll(this);

        if (NativeSecretSafeStore.VIEW_MODE_GRID.equals(mViewMode)) {
            GridLayout grid = new GridLayout(this);
            grid.setColumnCount(3);
            grid.setUseDefaultMargins(false);
            for (String folder : folders) {
                int count = countInFolder(all, folder);
                View tile = buildFolderGridTile(folder, count);
                GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
                lp.width = 0;
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
                lp.setMargins(dp(5), dp(5), dp(5), dp(5));
                grid.addView(tile, lp);
            }
            mContentContainer.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else if (NativeSecretSafeStore.VIEW_MODE_LIST.equals(mViewMode)) {
            for (String folder : folders) {
                mContentContainer.addView(buildFolderListRow(folder, countInFolder(all, folder)));
            }
        } else {
            // Preview format: shows file path underneath the folder
            for (String folder : folders) {
                mContentContainer.addView(buildFolderPreviewCard(folder, all));
            }
        }
    }

    private void renderEntryCollection(@NonNull List<NativeSecretSafeStore.SafeEntry> entries) {
        if (NativeSecretSafeStore.VIEW_MODE_GRID.equals(mViewMode)) {
            GridLayout grid = new GridLayout(this);
            grid.setColumnCount(3);
            for (NativeSecretSafeStore.SafeEntry e : entries) {
                View tile = buildEntryGridTile(e);
                GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
                lp.width = 0;
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
                lp.setMargins(dp(5), dp(5), dp(5), dp(5));
                grid.addView(tile, lp);
            }
            mContentContainer.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else if (NativeSecretSafeStore.VIEW_MODE_LIST.equals(mViewMode)) {
            for (NativeSecretSafeStore.SafeEntry e : entries) {
                mContentContainer.addView(buildEntryListRow(e));
            }
        } else {
            for (NativeSecretSafeStore.SafeEntry e : entries) {
                mContentContainer.addView(buildEntryPreviewCard(e));
            }
        }
    }

    @NonNull
    private View buildFolderGridTile(@NonNull String folder, int count) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(8), dp(14), dp(8), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE);
        bg.setCornerRadius(dp(22));
        bg.setStroke(dp(1), COLOR_BORDER);
        tile.setBackground(bg);

        // Medium extra-white thick-lined blunted folder icon
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(StudioVaultIcons.createExtraWhite(StudioVaultIcons.Kind.FOLDER));
        tile.addView(icon, new LinearLayout.LayoutParams(dp(52), dp(52)));

        TextView label = new TextView(this);
        label.setText(folder);
        label.setTextColor(COLOR_TEXT_PRIMARY);
        label.setTextSize(12.5f);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setGravity(Gravity.CENTER);
        label.setMaxLines(2);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(0, dp(8), 0, dp(2));
        tile.addView(label);

        TextView badge = new TextView(this);
        badge.setText(count == 1 ? "1 item" : count + " items");
        badge.setTextColor(COLOR_TEXT_SECONDARY);
        badge.setTextSize(10.5f);
        tile.addView(badge);

        tile.setOnClickListener(v -> {
            mCurrentFolder = folder;
            refreshHeaderAndContent();
        });
        return tile;
    }

    @NonNull
    private View buildFolderListRow(@NonNull String folder, int count) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), COLOR_BORDER);
        row.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        row.setLayoutParams(lp);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(StudioVaultIcons.createExtraWhite(StudioVaultIcons.Kind.FOLDER));
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        ivLp.setMargins(0, 0, dp(12), 0);
        row.addView(icon, ivLp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(this);
        title.setText(folder);
        title.setTextColor(COLOR_TEXT_PRIMARY);
        title.setTextSize(14.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);

        TextView sub = new TextView(this);
        sub.setText(count == 1 ? "1 encrypted item" : count + " encrypted items");
        sub.setTextColor(COLOR_TEXT_SECONDARY);
        sub.setTextSize(11.5f);
        col.addView(sub);
        row.addView(col);

        TextView arrow = new TextView(this);
        arrow.setText("\u203a");
        arrow.setTextColor(COLOR_TEXT_SECONDARY);
        arrow.setTextSize(20f);
        row.addView(arrow);

        row.setOnClickListener(v -> {
            mCurrentFolder = folder;
            refreshHeaderAndContent();
        });
        return row;
    }

    @NonNull
    private View buildFolderPreviewCard(@NonNull String folder,
                                        @NonNull List<NativeSecretSafeStore.SafeEntry> all) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE);
        bg.setCornerRadius(dp(22));
        bg.setStroke(dp(1), COLOR_BORDER);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(lp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(StudioVaultIcons.createExtraWhite(StudioVaultIcons.Kind.FOLDER));
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        ivLp.setMargins(0, 0, dp(12), 0);
        top.addView(icon, ivLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView nameTv = new TextView(this);
        nameTv.setText(folder);
        nameTv.setTextColor(COLOR_TEXT_PRIMARY);
        nameTv.setTextSize(15f);
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(nameTv);

        int count = 0;
        StringBuilder sampleNames = new StringBuilder();
        for (NativeSecretSafeStore.SafeEntry e : all) {
            if (e.folder.equalsIgnoreCase(folder)) {
                count++;
                if (count <= 3) {
                    if (sampleNames.length() > 0) sampleNames.append(" \u00b7 ");
                    sampleNames.append(e.name);
                }
            }
        }
        TextView previewTv = new TextView(this);
        previewTv.setText(count == 0 ? "Empty folder" : count + " items: " + sampleNames);
        previewTv.setTextColor(COLOR_TEXT_SECONDARY);
        previewTv.setTextSize(11.5f);
        previewTv.setMaxLines(1);
        previewTv.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(previewTv);
        top.addView(titleCol);
        card.addView(top);

        // File path displayed directly below the folder (Preview format requirement)
        TextView pathTv = new TextView(this);
        pathTv.setText("vault://" + folder + "/");
        pathTv.setTextColor(mPalette.primaryLight);
        pathTv.setTextSize(11f);
        pathTv.setTypeface(Typeface.MONOSPACE);
        pathTv.setPadding(dp(4), dp(8), dp(4), 0);
        card.addView(pathTv);

        card.setOnClickListener(v -> {
            mCurrentFolder = folder;
            refreshHeaderAndContent();
        });
        return card;
    }

    @NonNull
    private View buildEntryGridTile(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(8), dp(14), dp(8), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE);
        bg.setCornerRadius(dp(22));
        bg.setStroke(dp(1), COLOR_BORDER);
        tile.setBackground(bg);

        // Medium extra-white thick-lined blunted file icon
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(StudioVaultIcons.createExtraWhite(StudioVaultIcons.forEntryType(entry.type)));
        tile.addView(icon, new LinearLayout.LayoutParams(dp(50), dp(50)));

        // Label underneath
        TextView label = new TextView(this);
        label.setText(entry.name);
        label.setTextColor(COLOR_TEXT_PRIMARY);
        label.setTextSize(12f);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setGravity(Gravity.CENTER);
        label.setMaxLines(2);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(0, dp(8), 0, dp(2));
        tile.addView(label);

        TextView pinTag = new TextView(this);
        pinTag.setText(entry.hasCustomPin() ? "Custom PIN" : entry.type.name().replace('_', ' '));
        pinTag.setTextColor(entry.hasCustomPin() ? mPalette.primaryLight : COLOR_TEXT_SECONDARY);
        pinTag.setTextSize(9.5f);
        tile.addView(pinTag);

        tile.setOnClickListener(v -> openEntryWithAuth(entry));
        return tile;
    }

    @NonNull
    private View buildEntryListRow(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(11), dp(12), dp(11));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), COLOR_BORDER);
        row.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(8));
        row.setLayoutParams(lp);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(StudioVaultIcons.createExtraWhite(StudioVaultIcons.forEntryType(entry.type)));
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        ivLp.setMargins(0, 0, dp(12), 0);
        row.addView(icon, ivLp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView nameTv = new TextView(this);
        nameTv.setText(entry.name);
        nameTv.setTextColor(COLOR_TEXT_PRIMARY);
        nameTv.setTextSize(14f);
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        nameTv.setSingleLine(true);
        nameTv.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(nameTv);

        String meta = entry.folder
            + (entry.hasCustomPin() ? " \u00b7 Custom PIN" : " \u00b7 Master PIN")
            + " \u00b7 " + formatDate(entry.updatedAtMs);
        TextView subTv = new TextView(this);
        subTv.setText(meta);
        subTv.setTextColor(COLOR_TEXT_SECONDARY);
        subTv.setTextSize(11f);
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(subTv);
        row.addView(col);

        row.setOnClickListener(v -> openEntryWithAuth(entry));
        return row;
    }

    @NonNull
    private View buildEntryPreviewCard(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE);
        bg.setCornerRadius(dp(22));
        bg.setStroke(dp(1), COLOR_BORDER);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(lp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(StudioVaultIcons.createExtraWhite(StudioVaultIcons.forEntryType(entry.type)));
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        ivLp.setMargins(0, 0, dp(12), 0);
        top.addView(icon, ivLp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView nameTv = new TextView(this);
        nameTv.setText(entry.name);
        nameTv.setTextColor(COLOR_TEXT_PRIMARY);
        nameTv.setTextSize(14.5f);
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(nameTv);

        TextView snippetTv = new TextView(this);
        snippetTv.setText(buildSafePreviewSnippet(entry));
        snippetTv.setTextColor(COLOR_TEXT_SECONDARY);
        snippetTv.setTextSize(11.5f);
        snippetTv.setTypeface(Typeface.MONOSPACE);
        snippetTv.setMaxLines(2);
        snippetTv.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(snippetTv);
        top.addView(col);
        card.addView(top);

        // File path directly underneath (Preview format requirement)
        TextView pathTv = new TextView(this);
        pathTv.setText(entry.getDisplayPath());
        pathTv.setTextColor(mPalette.primaryLight);
        pathTv.setTextSize(11f);
        pathTv.setTypeface(Typeface.MONOSPACE);
        pathTv.setSingleLine(true);
        pathTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        pathTv.setPadding(dp(2), dp(8), dp(2), 0);
        card.addView(pathTv);

        card.setOnClickListener(v -> openEntryWithAuth(entry));
        return card;
    }

    @NonNull
    private String buildSafePreviewSnippet(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        if (entry.type == NativeSecretSafeStore.EntryType.PASSWORD
            || entry.type == NativeSecretSafeStore.EntryType.PIN
            || entry.type == NativeSecretSafeStore.EntryType.API_KEY
            || entry.type == NativeSecretSafeStore.EntryType.KEY) {
            return "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022  [" + entry.fingerprint + "]";
        }
        if (entry.isBinary) {
            byte[] decoded = NativeSecretSafeStore.decodeEntryBytes(entry);
            return "Encrypted binary (" + formatByteSize(decoded.length) + ") \u00b7 " + entry.mimeType;
        }
        String text = entry.secretValue.replace('\n', ' ').trim();
        if (text.length() > 80) text = text.substring(0, 80) + "\u2026";
        return text.isEmpty() ? "(Empty file)" : text;
    }

    private void addEmptyNotice(@NonNull String message) {
        TextView tv = new TextView(this);
        tv.setText(message);
        tv.setTextColor(COLOR_TEXT_SECONDARY);
        tv.setTextSize(13f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(20), dp(40), dp(20), dp(40));
        mContentContainer.addView(tv);
    }

    private int countInFolder(@NonNull List<NativeSecretSafeStore.SafeEntry> all, @NonNull String folder) {
        int c = 0;
        for (NativeSecretSafeStore.SafeEntry e : all) {
            if (e.folder.equalsIgnoreCase(folder)) c++;
        }
        return c;
    }

    /* ------------------------------------------------------------------------------------ */
    /* Item Inspector (Reveal, Edit, Execute Script, Change PIN Mode, Export, Delete)       */
    /* ------------------------------------------------------------------------------------ */

    private void openEntryWithAuth(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        if (entry.hasCustomPin()) {
            NativeSecretSafeDialog.authenticateForEntry(
                this,
                entry,
                "Unlock " + entry.name,
                "Enter the custom PIN set for this vault item",
                () -> showEntryInspector(entry),
                null
            );
        } else {
            showEntryInspector(entry);
        }
    }

    private void showEntryInspector(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(6));

        TextView pathTv = new TextView(this);
        StringBuilder metaText = new StringBuilder();
        metaText.append("Path: ").append(entry.getDisplayPath())
            .append("\nProtection: ").append(entry.hasCustomPin() ? "Custom Item PIN" : "Vault Master PIN")
            .append(" \u00b7 Updated ").append(formatDate(entry.updatedAtMs));
        if (entry.type == NativeSecretSafeStore.EntryType.KEY) {
            List<String> boundServers = NativeSecretSafeStore.getBoundServersForKey(this, entry);
            metaText.append("\nBound servers: ");
            if (boundServers.isEmpty()) {
                metaText.append("None (bind in Remote Servers)");
            } else {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < boundServers.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(boundServers.get(i));
                }
                metaText.append(sb);
            }
        }
        pathTv.setText(metaText.toString());
        pathTv.setTextColor(COLOR_TEXT_SECONDARY);
        pathTv.setTextSize(11.5f);
        pathTv.setPadding(0, 0, 0, dp(10));
        box.addView(pathTv);

        final boolean[] revealed = {false};
        TextView valueTv = new TextView(this);
        valueTv.setTypeface(Typeface.MONOSPACE);
        valueTv.setTextSize(12.5f);
        valueTv.setTextColor(COLOR_TEXT_PRIMARY);
        valueTv.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable valBg = new GradientDrawable();
        valBg.setColor(COLOR_BG);
        valBg.setCornerRadius(dp(10));
        valBg.setStroke(dp(1), COLOR_BORDER);
        valueTv.setBackground(valBg);
        valueTv.setText(entry.isBinary
            ? "Binary file (" + formatByteSize(NativeSecretSafeStore.decodeEntryBytes(entry).length) + ")"
            : "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022");
        box.addView(valueTv);

        LinearLayout btnRow1 = new LinearLayout(this);
        btnRow1.setOrientation(LinearLayout.HORIZONTAL);
        btnRow1.setPadding(0, dp(10), 0, 0);

        Button revealBtn = createSmallChip(entry.isBinary ? "Export File" : "Reveal");
        Button copyBtn = createSmallChip("Copy");
        Button pinModeBtn = createSmallChip(entry.hasCustomPin() ? "PIN: Custom" : "PIN: Master");
        btnRow1.addView(revealBtn);
        btnRow1.addView(copyBtn);
        btnRow1.addView(pinModeBtn);
        box.addView(btnRow1);

        LinearLayout btnRow2 = new LinearLayout(this);
        btnRow2.setOrientation(LinearLayout.HORIZONTAL);
        btnRow2.setPadding(0, dp(8), 0, 0);

        Button editBtn = createSmallChip("Edit");
        Button moveBtn = createSmallChip("Move");
        Button mixerBtn = createSmallChip("Byte Mixer");
        Button execBtn = createSmallChip("Run");
        Button delBtn = createSmallChip("Delete");
        delBtn.setTextColor(COLOR_DANGER);
        if (!entry.isBinary) btnRow2.addView(editBtn);
        btnRow2.addView(moveBtn);
        if (entry.type == NativeSecretSafeStore.EntryType.SCRIPT
            || entry.type == NativeSecretSafeStore.EntryType.FILE) {
            btnRow2.addView(mixerBtn);
        }
        if (entry.type == NativeSecretSafeStore.EntryType.SCRIPT || entry.name.endsWith(".sh") || entry.name.endsWith(".py")) {
            btnRow2.addView(execBtn);
        }
        btnRow2.addView(delBtn);
        box.addView(btnRow2);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle(entry.name)
            .setView(box)
            .setPositiveButton("Close", null);
        AlertDialog dlg = b.create();
        if (dlg.getWindow() != null) dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dlg.show();
        StudioDialogHelper.styleCreatedDialog(this, dlg);

        mixerBtn.setOnClickListener(v -> {
            dlg.dismiss();
            if (entry.isBinary) {
                byte[] data = NativeSecretSafeStore.decodeEntryBytes(entry);
                StudioCodePreviewDialog.CodeType ct =
                    StudioCodePreviewEngine.classifyPayload(entry.name, data);
                new StudioCodePreviewDialog(this, ct, null, data, null, entry.name)
                    .preRenderAndShow(null, null);
            } else {
                byte[] utf8 = entry.secretValue.getBytes(StandardCharsets.UTF_8);
                StudioCodePreviewDialog.CodeType ct =
                    StudioCodePreviewEngine.classifyPayload(entry.name, utf8);
                new StudioCodePreviewDialog(this, ct, entry.secretValue, null, null, entry.name)
                    .preRenderAndShow(null, null);
            }
        });

        revealBtn.setOnClickListener(v -> {
            if (entry.isBinary) {
                dlg.dismiss();
                launchExportEntry(entry);
                return;
            }
            revealed[0] = !revealed[0];
            valueTv.setText(revealed[0] ? entry.secretValue : "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022");
            revealBtn.setText(revealed[0] ? "Hide" : "Reveal");
        });

        copyBtn.setOnClickListener(v -> {
            if (entry.isBinary) {
                Toast.makeText(this, "Binary file — use Export File instead", Toast.LENGTH_SHORT).show();
                return;
            }
            copySecretWithAutoClear(entry.name, entry.secretValue);
        });

        moveBtn.setOnClickListener(v -> {
            dlg.dismiss();
            showMoveToFolderDialog(entry);
        });

        pinModeBtn.setOnClickListener(v -> {
            dlg.dismiss();
            NativeSecretSafeDialog.promptChoosePinModeForVaultFile(this, entry.name, (useMaster, customPin) -> {
                if (useMaster) {
                    NativeSecretSafeStore.useMasterPinForEntry(this, entry.id);
                    Toast.makeText(this, "'" + entry.name + "' now uses Vault Master PIN", Toast.LENGTH_SHORT).show();
                } else if (customPin != null) {
                    NativeSecretSafeStore.setEntryCustomPin(this, entry.id, customPin);
                    Toast.makeText(this, "Custom PIN set for '" + entry.name + "'", Toast.LENGTH_SHORT).show();
                }
                refreshHeaderAndContent();
            });
        });

        editBtn.setOnClickListener(v -> {
            dlg.dismiss();
            showEditEntryDialog(entry);
        });

        execBtn.setOnClickListener(v -> {
            dlg.dismiss();
            executeScriptFromVault(entry);
        });

        delBtn.setOnClickListener(v -> {
            MaterialAlertDialogBuilder confirm = StudioDialogHelper.newThemedBuilder(this);
            confirm.setTitle("Delete '" + entry.name + "'?")
                .setMessage("This item will be permanently removed from Secret Vault.")
                .setPositiveButton("Delete", (d, w) -> {
                    NativeSecretSafeStore.deleteEntry(this, entry.id);
                    dlg.dismiss();
                    refreshHeaderAndContent();
                    Toast.makeText(this, "Deleted '" + entry.name + "'", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null);
            StudioDialogHelper.showThemedDialog(confirm);
        });
    }

    private void executeScriptFromVault(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        NativeSecretSafeDialog.authenticateForEntry(
            this,
            entry,
            "Execute Vault Script",
            "Authenticate to run '" + entry.name + "' in terminal",
            () -> {
                try {
                    File tmp = StudioBridgeSupport.tmpDir();
                    if (!tmp.isDirectory()) {
                        Toast.makeText(this, "Terminal environment not ready yet", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String safeExt = entry.name.endsWith(".py") ? ".py" : ".sh";
                    File execFile = new File(tmp, ".vault_exec_" + UUID.randomUUID().toString().substring(0, 8) + safeExt);
                    StudioBridgeSupport.writeFile(execFile, entry.secretValue.getBytes(StandardCharsets.UTF_8), 0700);
                    String runner = safeExt.equals(".py") ? "python3" : "bash";
                    String cmd = runner + " \"" + execFile.getAbsolutePath() + "\"; rm -f \"" + execFile.getAbsolutePath() + "\"";
                    Activity attached = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
                    if (attached instanceof com.termux.app.TermuxActivity) {
                        com.termux.terminal.TerminalSession s = ((com.termux.app.TermuxActivity) attached).getCurrentSession();
                        if (s != null && s.isRunning()) {
                            s.write(cmd + "\r");
                            Toast.makeText(this, "Running '" + entry.name + "' in terminal\u2026", Toast.LENGTH_SHORT).show();
                            finish();
                            return;
                        }
                    }
                    StudioPrefsManager.sPendingTerminalCommand = cmd;
                    Toast.makeText(this, "Running '" + entry.name + "' in terminal\u2026", Toast.LENGTH_SHORT).show();
                    finish();
                } catch (Throwable t) {
                    Toast.makeText(this, "Failed executing script: " + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            },
            null
        );
    }

    /* ------------------------------------------------------------------------------------ */
    /* Add / Edit / Import File Flows                                                       */
    /* ------------------------------------------------------------------------------------ */

    private void showAddEntryDialog() {
        final NativeSecretSafeStore.EntryType defaultType = typeForCurrentFolder();
        final NativeSecretSafeStore.EntryType[] chosenType = {defaultType};

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        // Type selector row if at root
        if (mCurrentFolder == null) {
            TextView typeLbl = new TextView(this);
            typeLbl.setText("Category:");
            typeLbl.setTextColor(COLOR_TEXT_SECONDARY);
            typeLbl.setTextSize(12f);
            box.addView(typeLbl);

            LinearLayout chipsRow1 = new LinearLayout(this);
            chipsRow1.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout chipsRow2 = new LinearLayout(this);
            chipsRow2.setOrientation(LinearLayout.HORIZONTAL);
            chipsRow2.setPadding(0, dp(4), 0, dp(8));

            NativeSecretSafeStore.EntryType[] allTypes = NativeSecretSafeStore.EntryType.values();
            final Button[] typeButtons = new Button[allTypes.length];
            for (int i = 0; i < allTypes.length; i++) {
                final int idx = i;
                final NativeSecretSafeStore.EntryType t = allTypes[i];
                Button tb = createSmallChip(t.defaultFolder());
                typeButtons[i] = tb;
                tb.setOnClickListener(v -> {
                    chosenType[0] = t;
                    for (int j = 0; j < typeButtons.length; j++) {
                        styleSmallChip(typeButtons[j], j == idx);
                    }
                });
                if (i < 3) chipsRow1.addView(tb);
                else chipsRow2.addView(tb);
            }
            for (int j = 0; j < allTypes.length; j++) {
                styleSmallChip(typeButtons[j], allTypes[j] == defaultType);
            }
            box.addView(chipsRow1);
            box.addView(chipsRow2);
        }

        EditText nameInput = createDialogInput("Name (e.g. OpenAI API Key, deploy.sh, sudo)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText pathInput = createDialogInput("Optional File Path or Prompt Match (e.g. ~/deploy.sh or user@host)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText valueInput = createDialogInput("Secret / Key / PIN / Script content",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        valueInput.setMinLines(3);
        valueInput.setMaxLines(7);

        box.addView(nameInput);
        box.addView(pathInput);
        box.addView(valueInput);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Add to Secret Vault")
            .setView(box)
            .setPositiveButton("Encrypt & Save", (d, w) -> {
                String name = nameInput.getText().toString().trim();
                String pathOrCtx = pathInput.getText().toString().trim();
                String val = valueInput.getText().toString();
                if (name.isEmpty() || val.isEmpty()) {
                    Toast.makeText(this, "Enter both a name and content", Toast.LENGTH_SHORT).show();
                    return;
                }
                NativeSecretSafeStore.EntryType t = chosenType[0];
                String folder = mCurrentFolder != null ? mCurrentFolder : t.defaultFolder();
                String filePath = pathOrCtx.contains("/") || pathOrCtx.startsWith("~") || pathOrCtx.startsWith("vault://")
                    ? pathOrCtx : "vault://" + folder + "/" + name;
                String ctx = pathOrCtx.isEmpty() ? name.toLowerCase(Locale.ROOT) : pathOrCtx;

                NativeSecretSafeStore.SafeEntry entry = new NativeSecretSafeStore.SafeEntry(
                    UUID.randomUUID().toString(), t, name, val, ctx,
                    NativeSecretSafeStore.sha256Short(val), System.currentTimeMillis(),
                    folder, filePath, t == NativeSecretSafeStore.EntryType.SCRIPT ? "text/x-shellscript" : "text/plain",
                    false, true, "", "", "");
                NativeSecretSafeStore.upsertEntry(this, entry);
                refreshHeaderAndContent();
                Toast.makeText(this, "Encrypted & saved '" + name + "'", Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    private void showEditEntryDialog(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        EditText nameInput = createDialogInput("Name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        nameInput.setText(entry.name);
        EditText pathInput = createDialogInput("File Path", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        pathInput.setText(entry.getDisplayPath());
        EditText valInput = createDialogInput("Content", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        valInput.setText(entry.secretValue);
        valInput.setMinLines(4);
        valInput.setMaxLines(10);

        box.addView(nameInput);
        box.addView(pathInput);
        box.addView(valInput);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Edit '" + entry.name + "'")
            .setView(box)
            .setPositiveButton("Save", (d, w) -> {
                String newName = nameInput.getText().toString().trim();
                String newPath = pathInput.getText().toString().trim();
                String newVal = valInput.getText().toString();
                if (newName.isEmpty()) newName = entry.name;
                NativeSecretSafeStore.SafeEntry updated = new NativeSecretSafeStore.SafeEntry(
                    entry.id, entry.type, newName, newVal, entry.contextKey,
                    NativeSecretSafeStore.sha256Short(newVal), System.currentTimeMillis(),
                    entry.folder, newPath.isEmpty() ? entry.filePath : newPath,
                    entry.mimeType, entry.isBinary, entry.useMasterPin,
                    entry.customPinHash, entry.customPinSalt, entry.customPinAlgo);
                NativeSecretSafeStore.upsertEntry(this, updated);
                refreshHeaderAndContent();
                Toast.makeText(this, "Saved '" + newName + "'", Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    private void showImportFileOptionsDialog() {
        String[] options = {
            "Pick File from Device Storage",
            "Import File from Termux Path (~/)",
            "Create Custom Folder"
        };
        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Import or Organize")
            .setItems(options, (d, which) -> {
                if (which == 0) {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    try {
                        mImportFileLauncher.launch(intent);
                    } catch (ActivityNotFoundException e) {
                        Toast.makeText(this, "No document picker available", Toast.LENGTH_SHORT).show();
                    }
                } else if (which == 1) {
                    showImportTermuxPathDialog();
                } else {
                    showCreateCustomFolderDialog();
                }
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    private void showCreateCustomFolderDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));
        EditText nameInput = createDialogInput("Folder name (e.g. Cloud Servers, SSH Keys)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        box.addView(nameInput);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("New Vault Folder")
            .setView(box)
            .setPositiveButton("Create", (d, w) -> {
                String folder = nameInput.getText().toString().trim();
                if (NativeSecretSafeStore.addCustomFolder(this, folder)) {
                    mCurrentFolder = null;
                    refreshHeaderAndContent();
                    Toast.makeText(this, "Created folder '" + folder + "'", Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    private void showMoveToFolderDialog(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        List<String> folders = NativeSecretSafeStore.listFolders(this);
        String[] items = folders.toArray(new String[0]);
        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Move '" + entry.name + "' to Folder")
            .setItems(items, (d, which) -> {
                String target = items[which];
                if (NativeSecretSafeStore.moveEntryToFolder(this, entry.id, target)) {
                    refreshHeaderAndContent();
                    Toast.makeText(this, "Moved to '" + target + "'", Toast.LENGTH_SHORT).show();
                }
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    /**
     * Curved Material 3 Cryptographic Secret Generator: generates high-entropy Passwords,
     * Numeric PINs, API Tokens, or 256-bit Hex Encryption Keys via SecureRandom and saves in 1 tap.
     */
    private void showSecretGeneratorDialog() {
        final int[] mode = {0}; // 0=Password, 1=PIN, 2=API Token, 3=256-bit Hex Key
        final String[] currentValue = {NativeSecretSafeStore.generateStrongPassword(20, true)};

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(6));

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setPadding(0, 0, 0, dp(10));
        String[] modeLabels = {"Password", "PIN", "API Key", "256-bit Key"};
        Button[] modeBtns = new Button[modeLabels.length];

        TextView previewTv = new TextView(this);
        previewTv.setTypeface(Typeface.MONOSPACE);
        previewTv.setTextSize(13.5f);
        previewTv.setTextColor(COLOR_TEXT_PRIMARY);
        previewTv.setPadding(dp(14), dp(14), dp(14), dp(14));
        GradientDrawable prevBg = new GradientDrawable();
        prevBg.setColor(COLOR_BG);
        prevBg.setCornerRadius(dp(18));
        prevBg.setStroke(dp(1), COLOR_BORDER);
        previewTv.setBackground(prevBg);
        previewTv.setText(currentValue[0]);

        EditText nameInput = createDialogInput("Label to save (e.g. Production DB, Stripe Key)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        Runnable regenerate = () -> {
            if (mode[0] == 0) {
                currentValue[0] = NativeSecretSafeStore.generateStrongPassword(20, true);
            } else if (mode[0] == 1) {
                currentValue[0] = NativeSecretSafeStore.generateNumericPin(6);
            } else if (mode[0] == 2) {
                currentValue[0] = NativeSecretSafeStore.generateApiToken("ts_live_", 36);
            } else {
                currentValue[0] = NativeSecretSafeStore.generateEncryptionKeyHex(256);
            }
            previewTv.setText(currentValue[0]);
        };

        for (int i = 0; i < modeLabels.length; i++) {
            final int idx = i;
            Button mb = createSmallChip(modeLabels[i]);
            modeBtns[i] = mb;
            styleSmallChip(mb, i == 0);
            mb.setOnClickListener(v -> {
                mode[0] = idx;
                for (int j = 0; j < modeBtns.length; j++) styleSmallChip(modeBtns[j], j == idx);
                regenerate.run();
            });
            modeRow.addView(mb);
        }
        box.addView(modeRow);
        box.addView(previewTv);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        actionRow.setPadding(0, dp(10), 0, dp(10));
        Button regenBtn = createSmallChip("Regenerate");
        Button copyBtn = createSmallChip("Copy (45s)");
        regenBtn.setOnClickListener(v -> regenerate.run());
        copyBtn.setOnClickListener(v -> copySecretWithAutoClear(modeLabels[mode[0]], currentValue[0]));
        actionRow.addView(regenBtn);
        actionRow.addView(copyBtn);
        box.addView(actionRow);
        box.addView(nameInput);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Cryptographic Generator")
            .setView(box)
            .setPositiveButton("Save to Vault", (d, w) -> {
                String label = nameInput.getText().toString().trim();
                NativeSecretSafeStore.EntryType t;
                if (mode[0] == 0) t = NativeSecretSafeStore.EntryType.PASSWORD;
                else if (mode[0] == 1) t = NativeSecretSafeStore.EntryType.PIN;
                else if (mode[0] == 2) t = NativeSecretSafeStore.EntryType.API_KEY;
                else t = NativeSecretSafeStore.EntryType.KEY;
                if (label.isEmpty()) label = "Generated " + modeLabels[mode[0]];
                String folder = mCurrentFolder != null ? mCurrentFolder : t.defaultFolder();
                NativeSecretSafeStore.SafeEntry entry = new NativeSecretSafeStore.SafeEntry(
                    UUID.randomUUID().toString(), t, label, currentValue[0],
                    label.toLowerCase(Locale.ROOT), NativeSecretSafeStore.sha256Short(currentValue[0]),
                    System.currentTimeMillis(), folder, "vault://" + folder + "/" + label,
                    "text/plain", false, true, "", "", "");
                NativeSecretSafeStore.upsertEntry(this, entry);
                refreshHeaderAndContent();
                Toast.makeText(this, "Saved '" + label + "' to " + folder, Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Close", null);
        AlertDialog dlg = b.create();
        if (dlg.getWindow() != null) dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dlg.show();
        StudioDialogHelper.styleCreatedDialog(this, dlg);
    }

    private void showImportTermuxPathDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));
        EditText pathInput = createDialogInput("~/script.sh or /path/to/file",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.addView(pathInput);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Import Local Termux File")
            .setView(box)
            .setPositiveButton("Import & Lock", (d, w) -> {
                String raw = pathInput.getText().toString().trim();
                if (raw.isEmpty()) return;
                String resolved = raw.startsWith("~/")
                    ? TermuxConstants.TERMUX_HOME_DIR_PATH + raw.substring(1) : raw;
                File f = new File(resolved);
                if (!f.isFile()) {
                    Toast.makeText(this, "File not found: " + raw, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (f.length() > MAX_IMPORT_BYTES) {
                    Toast.makeText(this, "File exceeds 2 MB vault limit", Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    byte[] bytes = readAllBytes(new java.io.FileInputStream(f), MAX_IMPORT_BYTES);
                    saveImportedBytes(f.getName(), raw, bytes, null);
                } catch (Throwable t) {
                    Toast.makeText(this, "Import failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    private void handleImportPickedFile(@NonNull Uri uri) {
        try {
            String displayName = queryDisplayName(uri);
            String mime = getContentResolver().getType(uri);
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is == null) return;
                byte[] bytes = readAllBytes(is, MAX_IMPORT_BYTES + 1);
                if (bytes.length > MAX_IMPORT_BYTES) {
                    Toast.makeText(this, "File exceeds 2 MB vault limit", Toast.LENGTH_LONG).show();
                    return;
                }
                saveImportedBytes(displayName, "vault://" + NativeSecretSafeStore.FOLDER_FILES + "/" + displayName, bytes, mime);
            }
        } catch (Throwable t) {
            Toast.makeText(this, "Import failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void saveImportedBytes(@NonNull String fileName,
                                   @NonNull String originalPath,
                                   @NonNull byte[] bytes,
                                   @Nullable String mime) {
        boolean isScript = fileName.endsWith(".sh") || fileName.endsWith(".py")
            || fileName.endsWith(".bash") || fileName.endsWith(".zsh");
        boolean isBinary = !isLikelyUtf8Text(bytes);
        String storedVal = isBinary
            ? Base64.encodeToString(bytes, Base64.NO_WRAP)
            : new String(bytes, StandardCharsets.UTF_8);

        NativeSecretSafeStore.EntryType type = isScript
            ? NativeSecretSafeStore.EntryType.SCRIPT
            : NativeSecretSafeStore.EntryType.FILE;
        String folder = mCurrentFolder != null ? mCurrentFolder : type.defaultFolder();

        NativeSecretSafeDialog.promptChoosePinModeForVaultFile(this, fileName, (useMaster, customPin) -> {
            NativeSecretSafeStore.SafeEntry entry = new NativeSecretSafeStore.SafeEntry(
                UUID.randomUUID().toString(), type, fileName, storedVal, originalPath,
                NativeSecretSafeStore.sha256Short(storedVal), System.currentTimeMillis(),
                folder, originalPath, mime != null ? mime : (isBinary ? "application/octet-stream" : "text/plain"),
                isBinary, true, "", "", "");
            NativeSecretSafeStore.upsertEntry(this, entry);
            if (!useMaster && customPin != null) {
                NativeSecretSafeStore.setEntryCustomPin(this, entry.id, customPin);
            }
            refreshHeaderAndContent();
            Toast.makeText(this, "Locked '" + fileName + "' in " + folder, Toast.LENGTH_LONG).show();
        });
    }

    /* ------------------------------------------------------------------------------------ */
    /* Encrypted Backup Export & Restore (.tsvault)                                         */
    /* ------------------------------------------------------------------------------------ */

    private void showBackupRestoreDialog() {
        String[] actions = {
            "Export Encrypted Backup (.tsvault)",
            "Restore from Encrypted Backup (.tsvault)"
        };
        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Encrypted Vault Backup")
            .setItems(actions, (d, which) -> {
                if (which == 0) promptBackupPinAndExport();
                else launchRestorePicker();
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    private void promptBackupPinAndExport() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        TextView msg = new TextView(this);
        msg.setText("Set a Backup PIN (4\u201316 characters) to encrypt your portable .tsvault backup with PBKDF2-HMAC-SHA512 + AES-256-GCM:");
        msg.setTextColor(COLOR_TEXT_SECONDARY);
        msg.setTextSize(12.5f);
        msg.setPadding(0, 0, 0, dp(8));
        box.addView(msg);

        EditText p1 = createDialogInput("Backup PIN (4\u201316 chars)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        p1.setFilters(new InputFilter[] { new InputFilter.LengthFilter(16) });
        EditText p2 = createDialogInput("Confirm Backup PIN",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        p2.setFilters(new InputFilter[] { new InputFilter.LengthFilter(16) });
        box.addView(p1);
        box.addView(p2);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Set Backup Encryption PIN")
            .setView(box)
            .setPositiveButton("Choose Save Location", null)
            .setNegativeButton("Cancel", null);
        AlertDialog dlg = b.create();
        if (dlg.getWindow() != null) dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dlg.show();
        StudioDialogHelper.styleCreatedDialog(this, dlg);

        Button ok = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        if (ok != null) {
            ok.setOnClickListener(v -> {
                String s1 = p1.getText().toString().trim();
                String s2 = p2.getText().toString().trim();
                if (s1.length() < 4) {
                    Toast.makeText(this, "Backup PIN must be at least 4 characters", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!s1.equals(s2)) {
                    Toast.makeText(this, "Backup PINs do not match", Toast.LENGTH_SHORT).show();
                    return;
                }
                mPendingBackupPin = s1;
                dlg.dismiss();
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date());
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("application/octet-stream");
                intent.putExtra(Intent.EXTRA_TITLE, "termux-studio-vault-" + stamp + ".tsvault");
                try {
                    mBackupCreateLauncher.launch(intent);
                } catch (ActivityNotFoundException e) {
                    mPendingBackupPin = null;
                    Toast.makeText(this, "No document saver available", Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    private void writeEncryptedBackupToUri(@NonNull Uri uri, @NonNull String backupPin) {
        byte[] encrypted = NativeSecretSafeStore.exportEncryptedBackup(this, backupPin);
        if (encrypted == null) {
            Toast.makeText(this, "Failed creating encrypted backup", Toast.LENGTH_LONG).show();
            return;
        }
        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
            if (os != null) {
                os.write(encrypted);
                os.flush();
                Toast.makeText(this, "Encrypted Vault backup saved (" + formatByteSize(encrypted.length) + ")",
                    Toast.LENGTH_LONG).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "Save failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void launchRestorePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            mBackupRestoreLauncher.launch(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "No document picker available", Toast.LENGTH_SHORT).show();
        }
    }

    private void promptRestorePinForUri(@NonNull Uri uri) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));
        EditText pinInput = createDialogInput("Enter Backup PIN",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(pinInput);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Decrypt & Restore Vault Backup")
            .setView(box)
            .setPositiveButton("Restore", (d, w) -> {
                String pin = pinInput.getText().toString().trim();
                try (InputStream is = getContentResolver().openInputStream(uri)) {
                    if (is == null) return;
                    byte[] data = readAllBytes(is, 8 * 1024 * 1024);
                    int count = NativeSecretSafeStore.importEncryptedBackup(this, data, pin, true);
                    if (count < 0) {
                        Toast.makeText(this, "Incorrect Backup PIN or invalid .tsvault file", Toast.LENGTH_LONG).show();
                    } else {
                        refreshHeaderAndContent();
                        Toast.makeText(this, "Restored " + count + " vault items", Toast.LENGTH_LONG).show();
                    }
                } catch (Throwable t) {
                    Toast.makeText(this, "Restore failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
                }
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    private void launchExportEntry(@NonNull NativeSecretSafeStore.SafeEntry entry) {
        mPendingExportEntry = entry;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(entry.mimeType != null && !entry.mimeType.isEmpty() ? entry.mimeType : "application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, entry.name);
        try {
            mExportEntryLauncher.launch(intent);
        } catch (ActivityNotFoundException e) {
            mPendingExportEntry = null;
            Toast.makeText(this, "No document saver available", Toast.LENGTH_SHORT).show();
        }
    }

    private void exportEntryToUri(@NonNull Uri uri, @NonNull NativeSecretSafeStore.SafeEntry entry) {
        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
            if (os != null) {
                os.write(NativeSecretSafeStore.decodeEntryBytes(entry));
                os.flush();
                Toast.makeText(this, "Exported '" + entry.name + "'", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "Export failed: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* Vault Security, -v Flag Commands, AI Backup Passcode & Armed Panic Self-Destruct     */
    /* ------------------------------------------------------------------------------------ */

    private void showPreferredCommandsDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        TextView hint = new TextView(this);
        hint.setText("Comma-separated terminal commands supporting the -v vault flag (e.g. \"nano notes.txt -v\", \"vim run.sh -v\"):");
        hint.setTextColor(COLOR_TEXT_SECONDARY);
        hint.setTextSize(12f);
        hint.setPadding(0, 0, 0, dp(8));
        box.addView(hint);

        EditText input = createDialogInput("nano,vim,vi,micro,nvim,sh,bash,python3",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setText(NativeSecretSafeStore.getVaultFlagCommandsCsv(this));
        box.addView(input);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Vault -v Flag Commands")
            .setView(box)
            .setPositiveButton("Save", (d, w) -> {
                NativeSecretSafeStore.setVaultFlagCommandsCsv(this, input.getText().toString());
                refreshFlagChips();
                Toast.makeText(this, "Updated -v vault commands", Toast.LENGTH_SHORT).show();
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    private void showVaultSecurityDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(12));
        sv.addView(box);

        // 1. Lock & Encryption Card
        LinearLayout encCard = createSecurityGroupCard();
        SwitchCompat encSwitch = addSecuritySwitchRow(encCard,
            "Hardware Encryption (AES-256-GCM)",
            NativeSecretSafeStore.getHardwareBackendName(this) + " + HKDF-SHA512",
            NativeSecretSafeStore.isEncryptionEnabled(this));

        SwitchCompat pinSwitch = addSecuritySwitchRow(encCard,
            "Master PIN & Biometric Lock",
            "Required to open vault, auto-fill secrets & run -v vault files",
            NativeSecretSafeStore.isPinLockEnabled(this));

        Button changePinBtn = createSmallChip(NativeSecretSafeStore.hasSafePin(this) ? "Change PIN" : "Set PIN");
        Button rekeyBtn = createSmallChip("Rotate Key");
        Button lockNowBtn = createSmallChip("Lock Now");
        Button clearClipBtn = createSmallChip("Clear Clip");
        LinearLayout keyBtns = new LinearLayout(this);
        keyBtns.setOrientation(LinearLayout.HORIZONTAL);
        keyBtns.setPadding(0, dp(6), 0, dp(2));
        keyBtns.addView(changePinBtn);
        keyBtns.addView(rekeyBtn);
        keyBtns.addView(lockNowBtn);
        encCard.addView(keyBtns);

        LinearLayout clipRow = new LinearLayout(this);
        clipRow.setOrientation(LinearLayout.HORIZONTAL);
        clipRow.setPadding(0, dp(6), 0, 0);
        clipRow.addView(clearClipBtn);
        encCard.addView(clipRow);
        box.addView(encCard);

        // 2. Terminal -v Integration Card
        LinearLayout cliCard = createSecurityGroupCard();
        SwitchCompat flagSwitch = addSecuritySwitchRow(cliCard,
            "Terminal -v Vault Flag",
            "Commands: " + NativeSecretSafeStore.getVaultFlagCommandsCsv(this),
            NativeSecretSafeStore.isVaultFlagEnabled(this));
        Button editCmdsBtn = createSmallChip("Edit Preferred Commands");
        cliCard.addView(editCmdsBtn);
        box.addView(cliCard);

        // 3. AI Wake Words Card (Recovery & Manually-Armed Panic Self-Destruct)
        LinearLayout wakeCard = createSecurityGroupCard();
        TextView aiRecTitle = new TextView(this);
        aiRecTitle.setText("AI Backup Passcode (Recovery)");
        aiRecTitle.setTextColor(COLOR_TEXT_PRIMARY);
        aiRecTitle.setTextSize(13.5f);
        aiRecTitle.setTypeface(Typeface.DEFAULT_BOLD);
        wakeCard.addView(aiRecTitle);

        TextView aiRecSub = new TextView(this);
        aiRecSub.setText(NativeSecretSafeStore.hasAiRecoveryWakeWord(this)
            ? "Configured \u00b7 Typing in AI chatbox removes PIN & biometric locks."
            : "Not set \u00b7 Secret phrase for AI chatbox lock recovery.");
        aiRecSub.setTextColor(COLOR_TEXT_SECONDARY);
        aiRecSub.setTextSize(11.5f);
        aiRecSub.setPadding(0, dp(2), 0, dp(6));
        wakeCard.addView(aiRecSub);

        LinearLayout recRow = new LinearLayout(this);
        recRow.setOrientation(LinearLayout.HORIZONTAL);
        Button setRecBtn = createSmallChip(NativeSecretSafeStore.hasAiRecoveryWakeWord(this) ? "Change Passcode" : "Set AI Passcode");
        Button clearRecBtn = createSmallChip("Clear");
        recRow.addView(setRecBtn);
        if (NativeSecretSafeStore.hasAiRecoveryWakeWord(this)) recRow.addView(clearRecBtn);
        wakeCard.addView(recRow);

        View div2 = new View(this);
        div2.setBackgroundColor(COLOR_BORDER);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        divLp.setMargins(0, dp(10), 0, dp(10));
        wakeCard.addView(div2, divLp);

        TextView panicTitle = new TextView(this);
        panicTitle.setText("Panic Self-Destruct Wake Word");
        panicTitle.setTextColor(COLOR_DANGER);
        panicTitle.setTextSize(13.5f);
        panicTitle.setTypeface(Typeface.DEFAULT_BOLD);
        wakeCard.addView(panicTitle);

        TextView panicSub = new TextView(this);
        panicSub.setText(NativeSecretSafeStore.hasAiPanicWakeWord(this)
            ? "Configured \u00b7 Must be manually ARMED below to shred vault from AI chatbox."
            : "Not set \u00b7 Separate wake word for permanent vault self-destruct.");
        panicSub.setTextColor(COLOR_TEXT_SECONDARY);
        panicSub.setTextSize(11.5f);
        panicSub.setPadding(0, dp(2), 0, dp(6));
        wakeCard.addView(panicSub);

        LinearLayout panicRow = new LinearLayout(this);
        panicRow.setOrientation(LinearLayout.HORIZONTAL);
        Button setPanicBtn = createSmallChip(NativeSecretSafeStore.hasAiPanicWakeWord(this) ? "Change Panic Word" : "Set Panic Word");
        Button clearPanicBtn = createSmallChip("Clear");
        panicRow.addView(setPanicBtn);
        if (NativeSecretSafeStore.hasAiPanicWakeWord(this)) panicRow.addView(clearPanicBtn);
        wakeCard.addView(panicRow);

        SwitchCompat armPanicSwitch = addSecuritySwitchRow(wakeCard,
            "ARM Panic Self-Destruct",
            "OFF by default \u00b7 Manually arm to enable AI chatbox self-destruct",
            NativeSecretSafeStore.isPanicSelfDestructArmed(this));
        armPanicSwitch.setEnabled(NativeSecretSafeStore.hasAiPanicWakeWord(this));
        box.addView(wakeCard);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle("Vault Security")
            .setView(sv)
            .setPositiveButton("Done", (d, w) -> refreshHeaderAndContent());
        AlertDialog dlg = b.create();
        if (dlg.getWindow() != null) dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dlg.show();
        StudioDialogHelper.styleCreatedDialog(this, dlg);

        lockNowBtn.setOnClickListener(v -> {
            dlg.dismiss();
            lockVaultNow();
        });
        clearClipBtn.setOnClickListener(v -> {
            clearClipboardIfMatches(null);
            Toast.makeText(this, "Clipboard cleared", Toast.LENGTH_SHORT).show();
        });

        encSwitch.setOnCheckedChangeListener((v, checked) -> {
            NativeSecretSafeStore.setEncryptionEnabled(this, checked);
            pinSwitch.setChecked(NativeSecretSafeStore.isPinLockEnabled(this));
            refreshHeaderAndContent();
        });

        pinSwitch.setOnCheckedChangeListener((v, checked) -> {
            if (checked) {
                if (!NativeSecretSafeStore.hasSafePin(this)) {
                    NativeSecretSafeDialog.promptSetMasterPin(this, false, false,
                        this::refreshHeaderAndContent,
                        () -> pinSwitch.setChecked(false));
                } else {
                    NativeSecretSafeStore.setEncryptionEnabled(this, true);
                    NativeSecretSafeStore.setPinLockEnabled(this, true);
                    encSwitch.setChecked(true);
                    refreshHeaderAndContent();
                }
            } else {
                NativeSecretSafeDialog.authenticateForSafe(this, "Disable Master PIN Lock",
                    "Verify current PIN or Biometrics",
                    () -> {
                        NativeSecretSafeStore.setPinLockEnabled(this, false);
                        refreshHeaderAndContent();
                    },
                    () -> pinSwitch.setChecked(true));
            }
        });

        changePinBtn.setOnClickListener(v -> {
            dlg.dismiss();
            if (NativeSecretSafeStore.hasSafePin(this)) {
                NativeSecretSafeDialog.authenticateForSafe(this, "Change Master PIN",
                    "Verify current PIN or Biometrics first",
                    () -> NativeSecretSafeDialog.promptSetMasterPin(this, false, true, this::refreshHeaderAndContent, null),
                    null);
            } else {
                NativeSecretSafeDialog.promptSetMasterPin(this, false, false, this::refreshHeaderAndContent, null);
            }
        });

        rekeyBtn.setOnClickListener(v -> {
            boolean ok = NativeSecretSafeStore.reEncryptAllNow(this);
            Toast.makeText(this, ok ? "Rotated 256-bit DEK & HKDF-SHA512 subkeys" : "Key rotation failed",
                Toast.LENGTH_SHORT).show();
            refreshHeaderAndContent();
        });

        flagSwitch.setOnCheckedChangeListener((v, checked) -> {
            NativeSecretSafeStore.setVaultFlagEnabled(this, checked);
            refreshFlagChips();
        });

        editCmdsBtn.setOnClickListener(v -> {
            dlg.dismiss();
            showPreferredCommandsDialog();
        });

        setRecBtn.setOnClickListener(v -> {
            dlg.dismiss();
            promptWakeWordSetup(false);
        });

        clearRecBtn.setOnClickListener(v -> {
            NativeSecretSafeStore.clearAiRecoveryWakeWord(this);
            Toast.makeText(this, "AI Backup Passcode cleared", Toast.LENGTH_SHORT).show();
            dlg.dismiss();
            showVaultSecurityDialog();
        });

        setPanicBtn.setOnClickListener(v -> {
            dlg.dismiss();
            promptWakeWordSetup(true);
        });

        clearPanicBtn.setOnClickListener(v -> {
            NativeSecretSafeStore.clearAiPanicWakeWord(this);
            Toast.makeText(this, "Panic wake word cleared & disarmed", Toast.LENGTH_SHORT).show();
            dlg.dismiss();
            refreshHeaderAndContent();
        });

        armPanicSwitch.setOnCheckedChangeListener((v, checked) -> {
            if (checked) {
                if (!NativeSecretSafeStore.hasAiPanicWakeWord(this)) {
                    armPanicSwitch.setChecked(false);
                    Toast.makeText(this, "Set a Panic Wake Word first", Toast.LENGTH_SHORT).show();
                    return;
                }
                NativeSecretSafeStore.setPanicSelfDestructArmed(this, true);
                Toast.makeText(this, "PANIC SELF-DESTRUCT ARMED", Toast.LENGTH_LONG).show();
            } else {
                NativeSecretSafeStore.setPanicSelfDestructArmed(this, false);
                Toast.makeText(this, "Panic self-destruct disarmed", Toast.LENGTH_SHORT).show();
            }
            refreshHeaderAndContent();
        });
    }

    private void promptWakeWordSetup(boolean isPanic) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));

        TextView desc = new TextView(this);
        desc.setText(isPanic
            ? "Enter a Panic Self-Destruct wake word (min 3 chars). Must be distinct from your AI Backup Passcode. It remains DISARMED until you manually toggle ARM."
            : "Enter an AI Backup Passcode wake word (min 3 chars). Typing it into the Atlas AI chatbox removes your Vault PIN, biometric lock, and App Lock.");
        desc.setTextColor(COLOR_TEXT_SECONDARY);
        desc.setTextSize(12f);
        desc.setPadding(0, 0, 0, dp(8));
        box.addView(desc);

        EditText w1 = createDialogInput(isPanic ? "Panic wake word" : "AI backup passcode",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText w2 = createDialogInput("Confirm wake word",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.addView(w1);
        box.addView(w2);

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(this);
        b.setTitle(isPanic ? "Set Panic Self-Destruct Wake Word" : "Set AI Backup Passcode")
            .setView(box)
            .setPositiveButton("Save", (d, w) -> {
                String s1 = w1.getText().toString().trim();
                String s2 = w2.getText().toString().trim();
                if (s1.length() < 3) {
                    Toast.makeText(this, "Wake word must be at least 3 characters", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!s1.equals(s2)) {
                    Toast.makeText(this, "Entries do not match", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (isPanic && NativeSecretSafeStore.matchesAiRecoveryWakeWord(this, s1)) {
                    Toast.makeText(this, "Panic wake word must differ from AI Backup Passcode", Toast.LENGTH_LONG).show();
                    return;
                }
                if (!isPanic && NativeSecretSafeStore.hasAiPanicWakeWord(this)) {
                    // Prevent collision if panic phrase matches
                    boolean wasArmed = NativeSecretSafeStore.isPanicSelfDestructArmed(this);
                    if (!wasArmed) NativeSecretSafeStore.setPanicSelfDestructArmed(this, true);
                    boolean collides = NativeSecretSafeStore.matchesArmedPanicWakeWord(this, s1);
                    if (!wasArmed) NativeSecretSafeStore.setPanicSelfDestructArmed(this, false);
                    if (collides) {
                        Toast.makeText(this, "AI Backup Passcode must differ from Panic Wake Word", Toast.LENGTH_LONG).show();
                        return;
                    }
                }
                boolean ok = isPanic
                    ? NativeSecretSafeStore.setAiPanicWakeWord(this, s1)
                    : NativeSecretSafeStore.setAiRecoveryWakeWord(this, s1);
                Toast.makeText(this, ok
                    ? (isPanic ? "Panic wake word saved (disarmed — arm manually in Security)" : "AI Backup Passcode saved")
                    : "Failed saving wake word", Toast.LENGTH_LONG).show();
                showVaultSecurityDialog();
            })
            .setNegativeButton("Cancel", null);
        StudioDialogHelper.showThemedDialog(b);
    }

    @NonNull
    private LinearLayout createSecurityGroupCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), COLOR_BORDER);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(10));
        card.setLayoutParams(lp);
        return card;
    }

    @NonNull
    private SwitchCompat addSecuritySwitchRow(@NonNull LinearLayout parent,
                                              @NonNull String title,
                                              @NonNull String summary,
                                              boolean checked) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(COLOR_TEXT_PRIMARY);
        t.setTextSize(13.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(t);

        TextView s = new TextView(this);
        s.setText(summary);
        s.setTextColor(COLOR_TEXT_SECONDARY);
        s.setTextSize(11f);
        col.addView(s);
        row.addView(col);

        SwitchCompat sw = new SwitchCompat(this);
        sw.setChecked(checked);
        row.addView(sw);
        parent.addView(row);
        return sw;
    }

    /* ------------------------------------------------------------------------------------ */
    /* Utility Helpers                                                                      */
    /* ------------------------------------------------------------------------------------ */

    @NonNull
    private NativeSecretSafeStore.EntryType typeForCurrentFolder() {
        if (NativeSecretSafeStore.FOLDER_PASSWORDS.equals(mCurrentFolder)) return NativeSecretSafeStore.EntryType.PASSWORD;
        if (NativeSecretSafeStore.FOLDER_PINS.equals(mCurrentFolder)) return NativeSecretSafeStore.EntryType.PIN;
        if (NativeSecretSafeStore.FOLDER_API_KEYS.equals(mCurrentFolder)) return NativeSecretSafeStore.EntryType.API_KEY;
        if (NativeSecretSafeStore.FOLDER_SCRIPTS.equals(mCurrentFolder)) return NativeSecretSafeStore.EntryType.SCRIPT;
        if (NativeSecretSafeStore.FOLDER_FILES.equals(mCurrentFolder)) return NativeSecretSafeStore.EntryType.FILE;
        return NativeSecretSafeStore.EntryType.KEY;
    }

    @NonNull
    private EditText createDialogInput(@NonNull String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(COLOR_TEXT_SECONDARY);
        et.setTextColor(COLOR_TEXT_PRIMARY);
        et.setTextSize(13.5f);
        et.setInputType(inputType);
        et.setPadding(dp(14), dp(11), dp(14), dp(11));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE_ELEVATED);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), COLOR_BORDER);
        et.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(6));
        et.setLayoutParams(lp);
        return et;
    }

    @NonNull
    private Button createSmallChip(@NonNull String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(11.5f);
        b.setTextColor(COLOR_TEXT_PRIMARY);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        styleSmallChip(b, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(6), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void styleSmallChip(@NonNull Button b, boolean selected) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(selected ? ((mPalette.primary & 0x00FFFFFF) | 0x3A000000) : COLOR_SURFACE_ELEVATED);
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), selected ? mPalette.primary : COLOR_BORDER);
        b.setBackground(bg);
    }

    @NonNull
    private String queryDisplayName(@NonNull Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Throwable ignored) {}
        String seg = uri.getLastPathSegment();
        return (seg != null && !seg.isEmpty()) ? seg : "locked_file_" + System.currentTimeMillis();
    }

    @NonNull
    private static byte[] readAllBytes(@NonNull InputStream is, int maxBytes) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = is.read(buf)) != -1) {
            total += n;
            bos.write(buf, 0, n);
            if (total >= maxBytes) break;
        }
        return bos.toByteArray();
    }

    private static boolean isLikelyUtf8Text(@NonNull byte[] bytes) {
        int check = Math.min(bytes.length, 4096);
        int controlCount = 0;
        for (int i = 0; i < check; i++) {
            int b = bytes[i] & 0xFF;
            if (b == 0) return false;
            if (b < 0x09 || (b > 0x0D && b < 0x20)) controlCount++;
        }
        return check == 0 || (controlCount * 100 / check) < 5;
    }

    @NonNull
    private static String formatDate(long ts) {
        return new SimpleDateFormat("MMM d, HH:mm", Locale.US).format(new Date(ts));
    }

    @NonNull
    private static String formatByteSize(int bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024f);
        return String.format(Locale.US, "%.2f MB", bytes / (1024f * 1024f));
    }

    private int dp(int v) {
        return Math.round(v * mDensity);
    }
}
