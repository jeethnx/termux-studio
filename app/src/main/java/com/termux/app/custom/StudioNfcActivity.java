package com.termux.app.custom;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Full-page Material 3 **NFC &amp; Built-In HCE Emulator Suite** Activity.
 *
 * <p>Dedicated own page (not a popup dialog) providing complete control over:
 * <ul>
 *   <li><b>Built-In NFC HCE Emulator</b> ({@link StudioNfcHceService}): enable/pause, switch
 *       Hybrid / Type-4 NDEF / Custom APDU modes, write Text/URI/Wi-Fi/vCard/MIME/Raw Hex
 *       payloads into the phone's own NFC emulator, mimic scanned tags, program custom APDU
 *       signal mimicry rules, run loopback APDU tests, and inspect live RX/TX signal logs.</li>
 *   <li><b>Physical Tag Scanner &amp; Direct Writer</b>: foreground reader mode, UID/ATQA/SAK/NDEF
 *       inspection, 1-tap Mimic in Emulator, Clone, Memory Dump, NDEF writing, Erase/Lock, and
 *       raw RF/APDU transceive console.</li>
 *   <li><b>Terminal CLI Control &amp; Tag Tasks</b>: ready-to-run {@code studio-nfc} /
 *       {@code nfc-bridge} commands and UID-to-shell automation rules.</li>
 * </ul></p>
 */
public class StudioNfcActivity extends AppCompatActivity implements StudioNfcHardwareEngine.Listener {

    private static final int TAB_EMULATOR = 0;
    private static final int TAB_SCANNER = 1;
    private static final int TAB_TERMINAL = 2;

    private static final int COLOR_BG = 0xFF101318;
    private static final int COLOR_SURFACE = 0xFF1B1E23;
    private static final int COLOR_SURFACE_ELEVATED = 0xFF232830;
    private static final int COLOR_BORDER = 0xFF2D333B;
    private static final int COLOR_TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int COLOR_TEXT_SECONDARY = 0xFF9AA4B2;
    private static final int COLOR_SUCCESS = 0xFF34C759;
    private static final int COLOR_WARNING = 0xFFFFB340;
    private static final int COLOR_DANGER = 0xFFFF453A;

    private StudioNfcHardwareEngine mEngine;
    private StudioThemeEngine.Palette mPalette;
    private float mDensity;

    private int mActiveTab = TAB_EMULATOR;
    private String mEmuWriteKind = "text";
    private String mTagWriteKind = "text";
    private String mRfTech = "AUTO";
    private boolean mReaderToggleEnabled = true;

    private TextView mHeaderBadge;
    private TextView mTabEmuBtn;
    private TextView mTabScanBtn;
    private TextView mTabCliBtn;
    private LinearLayout mContentHost;

    public static void launch(@NonNull Context context) {
        Intent intent = new Intent(context, StudioNfcActivity.class);
        if (!(context instanceof Activity)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        }
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        StudioThemeEngine.applyThemeOverlay(this);
        super.onCreate(savedInstanceState);
        StudioThemeEngine.applySystemBars(this, COLOR_BG);

        mEngine = StudioNfcHardwareEngine.getInstance(this);
        mPalette = StudioThemeEngine.getActivePalette(this);
        mDensity = getResources().getDisplayMetrics().density;

        setContentView(buildRootLayout());
        renderActiveTab();
        StudioFontHelper.applyGlobalFont(this, getWindow().getDecorView());
        mEngine.handleNfcIntent(this, getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (mEngine != null) mEngine.handleNfcIntent(this, intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        StudioThemeEngine.applySystemBars(this, COLOR_BG);
        mPalette = StudioThemeEngine.getActivePalette(this);
        mEngine.addListener(this);
        syncRadioMode();
        updateHeaderBadge();
        renderActiveTab();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mEngine.removeListener(this);
        mEngine.disableForegroundReader(this);
        mEngine.setHcePreferredService(this, false);
    }

    @Override
    public void onNfcOrHardwareUpdated(@Nullable String event) {
        if (isFinishing() || isDestroyed()) return;
        runOnUiThread(() -> {
            updateHeaderBadge();
            renderActiveTab();
        });
    }

    /**
     * Android disables HCE card emulation whenever Foreground Reader Mode is active on the same
     * Activity! Automatically prioritize HCE on Tab 1 and Foreground Reader on Tab 2.
     */
    private void syncRadioMode() {
        if (mActiveTab == TAB_SCANNER && mReaderToggleEnabled) {
            mEngine.setHcePreferredService(this, false);
            mEngine.enableForegroundReader(this);
        } else {
            mEngine.disableForegroundReader(this);
            mEngine.setHcePreferredService(this, mEngine.isHceEnabled());
        }
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Root Material 3 Page Scaffold                                                                */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    private View buildRootLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setFitsSystemWindows(true);

        // Top App Bar
        LinearLayout appBar = new LinearLayout(this);
        appBar.setOrientation(LinearLayout.HORIZONTAL);
        appBar.setGravity(Gravity.CENTER_VERTICAL);
        appBar.setPadding(dp(12), dp(10), dp(14), dp(10));
        appBar.setBackgroundColor(COLOR_BG);

        TextView backBtn = new TextView(this);
        backBtn.setText("←");
        backBtn.setTextSize(20f);
        backBtn.setTextColor(COLOR_TEXT_PRIMARY);
        backBtn.setPadding(dp(8), dp(6), dp(12), dp(6));
        backBtn.setContentDescription("Back");
        backBtn.setOnClickListener(v -> finish());
        appBar.addView(backBtn);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText("NFC & HCE Emulator");
        title.setTextColor(COLOR_TEXT_PRIMARY);
        title.setTextSize(19f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(title);

        mHeaderBadge = new TextView(this);
        mHeaderBadge.setTextSize(11.5f);
        mHeaderBadge.setTextColor(COLOR_TEXT_SECONDARY);
        titleCol.addView(mHeaderBadge);
        appBar.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView sysBtn = makePillButton("NFC Settings", COLOR_SURFACE_ELEVATED, COLOR_TEXT_PRIMARY, v -> {
            try {
                startActivity(new Intent(Settings.ACTION_NFC_SETTINGS));
            } catch (Throwable t) {
                Toast.makeText(this, "NFC settings unavailable on this device", Toast.LENGTH_SHORT).show();
            }
        });
        appBar.addView(sysBtn);
        root.addView(appBar);

        // Segmented Material 3 Tab Bar
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(dp(14), dp(4), dp(14), dp(10));

        mTabEmuBtn = makeTabPill("HCE Emulator", TAB_EMULATOR);
        mTabScanBtn = makeTabPill("Scan & Write", TAB_SCANNER);
        mTabCliBtn = makeTabPill("Terminal & Tasks", TAB_TERMINAL);

        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tabLp.setMargins(dp(3), 0, dp(3), 0);
        tabBar.addView(mTabEmuBtn, tabLp);
        tabBar.addView(mTabScanBtn, tabLp);
        tabBar.addView(mTabCliBtn, tabLp);
        root.addView(tabBar);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        mContentHost = new LinearLayout(this);
        mContentHost.setOrientation(LinearLayout.VERTICAL);
        mContentHost.setPadding(dp(14), dp(4), dp(14), dp(28));
        scroll.addView(mContentHost, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        updateHeaderBadge();
        updateTabStyles();
        return root;
    }

    private TextView makeTabPill(@NonNull String label, int tabIndex) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(12.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(8), dp(10), dp(8), dp(10));
        tv.setSingleLine(true);
        tv.setOnClickListener(v -> {
            mActiveTab = tabIndex;
            updateTabStyles();
            syncRadioMode();
            updateHeaderBadge();
            renderActiveTab();
        });
        return tv;
    }

    private void updateTabStyles() {
        styleTab(mTabEmuBtn, mActiveTab == TAB_EMULATOR);
        styleTab(mTabScanBtn, mActiveTab == TAB_SCANNER);
        styleTab(mTabCliBtn, mActiveTab == TAB_TERMINAL);
    }

    private void styleTab(@Nullable TextView tv, boolean active) {
        if (tv == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        if (active) {
            bg.setColor(mPalette.primary);
            tv.setTextColor(mPalette.onContainer);
        } else {
            bg.setColor(COLOR_SURFACE);
            bg.setStroke(dp(1), COLOR_BORDER);
            tv.setTextColor(COLOR_TEXT_SECONDARY);
        }
        tv.setBackground(bg);
    }

    private void updateHeaderBadge() {
        if (mHeaderBadge == null) return;
        String hw = !mEngine.hasNfcHardware() ? "No NFC Hardware (Loopback Ready)"
            : (mEngine.isNfcEnabled() ? "NFC Radio ON" : "NFC Radio OFF");
        String state = (mActiveTab == TAB_SCANNER && mEngine.isReaderModeActive())
            ? "Scanner Active"
            : (mEngine.isHceEnabled() ? ("HCE Emulating (" + mEngine.getHceMode().toUpperCase(Locale.ROOT) + ")") : "HCE Paused");
        mHeaderBadge.setText(hw + " · " + state);
        mHeaderBadge.setTextColor(mEngine.isHceEnabled() || mEngine.isReaderModeActive() ? COLOR_SUCCESS : COLOR_WARNING);
    }

    private void renderActiveTab() {
        if (mContentHost == null) return;
        mContentHost.removeAllViews();
        if (mActiveTab == TAB_EMULATOR) {
            renderHceEmulatorTab();
        } else if (mActiveTab == TAB_SCANNER) {
            renderScannerWriterTab();
        } else {
            renderTerminalAndTasksTab();
        }
        StudioFontHelper.applyGlobalFont(this, mContentHost);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* TAB 1: Built-In NFC HCE Emulator & APDU Signal Mimicry                                       */
    /* -------------------------------------------------------------------------------------------- */

    private void renderHceEmulatorTab() {
        // 1. Live Emulator Status & Controls Card
        LinearLayout statusCard = makeCard();
        statusCard.addView(makeSectionTitle("Built-In NFC Emulator (HCE)"));

        // Master Enable switch
        LinearLayout enableRow = new LinearLayout(this);
        enableRow.setOrientation(LinearLayout.HORIZONTAL);
        enableRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout enableTextCol = new LinearLayout(this);
        enableTextCol.setOrientation(LinearLayout.VERTICAL);
        TextView enableLbl = new TextView(this);
        enableLbl.setText(mEngine.isHceEnabled() ? "Emulator Active (Broadcasting)" : "Emulator Paused");
        enableLbl.setTextColor(mEngine.isHceEnabled() ? COLOR_SUCCESS : COLOR_TEXT_PRIMARY);
        enableLbl.setTextSize(14.5f);
        enableLbl.setTypeface(Typeface.DEFAULT_BOLD);
        enableTextCol.addView(enableLbl);
        TextView enableSub = new TextView(this);
        enableSub.setText("Hold device back to any NFC reader or phone to emulate Type-4 NDEF or custom APDUs.");
        enableSub.setTextColor(COLOR_TEXT_SECONDARY);
        enableSub.setTextSize(11.5f);
        enableTextCol.addView(enableSub);
        enableRow.addView(enableTextCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        SwitchCompat hceSwitch = new SwitchCompat(this);
        hceSwitch.setChecked(mEngine.isHceEnabled());
        hceSwitch.setOnCheckedChangeListener((btn, checked) -> {
            mEngine.setHceEnabled(checked);
            syncRadioMode();
            updateHeaderBadge();
        });
        enableRow.addView(hceSwitch);
        statusCard.addView(enableRow);

        // Mode chips
        statusCard.addView(makeSubLabel("Emulation Mode"));
        LinearLayout modeRow = makeChipRow();
        String curMode = mEngine.getHceMode();
        modeRow.addView(makeChoiceChip("Hybrid", StudioNfcHardwareEngine.HCE_MODE_HYBRID.equals(curMode),
            v -> mEngine.setHceMode(StudioNfcHardwareEngine.HCE_MODE_HYBRID)));
        modeRow.addView(makeChoiceChip("Type-4 NDEF", StudioNfcHardwareEngine.HCE_MODE_NDEF.equals(curMode),
            v -> mEngine.setHceMode(StudioNfcHardwareEngine.HCE_MODE_NDEF)));
        modeRow.addView(makeChoiceChip("Custom APDU", StudioNfcHardwareEngine.HCE_MODE_APDU.equals(curMode),
            v -> mEngine.setHceMode(StudioNfcHardwareEngine.HCE_MODE_APDU)));
        statusCard.addView(modeRow);

        // External Writable switch
        LinearLayout writeRow = new LinearLayout(this);
        writeRow.setOrientation(LinearLayout.HORIZONTAL);
        writeRow.setGravity(Gravity.CENTER_VERTICAL);
        writeRow.setPadding(0, dp(10), 0, dp(4));
        TextView writableTv = new TextView(this);
        writableTv.setText("Allow external NFC readers to write into emulator (UPDATE BINARY)");
        writableTv.setTextColor(COLOR_TEXT_SECONDARY);
        writableTv.setTextSize(12f);
        writeRow.addView(writableTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        SwitchCompat writableSwitch = new SwitchCompat(this);
        writableSwitch.setChecked(mEngine.isHceWritable());
        writableSwitch.setOnCheckedChangeListener((b, c) -> mEngine.setHceWritable(c));
        writeRow.addView(writableSwitch);
        statusCard.addView(writeRow);

        // Active emulated payload summary box
        byte[] emuBytes = mEngine.getEmulatedNdefBytes();
        TextView payloadBox = makeMonospaceBox(
            "ACTIVE PAYLOAD (" + emuBytes.length + " B):\n" + mEngine.getEmulatedNdefSummary()
                + "\n\nAIDS: D2760000850101 (Type-4 NDEF) · F05445524D5558 (Studio)\n"
                + "HEX: " + StudioNfcHardwareEngine.compactHex(emuBytes, 44)
        );
        statusCard.addView(payloadBox);
        mContentHost.addView(statusCard);

        // 2. Write / Program Built-In Emulator Card
        LinearLayout writerCard = makeCard();
        writerCard.addView(makeSectionTitle("Write to Built-In Emulator"));

        HorizontalScrollView kindScroll = new HorizontalScrollView(this);
        kindScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout kindRow = makeChipRow();
        String[][] emuKinds = {
            {"text", "Text"}, {"uri", "URI / URL"}, {"wifi", "Wi-Fi"},
            {"vcard", "vCard"}, {"mime", "MIME"}, {"raw", "Raw Hex"}
        };
        for (String[] k : emuKinds) {
            kindRow.addView(makeChoiceChip(k[1], k[0].equals(mEmuWriteKind), v -> {
                mEmuWriteKind = k[0];
                renderActiveTab();
            }));
        }
        kindScroll.addView(kindRow);
        writerCard.addView(kindScroll);

        EditText field1 = makeInput(emuHint1(mEmuWriteKind), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        writerCard.addView(field1);
        final EditText field2;
        final EditText field3;
        if ("wifi".equals(mEmuWriteKind) || "mime".equals(mEmuWriteKind) || "vcard".equals(mEmuWriteKind)) {
            field2 = makeInput(emuHint2(mEmuWriteKind), InputType.TYPE_CLASS_TEXT);
            writerCard.addView(field2);
        } else {
            field2 = null;
        }
        if ("vcard".equals(mEmuWriteKind)) {
            field3 = makeInput("Email (optional)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
            writerCard.addView(field3);
        } else {
            field3 = null;
        }

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, dp(10), 0, 0);

        TextView loadBtn = makePillButton("Load into Emulator", mPalette.primary, mPalette.onContainer, v -> {
            String v1 = field1.getText() != null ? field1.getText().toString().trim() : "";
            String v2 = field2 != null && field2.getText() != null ? field2.getText().toString().trim() : "";
            String v3 = field3 != null && field3.getText() != null ? field3.getText().toString().trim() : "";
            StudioUsbOtgBridge.CommandResult res;
            switch (mEmuWriteKind) {
                case "uri": res = mEngine.setEmulatedUri(v1); break;
                case "wifi": res = mEngine.setEmulatedWifi(v1, v2, v2.isEmpty()); break;
                case "vcard": res = mEngine.setEmulatedVcard(v1, v2, v3); break;
                case "mime": res = mEngine.setEmulatedMime(v1, v2); break;
                case "raw": res = mEngine.setEmulatedRawHex(v1); break;
                default: res = mEngine.setEmulatedText(v1); break;
            }
            Toast.makeText(this, res.output, Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = dp(6);
        btnRow.addView(loadBtn, lp1);

        TextView mimicBtn = makePillButton("Mimic Last Scan", COLOR_SURFACE_ELEVATED, COLOR_TEXT_PRIMARY, v -> {
            StudioUsbOtgBridge.CommandResult res = mEngine.mimicLastScannedTag();
            Toast.makeText(this, res.output, Toast.LENGTH_LONG).show();
        });
        btnRow.addView(mimicBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        writerCard.addView(btnRow);
        mContentHost.addView(writerCard);

        // 3. Signal Mimicry (Custom APDU Rules) Card
        LinearLayout rulesCard = makeCard();
        rulesCard.addView(makeSectionTitle("Signal Mimicry · Custom APDU Rules"));
        TextView rulesHelp = new TextView(this);
        rulesHelp.setText("Intercept incoming reader APDUs by exact/prefix hex (or '*' wildcard) and emit custom hex signal responses.");
        rulesHelp.setTextColor(COLOR_TEXT_SECONDARY);
        rulesHelp.setTextSize(11.5f);
        rulesCard.addView(rulesHelp);

        EditText matchInput = makeInput("Match APDU Hex prefix (e.g. 00A4040007F05445524D5558 or *)", InputType.TYPE_CLASS_TEXT);
        EditText respInput = makeInput("Response Hex + SW (e.g. 5445524D55589000)", InputType.TYPE_CLASS_TEXT);
        EditText labelInput = makeInput("Rule Label (optional)", InputType.TYPE_CLASS_TEXT);
        rulesCard.addView(matchInput);
        rulesCard.addView(respInput);
        rulesCard.addView(labelInput);

        LinearLayout ruleActions = new LinearLayout(this);
        ruleActions.setOrientation(LinearLayout.HORIZONTAL);
        ruleActions.setPadding(0, dp(8), 0, dp(4));

        TextView addRuleBtn = makePillButton("Add APDU Rule", mPalette.primary, mPalette.onContainer, v -> {
            String m = matchInput.getText() != null ? matchInput.getText().toString().trim() : "";
            String r = respInput.getText() != null ? respInput.getText().toString().trim() : "";
            String l = labelInput.getText() != null ? labelInput.getText().toString().trim() : "";
            StudioUsbOtgBridge.CommandResult res = mEngine.addHceRule(m, r, l);
            Toast.makeText(this, res.output, Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        addLp.rightMargin = dp(6);
        ruleActions.addView(addRuleBtn, addLp);

        TextView testLoopBtn = makePillButton("Loopback Self-Test", COLOR_SURFACE_ELEVATED, COLOR_TEXT_PRIMARY, v -> {
            mEngine.testLocalHceApdu("00A4040007D276000085010100");
            mEngine.testLocalHceApdu("00A4000C02E103");
            mEngine.testLocalHceApdu("00B000000F");
            mEngine.testLocalHceApdu("00A4000C02E104");
            StudioUsbOtgBridge.CommandResult readRes = mEngine.testLocalHceApdu("00B0000040");
            Toast.makeText(this, "Loopback OK (" + (readRes.ok ? "Type-4 NDEF verified" : "check log") + ")", Toast.LENGTH_SHORT).show();
        });
        ruleActions.addView(testLoopBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        rulesCard.addView(ruleActions);

        List<StudioNfcHardwareEngine.HceRule> rules = mEngine.listHceRules();
        if (rules.isEmpty()) {
            TextView none = new TextView(this);
            none.setText("No custom APDU rules yet (built-in Type-4 NDEF + Studio AID active).");
            none.setTextColor(COLOR_TEXT_SECONDARY);
            none.setTextSize(11.5f);
            none.setPadding(0, dp(8), 0, 0);
            rulesCard.addView(none);
        } else {
            for (StudioNfcHardwareEngine.HceRule r : rules) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(10), dp(8), dp(10), dp(8));
                GradientDrawable rBg = new GradientDrawable();
                rBg.setColor(COLOR_SURFACE_ELEVATED);
                rBg.setCornerRadius(dp(12));
                row.setBackground(rBg);
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rLp.topMargin = dp(6);

                TextView info = new TextView(this);
                info.setText(r.label + "\nRX: " + r.matchHex + "  →  TX: " + r.responseHex);
                info.setTextColor(COLOR_TEXT_PRIMARY);
                info.setTextSize(11.5f);
                info.setTypeface(Typeface.MONOSPACE);
                row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView del = makePillButton("Delete", COLOR_DANGER, COLOR_TEXT_PRIMARY, v -> mEngine.removeHceRule(r.id));
                row.addView(del);
                rulesCard.addView(row, rLp);
            }
        }
        mContentHost.addView(rulesCard);

        // 4. Live APDU Signal Monitor Card
        LinearLayout logCard = makeCard();
        LinearLayout logHeader = new LinearLayout(this);
        logHeader.setOrientation(LinearLayout.HORIZONTAL);
        logHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView logTitle = makeSectionTitle("Live APDU Signal Monitor");
        logHeader.addView(logTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        logHeader.addView(makePillButton("Clear", COLOR_SURFACE_ELEVATED, COLOR_TEXT_SECONDARY, v -> mEngine.clearHceTrafficLog()));
        logCard.addView(logHeader);

        List<StudioNfcHardwareEngine.HceTrafficEntry> logs = mEngine.getHceTrafficLog();
        StringBuilder sb = new StringBuilder();
        if (logs.isEmpty()) {
            sb.append("Waiting for external NFC reader or tap 'Loopback Self-Test' above…");
        } else {
            SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.US);
            int start = Math.max(0, logs.size() - 18);
            for (int i = logs.size() - 1; i >= start; i--) {
                StudioNfcHardwareEngine.HceTrafficEntry e = logs.get(i);
                sb.append('[').append(fmt.format(new Date(e.timestampMs))).append("] ").append(e.note).append('\n');
                sb.append("  RX: ").append(e.rxHex).append('\n');
                sb.append("  TX: ").append(e.txHex).append('\n');
            }
        }
        logCard.addView(makeMonospaceBox(sb.toString().trim()));
        mContentHost.addView(logCard);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* TAB 2: Physical Tag Scanner, Direct Writer & Raw RF Console                                  */
    /* -------------------------------------------------------------------------------------------- */

    private void renderScannerWriterTab() {
        // 1. Live Scanner Card
        LinearLayout scanCard = makeCard();
        LinearLayout scanHead = new LinearLayout(this);
        scanHead.setOrientation(LinearLayout.HORIZONTAL);
        scanHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView scanTitle = makeSectionTitle("Foreground NFC Signal Scanner");
        scanHead.addView(scanTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        SwitchCompat scanSw = new SwitchCompat(this);
        scanSw.setChecked(mReaderToggleEnabled);
        scanSw.setOnCheckedChangeListener((b, c) -> {
            mReaderToggleEnabled = c;
            syncRadioMode();
            updateHeaderBadge();
        });
        scanHead.addView(scanSw);
        scanCard.addView(scanHead);

        StudioNfcHardwareEngine.PendingTagAction pending = mEngine.getPendingAction();
        if (pending != null) {
            TextView armed = makeMonospaceBox("ARMED: " + pending.description + "\nTap a physical NFC tag to execute.");
            armed.setTextColor(COLOR_WARNING);
            scanCard.addView(armed);
            scanCard.addView(makePillButton("Cancel Armed Operation", COLOR_DANGER, COLOR_TEXT_PRIMARY,
                v -> mEngine.clearPendingAction()));
        }

        JSONObject lastTag = mEngine.getLastTagJson();
        if (lastTag == null) {
            scanCard.addView(makeMonospaceBox("Hold any physical NFC tag or card against the back of this device to scan UID, tech list, ATQA/SAK, and NDEF payload."));
        } else {
            StringBuilder tagInfo = new StringBuilder();
            tagInfo.append("UID: ").append(lastTag.optString("uid", "?")).append('\n');
            JSONArray techs = lastTag.optJSONArray("techs");
            if (techs != null) {
                tagInfo.append("TECH: ");
                for (int i = 0; i < techs.length(); i++) {
                    if (i > 0) tagInfo.append(", ");
                    tagInfo.append(techs.optString(i));
                }
                tagInfo.append('\n');
            }
            if (lastTag.has("nfca_atqa")) {
                tagInfo.append("ATQA: ").append(lastTag.optString("nfca_atqa"))
                    .append("  SAK: ").append(lastTag.optString("nfca_sak")).append('\n');
            }
            String prim = lastTag.optString("primary_text", "");
            if (!prim.isEmpty()) tagInfo.append("NDEF: ").append(prim).append('\n');
            if (mEngine.getLastActionResult() != null) {
                tagInfo.append("STATUS: ").append(mEngine.getLastActionResult());
            }
            scanCard.addView(makeMonospaceBox(tagInfo.toString().trim()));

            LinearLayout tagBtns = new LinearLayout(this);
            tagBtns.setOrientation(LinearLayout.HORIZONTAL);
            tagBtns.setPadding(0, dp(8), 0, 0);
            TextView mimicBtn = makePillButton("Mimic in Emulator", mPalette.primary, mPalette.onContainer, v -> {
                StudioUsbOtgBridge.CommandResult r = mEngine.mimicLastScannedTag();
                Toast.makeText(this, r.output, Toast.LENGTH_LONG).show();
                if (r.ok) {
                    mActiveTab = TAB_EMULATOR;
                    updateTabStyles();
                    syncRadioMode();
                    renderActiveTab();
                }
            });
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            mLp.rightMargin = dp(6);
            tagBtns.addView(mimicBtn, mLp);
            tagBtns.addView(makePillButton("Clone to Tag", COLOR_SURFACE_ELEVATED, COLOR_TEXT_PRIMARY, v -> {
                StudioUsbOtgBridge.CommandResult r = mEngine.queueOrExecuteCloneLastTag();
                Toast.makeText(this, r.output, Toast.LENGTH_SHORT).show();
            }), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            scanCard.addView(tagBtns);

            LinearLayout tagBtns2 = new LinearLayout(this);
            tagBtns2.setOrientation(LinearLayout.HORIZONTAL);
            tagBtns2.setPadding(0, dp(6), 0, 0);
            TextView dumpBtn = makePillButton("Dump Memory", COLOR_SURFACE_ELEVATED, COLOR_TEXT_PRIMARY, v -> {
                StudioUsbOtgBridge.CommandResult r = mEngine.queueOrExecuteDumpMemoryPages();
                Toast.makeText(this, r.output, Toast.LENGTH_SHORT).show();
            });
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            dLp.rightMargin = dp(6);
            tagBtns2.addView(dumpBtn, dLp);
            tagBtns2.addView(makePillButton("Copy Tag JSON", COLOR_SURFACE_ELEVATED, COLOR_TEXT_PRIMARY, v -> {
                copyText("NFC Tag", lastTag.toString());
            }), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            scanCard.addView(tagBtns2);
        }

        if (mEngine.getLastMemoryDumpOutput() != null) {
            scanCard.addView(makeSubLabel("Memory Dump"));
            scanCard.addView(makeMonospaceBox(mEngine.getLastMemoryDumpOutput()));
        }
        mContentHost.addView(scanCard);

        // 2. Direct Physical Tag Writer Card
        LinearLayout wCard = makeCard();
        wCard.addView(makeSectionTitle("Direct Physical Tag Writer"));

        HorizontalScrollView wScroll = new HorizontalScrollView(this);
        wScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout wRow = makeChipRow();
        String[][] tKinds = {{"text", "Text"}, {"uri", "URI"}, {"wifi", "Wi-Fi"}, {"vcard", "vCard"}, {"task", "Termux Task"}};
        for (String[] k : tKinds) {
            wRow.addView(makeChoiceChip(k[1], k[0].equals(mTagWriteKind), v -> {
                mTagWriteKind = k[0];
                renderActiveTab();
            }));
        }
        wScroll.addView(wRow);
        wCard.addView(wScroll);

        EditText wIn1 = makeInput(emuHint1("task".equals(mTagWriteKind) ? "text" : mTagWriteKind), InputType.TYPE_CLASS_TEXT);
        if ("task".equals(mTagWriteKind)) wIn1.setHint("Task Label (e.g. Start Dev Server)");
        wCard.addView(wIn1);
        final EditText wIn2 = ("wifi".equals(mTagWriteKind) || "vcard".equals(mTagWriteKind) || "task".equals(mTagWriteKind))
            ? makeInput("task".equals(mTagWriteKind) ? "Shell command to run on tap" : emuHint2(mTagWriteKind), InputType.TYPE_CLASS_TEXT)
            : null;
        if (wIn2 != null) wCard.addView(wIn2);

        LinearLayout wBtns = new LinearLayout(this);
        wBtns.setOrientation(LinearLayout.HORIZONTAL);
        wBtns.setPadding(0, dp(8), 0, 0);
        TextView writeTagBtn = makePillButton("Write to Tag", mPalette.primary, mPalette.onContainer, v -> {
            String a = wIn1.getText() != null ? wIn1.getText().toString().trim() : "";
            String b = wIn2 != null && wIn2.getText() != null ? wIn2.getText().toString().trim() : "";
            StudioUsbOtgBridge.CommandResult r;
            switch (mTagWriteKind) {
                case "uri": r = mEngine.queueOrExecuteUriWrite(a); break;
                case "wifi": r = mEngine.queueOrExecuteWifiTagWrite(a, b, b.isEmpty()); break;
                case "vcard": r = mEngine.queueOrExecuteVcardWrite(a, b, ""); break;
                case "task": r = mEngine.queueOrExecuteTaskTagWrite(a, b); break;
                default: r = mEngine.queueOrExecuteTextWrite(a); break;
            }
            Toast.makeText(this, r.output, Toast.LENGTH_LONG).show();
        });
        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f);
        wLp.rightMargin = dp(6);
        wBtns.addView(writeTagBtn, wLp);
        wBtns.addView(makePillButton("Erase", COLOR_SURFACE_ELEVATED, COLOR_WARNING, v -> {
            Toast.makeText(this, mEngine.queueOrExecuteEraseTag().output, Toast.LENGTH_SHORT).show();
        }), new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f));
        wCard.addView(wBtns);
        mContentHost.addView(wCard);

        // 3. Raw RF / APDU Transceive Console Card
        LinearLayout rfCard = makeCard();
        rfCard.addView(makeSectionTitle("Raw RF / APDU Transceive Console"));
        LinearLayout techRow = makeChipRow();
        for (String t : new String[]{"AUTO", "ISO-DEP", "NFCA", "NFCV"}) {
            techRow.addView(makeChoiceChip(t, t.equals(mRfTech), v -> {
                mRfTech = t;
                renderActiveTab();
            }));
        }
        rfCard.addView(techRow);
        EditText hexIn = makeInput("Hex command (e.g. 00A4040007D276000085010100)", InputType.TYPE_CLASS_TEXT);
        rfCard.addView(hexIn);
        TextView sendRfBtn = makePillButton("Send / Arm RF Frame", mPalette.primary, mPalette.onContainer, v -> {
            String h = hexIn.getText() != null ? hexIn.getText().toString().trim() : "";
            StudioUsbOtgBridge.CommandResult r = mEngine.queueOrExecuteRawTransceive(h, mRfTech);
            Toast.makeText(this, r.output, Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.topMargin = dp(8);
        rfCard.addView(sendRfBtn, sLp);

        if (mEngine.getLastTransceiveOutput() != null) {
            rfCard.addView(makeMonospaceBox(mEngine.getLastTransceiveOutput()));
        }
        mContentHost.addView(rfCard);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* TAB 3: Terminal CLI Control (`studio-nfc` / `nfc-bridge`) & Tag Task Automation              */
    /* -------------------------------------------------------------------------------------------- */

    private void renderTerminalAndTasksTab() {
        // 1. Terminal Control Card
        LinearLayout cliCard = makeCard();
        cliCard.addView(makeSectionTitle("Terminal Control (studio-nfc / nfc-bridge)"));
        TextView cliDesc = new TextView(this);
        cliDesc.setText("Manipulate the built-in NFC HCE emulator, mimic signals, and inspect scanned tags directly from any Termux or Linux shell:");
        cliDesc.setTextColor(COLOR_TEXT_SECONDARY);
        cliDesc.setTextSize(12f);
        cliCard.addView(cliDesc);

        String[][] commands = {
            {"Emulator Status", "studio-nfc emu status"},
            {"Write Text to Emulator", "studio-nfc emu write-text \"Hello from Termux\""},
            {"Write URL to Emulator", "studio-nfc emu write-uri https://termux.dev"},
            {"Add APDU Signal Rule", "studio-nfc emu rule add 00A4040007F05445524D5558 5445524D55589000 StudioPing"},
            {"Mimic Last Scanned Tag", "studio-nfc emu mimic-last"},
            {"Inspect Live APDU Log", "studio-nfc emu log"},
            {"Loopback Test Emulator", "studio-nfc emu test 00A4040007D276000085010100"}
        };
        for (String[] item : commands) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(10), dp(8), dp(10), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(COLOR_SURFACE_ELEVATED);
            bg.setCornerRadius(dp(12));
            row.setBackground(bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);

            TextView lbl = new TextView(this);
            lbl.setText(item[0]);
            lbl.setTextColor(mPalette.primaryLight);
            lbl.setTextSize(11.5f);
            lbl.setTypeface(Typeface.DEFAULT_BOLD);
            row.addView(lbl);

            TextView cmdTv = new TextView(this);
            cmdTv.setText("$ " + item[1]);
            cmdTv.setTextColor(COLOR_TEXT_PRIMARY);
            cmdTv.setTextSize(11.5f);
            cmdTv.setTypeface(Typeface.MONOSPACE);
            cmdTv.setPadding(0, dp(2), 0, dp(6));
            row.addView(cmdTv);

            LinearLayout acts = new LinearLayout(this);
            acts.setOrientation(LinearLayout.HORIZONTAL);
            TextView copyBtn = makePillButton("Copy", COLOR_SURFACE, COLOR_TEXT_PRIMARY, v -> copyText(item[0], item[1]));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cLp.rightMargin = dp(8);
            acts.addView(copyBtn, cLp);
            acts.addView(makePillButton("Run in Terminal", mPalette.primary, mPalette.onContainer,
                v -> runCommandInTermux(item[1])));
            row.addView(acts);
            cliCard.addView(row, lp);
        }
        mContentHost.addView(cliCard);

        // 2. NFC Tag -> Shell Automation Rules Card
        LinearLayout taskCard = makeCard();
        taskCard.addView(makeSectionTitle("NFC Tag → Shell Task Automation"));

        LinearLayout embRow = new LinearLayout(this);
        embRow.setOrientation(LinearLayout.HORIZONTAL);
        embRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView embTv = new TextView(this);
        embTv.setText("Allow executing embedded Termux Task records on scanned tags");
        embTv.setTextColor(COLOR_TEXT_SECONDARY);
        embTv.setTextSize(12f);
        embRow.addView(embTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        SwitchCompat embSw = new SwitchCompat(this);
        embSw.setChecked(mEngine.isEmbeddedTaskAutoRunEnabled());
        embSw.setOnCheckedChangeListener((b, c) -> mEngine.setEmbeddedTaskAutoRunEnabled(c));
        embRow.addView(embSw);
        taskCard.addView(embRow);

        EditText uidIn = makeInput("Tag UID hex (or '*' for any tag)", InputType.TYPE_CLASS_TEXT);
        JSONObject last = mEngine.getLastTagJson();
        if (last != null && !last.optString("uid", "").isEmpty()) {
            uidIn.setText(last.optString("uid"));
        }
        EditText tLblIn = makeInput("Rule Label (e.g. Deploy Script)", InputType.TYPE_CLASS_TEXT);
        EditText tCmdIn = makeInput("Shell Command (e.g. ~/scripts/sync.sh)", InputType.TYPE_CLASS_TEXT);
        taskCard.addView(uidIn);
        taskCard.addView(tLblIn);
        taskCard.addView(tCmdIn);

        TextView bindBtn = makePillButton("Bind Tag UID to Command", mPalette.primary, mPalette.onContainer, v -> {
            String u = uidIn.getText() != null ? uidIn.getText().toString().trim() : "";
            String l = tLblIn.getText() != null ? tLblIn.getText().toString().trim() : "NFC Task";
            String c = tCmdIn.getText() != null ? tCmdIn.getText().toString().trim() : "";
            if (u.isEmpty() || c.isEmpty()) {
                Toast.makeText(this, "Enter both Tag UID (or *) and command", Toast.LENGTH_SHORT).show();
                return;
            }
            mEngine.upsertTaskRule(new StudioNfcHardwareEngine.NfcTaskRule(u, l, c, true));
            Toast.makeText(this, "Bound " + u + " → " + c, Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(8);
        taskCard.addView(bindBtn, bLp);

        List<StudioNfcHardwareEngine.NfcTaskRule> taskRules = mEngine.listTaskRules();
        for (StudioNfcHardwareEngine.NfcTaskRule r : taskRules) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(10), dp(8), dp(10), dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(COLOR_SURFACE_ELEVATED);
            bg.setCornerRadius(dp(12));
            row.setBackground(bg);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.topMargin = dp(6);

            TextView info = new TextView(this);
            info.setText(r.label + " (" + r.uidHex + ")\n$ " + r.command);
            info.setTextColor(COLOR_TEXT_PRIMARY);
            info.setTextSize(11.5f);
            info.setTypeface(Typeface.MONOSPACE);
            row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(makePillButton("Remove", COLOR_DANGER, COLOR_TEXT_PRIMARY, v -> mEngine.removeTaskRule(r.uidHex)));
            taskCard.addView(row, rLp);
        }
        mContentHost.addView(taskCard);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Helpers & Material 3 Building Blocks                                                         */
    /* -------------------------------------------------------------------------------------------- */

    private void runCommandInTermux(@NonNull String shellCommand) {
        try {
            Intent intent = new Intent(this, TermuxService.class);
            intent.setAction(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_SERVICE_EXECUTE);
            intent.setData(android.net.Uri.fromFile(new java.io.File(
                TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/bash")));
            intent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_ARGUMENTS,
                new String[]{"-lc", shellCommand + "; echo ''; read -n 1 -s -r -p 'Press any key to continue...'"});
            intent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_WORKDIR,
                TermuxConstants.TERMUX_HOME_DIR_PATH);
            startService(intent);
            startActivity(TermuxActivity.newInstance(this));
            finish();
        } catch (Throwable t) {
            copyText("NFC Command", shellCommand);
        }
    }

    private void copyText(@NonNull String label, @NonNull String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, "Copied " + label, Toast.LENGTH_SHORT).show();
        }
    }

    @NonNull
    private static String emuHint1(@NonNull String kind) {
        switch (kind) {
            case "uri": return "URL / URI (e.g. https://termux.dev)";
            case "wifi": return "Wi-Fi SSID";
            case "vcard": return "Full Name";
            case "mime": return "MIME Type (e.g. application/json)";
            case "raw": return "Raw Hex Bytes (e.g. D1010B5402656E48656C6C6F)";
            default: return "Text payload to emulate (UTF-8)";
        }
    }

    @NonNull
    private static String emuHint2(@NonNull String kind) {
        switch (kind) {
            case "wifi": return "Wi-Fi Password (leave empty for Open)";
            case "vcard": return "Phone Number";
            case "mime": return "MIME Payload Data";
            default: return "";
        }
    }

    @NonNull
    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE);
        bg.setCornerRadius(dp(22));
        bg.setStroke(dp(1), COLOR_BORDER);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        return card;
    }

    @NonNull
    private TextView makeSectionTitle(@NonNull String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COLOR_TEXT_PRIMARY);
        tv.setTextSize(15.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    @NonNull
    private TextView makeSubLabel(@NonNull String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COLOR_TEXT_SECONDARY);
        tv.setTextSize(11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, dp(10), 0, dp(4));
        return tv;
    }

    @NonNull
    private LinearLayout makeChipRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(2), 0, dp(4));
        return row;
    }

    @NonNull
    private TextView makeChoiceChip(@NonNull String label, boolean selected, @NonNull View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(16));
        if (selected) {
            bg.setColor(mPalette.primary);
            tv.setTextColor(mPalette.onContainer);
        } else {
            bg.setColor(COLOR_SURFACE_ELEVATED);
            bg.setStroke(dp(1), COLOR_BORDER);
            tv.setTextColor(COLOR_TEXT_SECONDARY);
        }
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(onClick);
        return tv;
    }

    @NonNull
    private TextView makePillButton(@NonNull String label, int bgColor, int textColor,
                                    @NonNull View.OnClickListener onClick) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(12.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), dp(9), dp(12), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(16));
        tv.setBackground(bg);
        tv.setOnClickListener(onClick);
        return tv;
    }

    @NonNull
    private EditText makeInput(@NonNull String hint, int inputType) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(COLOR_TEXT_SECONDARY);
        et.setTextColor(COLOR_TEXT_PRIMARY);
        et.setTextSize(13f);
        et.setInputType(inputType);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(COLOR_SURFACE_ELEVATED);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), COLOR_BORDER);
        et.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        et.setLayoutParams(lp);
        return et;
    }

    @NonNull
    private TextView makeMonospaceBox(@NonNull String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFFDDE5ED);
        tv.setTextSize(11.5f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF12161C);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), COLOR_BORDER);
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private int dp(int v) {
        return Math.round(v * mDensity);
    }
}
