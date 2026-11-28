package com.termux.app.custom;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.provider.Settings;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.SwitchCompat;

import com.termux.app.TermuxActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Pure, curved Material 3 <b>NFC Suite</b> matching {@link StudioProxyDialog}.
 *
 * <p>100% focused on direct on-device NFC tag reading, writing, memory dumping, cloning,
 * raw RF/APDU transceiving, and UID task automation — with zero non-NFC hardware clutter.</p>
 */
public final class StudioHardwareSuiteDialog {

    private enum Page {
        TAG_STUDIO,
        RAW_RF_TASKS
    }

    private static final String[] RF_TECHS = {"AUTO", "IsoDep", "NfcA", "Ultralight", "NfcV", "NfcF"};

    private final Activity mActivity;
    private final StudioNfcHardwareEngine mEngine;

    private Dialog mDialog;
    private Page mPage = Page.TAG_STUDIO;
    private TextView mSubtitleTv;
    private TextView mStatusPillTv;
    private TextView mPillStudio;
    private TextView mPillRf;
    private View mStudioScroll;
    private View mRfScroll;

    // Live references updated asynchronously on tag discovery / write / transceive
    private TextView mLastTagSummaryTv;
    private SwitchCompat mAutoRunSwitch;
    private EditText mRfHexInput;
    private TextView mRfOutputTv;
    private View mRfOutputWrap;
    private TextView[] mTechPills;
    private String mSelectedTech = "AUTO";
    private boolean mSyncingSwitches = false;

    private final StudioNfcHardwareEngine.Listener mListener = this::onNfcEvent;

    private StudioHardwareSuiteDialog(@NonNull Activity activity) {
        mActivity = activity;
        mEngine = StudioNfcHardwareEngine.getInstance(activity);
    }

    public static void show(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        new StudioHardwareSuiteDialog(activity).present();
    }

    private void present() {
        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        final int accent = palette.primary;

        mDialog = new Dialog(mActivity);
        mDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        mDialog.setCancelable(true);
        mDialog.setCanceledOnTouchOutside(true);

        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(16));
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(0xFF161B22);
        rootBg.setCornerRadius(dp(28));
        rootBg.setStroke(dp(1), (accent & 0x00FFFFFF) | 0x99000000);
        root.setBackground(rootBg);

        // Clean M3 Header
        TextView titleTv = new TextView(mActivity);
        titleTv.setText("NFC Suite");
        titleTv.setTextColor(accent);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(titleTv);

        mSubtitleTv = new TextView(mActivity);
        mSubtitleTv.setTextColor(0xFF9AA4B2);
        mSubtitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mSubtitleTv.setPadding(0, dp(3), 0, dp(10));
        root.addView(mSubtitleTv);

        // Live Status Pill (tap to cancel armed NFC action if active)
        mStatusPillTv = new TextView(mActivity);
        mStatusPillTv.setTextColor(palette.primaryLight);
        mStatusPillTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mStatusPillTv.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable statBg = new GradientDrawable();
        statBg.setColor(0xFF1D232A);
        statBg.setCornerRadius(dp(16));
        statBg.setStroke(dp(1), 0xFF2D333B);
        mStatusPillTv.setBackground(statBg);
        mStatusPillTv.setOnClickListener(v -> {
            if (mEngine.getPendingAction() != null) {
                mEngine.clearPendingAction();
                Toast.makeText(mActivity, "Cleared armed NFC operation", Toast.LENGTH_SHORT).show();
                refreshNfcState();
            }
        });
        root.addView(mStatusPillTv);

        // Clean 2-Pill Segment Toggle (Tag Studio | Raw RF & Tasks)
        LinearLayout seg = new LinearLayout(mActivity);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(4), dp(4), dp(4), dp(4));
        GradientDrawable segBg = new GradientDrawable();
        segBg.setColor(0xFF1D232A);
        segBg.setCornerRadius(dp(999));
        segBg.setStroke(dp(1), 0xFF2D333B);
        seg.setBackground(segBg);
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        segLp.topMargin = dp(10);
        segLp.bottomMargin = dp(10);
        root.addView(seg, segLp);

        mPillStudio = createSegmentPill("Tag Studio");
        mPillRf = createSegmentPill("Raw RF & Tasks");
        seg.addView(mPillStudio, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        seg.addView(mPillRf, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Body Pages
        android.widget.FrameLayout body = new android.widget.FrameLayout(mActivity);
        mStudioScroll = buildTagStudioPage(accent);
        mRfScroll = buildRawRfAndTasksPage(accent);
        body.addView(mStudioScroll);
        body.addView(mRfScroll);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        bodyLp.bottomMargin = dp(12);
        root.addView(body, bodyLp);

        // Clean Footer Pills
        LinearLayout footer = new LinearLayout(mActivity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        Button nfcSettingsBtn = createFooterPill("NFC Settings", 0xFF252A30, accent);
        nfcSettingsBtn.setOnClickListener(v -> openNfcSystemSettings());

        Button jsonBtn = createFooterPill("Tag JSON", 0xFF252A30, accent);
        jsonBtn.setOnClickListener(v -> openNfcJsonInByteMixer());

        Button closeBtn = createFooterPill("Close", accent, 0xFF101318);
        closeBtn.setOnClickListener(v -> mDialog.dismiss());

        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        fLp.leftMargin = dp(8);
        footer.addView(nfcSettingsBtn, fLp);
        footer.addView(jsonBtn, fLp);
        footer.addView(closeBtn, fLp);
        root.addView(footer);

        mPillStudio.setOnClickListener(v -> selectPage(Page.TAG_STUDIO, accent));
        mPillRf.setOnClickListener(v -> selectPage(Page.RAW_RF_TASKS, accent));

        StudioFontHelper.applyGlobalFont(mActivity, root);
        if (mRfOutputTv != null) mRfOutputTv.setTypeface(Typeface.MONOSPACE);

        mDialog.setContentView(root);
        mDialog.setOnDismissListener(d -> {
            mEngine.removeListener(mListener);
            // Release foreground reader mode on SettingsActivity; TermuxActivity manages its own lifecycle.
            if (!(mActivity instanceof TermuxActivity)) {
                mEngine.disableForegroundReader(mActivity);
            }
        });

        mEngine.addListener(mListener);
        mEngine.enableForegroundReader(mActivity);
        refreshNfcState();
        selectPage(Page.TAG_STUDIO, accent);

        mDialog.show();
        applyCurvedWindowBounds();
    }

    private void onNfcEvent(@Nullable String eventMessage) {
        if (mDialog == null || !mDialog.isShowing() || mActivity.isFinishing() || mActivity.isDestroyed()) return;
        refreshNfcState();
        if (eventMessage != null && eventMessage.startsWith("Memory Dump")) {
            showMonospaceModal("Tag Memory Dump", eventMessage);
        }
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Page 1: Direct NFC Tag Studio (Live Inspector + Direct Write / Clone / Dump / Lock)          */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    private View buildTagStudioPage(int accent) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        sv.addView(col);

        // Live Scanned Tag Card
        addSectionLabel(col, "LIVE NFC TAG");
        LinearLayout scanCard = createSurfaceCard();
        scanCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        mLastTagSummaryTv = new TextView(mActivity);
        mLastTagSummaryTv.setTextColor(0xFFECEFF1);
        mLastTagSummaryTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mLastTagSummaryTv.setLineSpacing(dp(2), 1.08f);
        scanCard.addView(mLastTagSummaryTv);
        scanCard.setOnClickListener(v -> showLastTagInspector());
        col.addView(scanCard);

        // Direct Write & Tag Interaction Card
        addSectionLabel(col, "DIRECT WRITE & TAG CONTROL");
        LinearLayout writeCard = createSurfaceCard();
        addListRow(writeCard, "Write Text or Web URL",
            "Write plain text, link, tel: or mailto: directly onto tag",
            true, v -> promptWriteTextOrUrl());
        addListRow(writeCard, "Write Wi-Fi Connect Tag",
            "Write tap-to-join Wi-Fi credential tag (WSC)",
            true, v -> promptWriteWifiTag());
        addListRow(writeCard, "Write Termux Task Tag",
            "Embed an executable shell command directly on the tag",
            true, v -> promptWriteTaskTag());
        addListRow(writeCard, "Write Contact vCard, Custom MIME or Raw Hex",
            "Store a vCard, custom MIME string, or raw binary hex payload",
            true, v -> promptWriteStructuredOrRaw());
        addListRow(writeCard, "Clone Last Scanned Tag",
            "Copy NDEF records from your last scanned tag onto another tag",
            true, v -> {
                StudioUsbOtgBridge.CommandResult r = mEngine.queueOrExecuteCloneLastTag();
                Toast.makeText(mActivity, r.output, Toast.LENGTH_LONG).show();
                refreshNfcState();
            });
        addListRow(writeCard, "Dump Tag Memory Pages",
            "Read raw NTAG / Mifare Ultralight pages or NfcV blocks",
            true, v -> {
                StudioUsbOtgBridge.CommandResult r = mEngine.queueOrExecuteDumpMemoryPages();
                Toast.makeText(mActivity, r.output, Toast.LENGTH_SHORT).show();
                refreshNfcState();
            });
        addListRow(writeCard, "Erase / Format or Lock Read-Only",
            "Wipe NDEF container or permanently lock tag hardware",
            false, v -> showEraseOrLockSheet());
        col.addView(writeCard);

        return sv;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Page 2: Interactive Raw RF / APDU Console, UID Task Automation & Scan History                */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    private View buildRawRfAndTasksPage(int accent) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        sv.addView(col);

        // Interactive Raw RF / APDU Transceive Console
        addSectionLabel(col, "DIRECT RF / ISO-DEP APDU CONSOLE");
        LinearLayout rfCard = createSurfaceCard();
        rfCard.setPadding(dp(12), dp(12), dp(12), dp(12));

        // Tech Selector Row
        HorizontalScrollView techScroll = new HorizontalScrollView(mActivity);
        techScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout techRow = new LinearLayout(mActivity);
        techRow.setOrientation(LinearLayout.HORIZONTAL);
        mTechPills = new TextView[RF_TECHS.length];
        for (int i = 0; i < RF_TECHS.length; i++) {
            final String tech = RF_TECHS[i];
            TextView pill = makeMiniPill(tech, i == 0 ? 0xFF101318 : 0xFFECEFF1, i == 0 ? accent : 0xFF252A30);
            if (i > 0) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.leftMargin = dp(6);
                pill.setLayoutParams(lp);
            }
            pill.setOnClickListener(v -> {
                mSelectedTech = tech;
                for (int j = 0; j < mTechPills.length; j++) {
                    styleMiniPill(mTechPills[j], RF_TECHS[j].equals(tech), accent);
                }
            });
            mTechPills[i] = pill;
            techRow.addView(pill);
        }
        techScroll.addView(techRow);
        LinearLayout.LayoutParams tsLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tsLp.bottomMargin = dp(8);
        rfCard.addView(techScroll, tsLp);

        // Quick RF Presets Row
        HorizontalScrollView presetScroll = new HorizontalScrollView(mActivity);
        presetScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout presetRow = new LinearLayout(mActivity);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        String[][] presets = {
            {"SELECT NDEF", "00 A4 04 00 07 D2 76 00 00 85 01 01 00", "IsoDep"},
            {"GET VERSION", "60", "NfcA"},
            {"READ P0-P3", "30 00", "NfcA"},
            {"GET UID", "FF CA 00 00 00", "IsoDep"}
        };
        for (int i = 0; i < presets.length; i++) {
            final String[] p = presets[i];
            TextView chip = makeMiniPill(p[0], 0xFF9AA4B2, 0xFF161B22);
            if (i > 0) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.leftMargin = dp(6);
                chip.setLayoutParams(lp);
            }
            chip.setOnClickListener(v -> {
                mRfHexInput.setText(p[1]);
                mSelectedTech = p[2];
                for (int j = 0; j < mTechPills.length; j++) {
                    styleMiniPill(mTechPills[j], RF_TECHS[j].equals(p[2]), accent);
                }
            });
            presetRow.addView(chip);
        }
        presetScroll.addView(presetRow);
        LinearLayout.LayoutParams psLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        psLp.bottomMargin = dp(8);
        rfCard.addView(presetScroll, psLp);

        // Hex Input + Send Button
        LinearLayout inputRow = new LinearLayout(mActivity);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        mRfHexInput = makeInput("Hex bytes (e.g. 00 A4 04 00 00)");
        mRfHexInput.setSingleLine(true);
        mRfHexInput.setText("00 A4 04 00 07 D2 76 00 00 85 01 01 00");
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        inLp.rightMargin = dp(8);
        inLp.bottomMargin = 0;
        inputRow.addView(mRfHexInput, inLp);

        Button sendBtn = createFooterPill("Send", accent, 0xFF101318);
        sendBtn.setOnClickListener(v -> {
            String hex = mRfHexInput.getText().toString().trim();
            if (hex.isEmpty()) return;
            StudioUsbOtgBridge.CommandResult r = mEngine.queueOrExecuteRawTransceive(hex, mSelectedTech);
            Toast.makeText(mActivity, r.output, Toast.LENGTH_SHORT).show();
            refreshNfcState();
        });
        inputRow.addView(sendBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)));
        rfCard.addView(inputRow);

        // Live RF Response Output Box
        LinearLayout outWrap = new LinearLayout(mActivity);
        outWrap.setOrientation(LinearLayout.VERTICAL);
        outWrap.setPadding(0, dp(10), 0, 0);
        outWrap.setVisibility(View.GONE);
        mRfOutputWrap = outWrap;

        mRfOutputTv = new TextView(mActivity);
        mRfOutputTv.setTextColor(0xFFA5E6A1);
        mRfOutputTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mRfOutputTv.setTypeface(Typeface.MONOSPACE);
        mRfOutputTv.setTextIsSelectable(true);
        mRfOutputTv.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable oBg = new GradientDrawable();
        oBg.setColor(0xFF101318);
        oBg.setCornerRadius(dp(14));
        mRfOutputTv.setBackground(oBg);
        outWrap.addView(mRfOutputTv);

        LinearLayout outActions = new LinearLayout(mActivity);
        outActions.setOrientation(LinearLayout.HORIZONTAL);
        outActions.setGravity(Gravity.END);
        outActions.setPadding(0, dp(6), 0, 0);
        TextView copyBtn = makeMiniPill("Copy", 0xFFECEFF1, 0xFF252A30);
        copyBtn.setOnClickListener(v -> copyToClipboard("NFC RF Reply", mRfOutputTv.getText().toString()));
        TextView clearBtn = makeMiniPill("Clear", 0xFF9AA4B2, 0xFF252A30);
        LinearLayout.LayoutParams clLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clLp.leftMargin = dp(6);
        clearBtn.setLayoutParams(clLp);
        clearBtn.setOnClickListener(v -> {
            mEngine.clearLastTransceiveOutput();
            mRfOutputTv.setText("");
            mRfOutputWrap.setVisibility(View.GONE);
        });
        outActions.addView(copyBtn);
        outActions.addView(clearBtn);
        outWrap.addView(outActions);
        rfCard.addView(outWrap);
        col.addView(rfCard);

        // Automation & Scan History Card
        addSectionLabel(col, "TAG TASKS & HISTORY");
        LinearLayout autoCard = createSurfaceCard();
        mAutoRunSwitch = addSwitchRow(autoCard, "Auto-Run Embedded Task Tags",
            "Execute Termux Task NDEF tags automatically on tap", accent, true);
        mAutoRunSwitch.setOnCheckedChangeListener((b, isChecked) -> {
            if (mSyncingSwitches) return;
            mEngine.setEmbeddedTaskAutoRunEnabled(isChecked);
        });
        addListRow(autoCard, "UID -> Termux Task Rules",
            "Bind specific NFC tag UIDs (or *) to run shell scripts",
            true, v -> showTaskRulesManager());
        addListRow(autoCard, "Recent Tag Scan History",
            "View recent scanned tag UIDs & NDEF payloads",
            false, v -> showTagHistorySheet());
        col.addView(autoCard);

        return sv;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Live Refreshers                                                                              */
    /* -------------------------------------------------------------------------------------------- */

    private void refreshNfcState() {
        if (mSubtitleTv == null || mStatusPillTv == null) return;
        boolean supported = mEngine.hasNfcHardware();
        boolean enabled = mEngine.isNfcEnabled();
        StudioNfcHardwareEngine.PendingTagAction pending = mEngine.getPendingAction();

        if (!supported) {
            mSubtitleTv.setText("No NFC radio detected on this device");
        } else if (!enabled) {
            mSubtitleTv.setText("NFC is OFF · Tap NFC Settings below to enable direct tag access");
        } else {
            mSubtitleTv.setText("Direct NFC Reader Active · Hold any tag against the back of your device");
        }

        if (pending != null) {
            mStatusPillTv.setText("⚡ ARMED: " + pending.description + "  (Tap to cancel)");
            mStatusPillTv.setTextColor(0xFFFFB74D);
        } else {
            String lastAction = mEngine.getLastActionResult();
            if (lastAction != null && !lastAction.isEmpty() && !lastAction.startsWith("Memory Dump")) {
                mStatusPillTv.setText(lastAction);
            } else {
                mStatusPillTv.setText("NFC: " + (!supported ? "Unavailable" : (enabled ? "Active & Listening" : "Disabled"))
                    + "   ·   Task Rules: " + mEngine.listTaskRules().size()
                    + "   ·   Scans: " + mEngine.getTagHistoryJson().length());
            }
            mStatusPillTv.setTextColor(StudioThemeEngine.getActivePalette(mActivity).primaryLight);
        }

        if (mLastTagSummaryTv != null) {
            JSONObject last = mEngine.getLastTagJson();
            if (last == null) {
                mLastTagSummaryTv.setText("Hold an NFC tag against the back of your phone to read it.\nTap here once scanned to inspect records, copy UID, or open in Byte Mixer.");
                mLastTagSummaryTv.setTextColor(0xFF9AA4B2);
            } else {
                String uid = last.optString("uid", "Unknown");
                String primary = last.optString("primary_text", "");
                int maxB = last.optInt("ndef_max_bytes", 0);
                boolean writable = last.optBoolean("ndef_writable", false);
                JSONArray techs = last.optJSONArray("techs");
                StringBuilder techStr = new StringBuilder();
                if (techs != null) {
                    for (int i = 0; i < techs.length(); i++) {
                        if (i > 0) techStr.append(", ");
                        techStr.append(techs.optString(i));
                    }
                }
                mLastTagSummaryTv.setText("UID: " + uid
                    + (maxB > 0 ? ("  ·  " + maxB + " B") : "")
                    + (writable ? "  ·  Writable" : "  ·  Read-Only")
                    + (techStr.length() > 0 ? ("\nTech: " + techStr) : "")
                    + (primary.isEmpty() ? "\nTap to inspect full tag payload" : ("\nData: " + primary)));
                mLastTagSummaryTv.setTextColor(0xFFECEFF1);
            }
        }

        if (mRfOutputTv != null && mRfOutputWrap != null) {
            String txOut = mEngine.getLastTransceiveOutput();
            if (txOut != null && !txOut.isEmpty()) {
                mRfOutputTv.setText(txOut);
                mRfOutputWrap.setVisibility(View.VISIBLE);
            }
        }

        mSyncingSwitches = true;
        try {
            if (mAutoRunSwitch != null) mAutoRunSwitch.setChecked(mEngine.isEmbeddedTaskAutoRunEnabled());
        } finally {
            mSyncingSwitches = false;
        }
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Clean Curved Material 3 Sub-Sheets (100% NFC)                                                */
    /* -------------------------------------------------------------------------------------------- */

    private void showLastTagInspector() {
        JSONObject last = mEngine.getLastTagJson();
        if (last == null) {
            Toast.makeText(mActivity, "No NFC tag scanned yet", Toast.LENGTH_SHORT).show();
            return;
        }
        String pretty;
        try { pretty = last.toString(2); } catch (Throwable t) { pretty = last.toString(); }
        final String dump = pretty;
        final String uid = last.optString("uid", "");
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("NFC Tag · " + uid)
                .setMessage(dump)
                .setPositiveButton("Copy UID", (d, w) -> copyToClipboard("NFC UID", uid))
                .setNeutralButton("Byte Mixer", (d, w) -> {
                    mDialog.dismiss();
                    new StudioCodePreviewDialog(mActivity, StudioCodePreviewDialog.CodeType.JSON,
                        dump, null, null, "nfc-tag-" + uid.replace(":", "") + ".json")
                        .preRenderAndShow(null, null);
                })
                .setNegativeButton("Close", null));
    }

    private void promptWriteTextOrUrl() {
        EditText input = makeInput("Text or URL (e.g. https://termux.dev or Hello)");
        input.setMinLines(2);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Write Text or URL to Tag")
                .setView(wrapInputs(input))
                .setPositiveButton("Write Text", (d, w) -> {
                    String t = input.getText().toString().trim();
                    if (!t.isEmpty()) {
                        Toast.makeText(mActivity, mEngine.queueOrExecuteTextWrite(t).output, Toast.LENGTH_LONG).show();
                        refreshNfcState();
                    }
                })
                .setNeutralButton("Write URL", (d, w) -> {
                    String u = input.getText().toString().trim();
                    if (!u.isEmpty()) {
                        Toast.makeText(mActivity, mEngine.queueOrExecuteUriWrite(u).output, Toast.LENGTH_LONG).show();
                        refreshNfcState();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptWriteWifiTag() {
        EditText ssidIn = makeInput("Wi-Fi Network Name (SSID)");
        EditText passIn = makeInput("Wi-Fi Password (leave empty for Open network)");
        passIn.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Write Wi-Fi Connect Tag")
                .setView(wrapInputs(ssidIn, passIn))
                .setPositiveButton("Write / Arm", (d, w) -> {
                    String ssid = ssidIn.getText().toString().trim();
                    String pass = passIn.getText().toString();
                    if (ssid.isEmpty()) {
                        Toast.makeText(mActivity, "Enter a Wi-Fi SSID", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Toast.makeText(mActivity,
                        mEngine.queueOrExecuteWifiTagWrite(ssid, pass, pass.isEmpty()).output,
                        Toast.LENGTH_LONG).show();
                    refreshNfcState();
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptWriteTaskTag() {
        EditText labelIn = makeInput("Task Name (e.g. Start SSH)");
        EditText cmdIn = makeInput("Shell Command (e.g. sshd && echo Ready)");
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Write Termux Task Tag")
                .setView(wrapInputs(labelIn, cmdIn))
                .setPositiveButton("Write / Arm", (d, w) -> {
                    String lbl = labelIn.getText().toString().trim();
                    String cmd = cmdIn.getText().toString().trim();
                    if (!cmd.isEmpty()) {
                        Toast.makeText(mActivity,
                            mEngine.queueOrExecuteTaskTagWrite(lbl.isEmpty() ? "NFC Task" : lbl, cmd).output,
                            Toast.LENGTH_LONG).show();
                        refreshNfcState();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptWriteStructuredOrRaw() {
        String[] choices = {"Contact Card (vCard)", "Custom MIME Text Payload", "Raw Binary Hex Payload"};
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Write Structured or Raw Record")
                .setItems(choices, (d, which) -> {
                    if (which == 0) {
                        EditText nameIn = makeInput("Full Name");
                        EditText phoneIn = makeInput("Phone Number (optional)");
                        EditText emailIn = makeInput("Email (optional)");
                        StudioDialogHelper.showThemedDialog(mActivity,
                            StudioDialogHelper.newThemedBuilder(mActivity)
                                .setTitle("Write Contact vCard Tag")
                                .setView(wrapInputs(nameIn, phoneIn, emailIn))
                                .setPositiveButton("Write / Arm", (d2, w2) -> {
                                    String n = nameIn.getText().toString().trim();
                                    if (!n.isEmpty()) {
                                        Toast.makeText(mActivity,
                                            mEngine.queueOrExecuteVcardWrite(n, phoneIn.getText().toString(), emailIn.getText().toString()).output,
                                            Toast.LENGTH_LONG).show();
                                        refreshNfcState();
                                    }
                                })
                                .setNegativeButton("Cancel", null));
                    } else if (which == 1) {
                        EditText mimeIn = makeInput("MIME Type (e.g. application/json)");
                        mimeIn.setText("application/json");
                        EditText dataIn = makeInput("Payload");
                        dataIn.setMinLines(2);
                        StudioDialogHelper.showThemedDialog(mActivity,
                            StudioDialogHelper.newThemedBuilder(mActivity)
                                .setTitle("Write Custom MIME Record")
                                .setView(wrapInputs(mimeIn, dataIn))
                                .setPositiveButton("Write / Arm", (d2, w2) -> {
                                    String m = mimeIn.getText().toString().trim();
                                    if (!m.isEmpty()) {
                                        Toast.makeText(mActivity,
                                            mEngine.queueOrExecuteMimeWrite(m, dataIn.getText().toString()).output,
                                            Toast.LENGTH_LONG).show();
                                        refreshNfcState();
                                    }
                                })
                                .setNegativeButton("Cancel", null));
                    } else {
                        EditText mimeIn = makeInput("MIME Type (e.g. application/octet-stream)");
                        mimeIn.setText("application/octet-stream");
                        EditText hexIn = makeInput("Hex Bytes (e.g. DE AD BE EF 01 02)");
                        StudioDialogHelper.showThemedDialog(mActivity,
                            StudioDialogHelper.newThemedBuilder(mActivity)
                                .setTitle("Write Raw Hex NDEF Record")
                                .setView(wrapInputs(mimeIn, hexIn))
                                .setPositiveButton("Write / Arm", (d2, w2) -> {
                                    Toast.makeText(mActivity,
                                        mEngine.queueOrExecuteRawHexWrite(mimeIn.getText().toString(), hexIn.getText().toString()).output,
                                        Toast.LENGTH_LONG).show();
                                    refreshNfcState();
                                })
                                .setNegativeButton("Cancel", null));
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void showEraseOrLockSheet() {
        String[] ops = {"Erase / Format Blank NDEF Tag", "Lock Tag Permanently Read-Only"};
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Tag Maintenance")
                .setItems(ops, (d, which) -> {
                    if (which == 0) {
                        Toast.makeText(mActivity, mEngine.queueOrExecuteEraseTag().output, Toast.LENGTH_LONG).show();
                        refreshNfcState();
                    } else {
                        StudioDialogHelper.showThemedDialog(mActivity,
                            StudioDialogHelper.newThemedBuilder(mActivity)
                                .setTitle("Lock Tag Permanently?")
                                .setMessage("Setting read-only lock bits is irreversible on NFC tag hardware.")
                                .setPositiveButton("Lock Read-Only", (d2, w2) -> {
                                    Toast.makeText(mActivity, mEngine.queueOrExecuteLockReadOnly().output, Toast.LENGTH_LONG).show();
                                    refreshNfcState();
                                })
                                .setNegativeButton("Cancel", null));
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void showTaskRulesManager() {
        List<StudioNfcHardwareEngine.NfcTaskRule> rules = mEngine.listTaskRules();
        String[] items = new String[rules.size() + 1];
        items[0] = "+ Bind New UID -> Termux Command";
        for (int i = 0; i < rules.size(); i++) {
            StudioNfcHardwareEngine.NfcTaskRule r = rules.get(i);
            items[i + 1] = r.label + " [" + r.uidHex + "]  →  " + r.command;
        }
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("NFC UID Task Rules")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        promptAddTaskRule();
                    } else {
                        StudioNfcHardwareEngine.NfcTaskRule chosen = rules.get(which - 1);
                        StudioDialogHelper.showThemedDialog(mActivity,
                            StudioDialogHelper.newThemedBuilder(mActivity)
                                .setTitle(chosen.label)
                                .setMessage("UID: " + chosen.uidHex + "\nCommand: " + chosen.command)
                                .setPositiveButton("Run Now", (d2, w2) -> {
                                    mDialog.dismiss();
                                    mEngine.executeCommandInTerminal(mActivity, chosen.command, chosen.label);
                                })
                                .setNeutralButton("Remove", (d2, w2) -> {
                                    mEngine.removeTaskRule(chosen.uidHex);
                                    refreshNfcState();
                                })
                                .setNegativeButton("Close", null));
                    }
                })
                .setNegativeButton("Close", null));
    }

    private void promptAddTaskRule() {
        JSONObject last = mEngine.getLastTagJson();
        EditText uidIn = makeInput("Tag UID Hex (or * for any tag)");
        if (last != null) uidIn.setText(last.optString("uid", ""));
        EditText lblIn = makeInput("Task Label");
        EditText cmdIn = makeInput("Termux Shell Command");
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Bind NFC UID Task")
                .setView(wrapInputs(uidIn, lblIn, cmdIn))
                .setPositiveButton("Save", (d, w) -> {
                    String uid = uidIn.getText().toString().trim();
                    String lbl = lblIn.getText().toString().trim();
                    String cmd = cmdIn.getText().toString().trim();
                    if (!uid.isEmpty() && !cmd.isEmpty()) {
                        mEngine.upsertTaskRule(new StudioNfcHardwareEngine.NfcTaskRule(
                            uid, lbl.isEmpty() ? uid : lbl, cmd, true));
                        refreshNfcState();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void showTagHistorySheet() {
        JSONArray hist = mEngine.getTagHistoryJson();
        if (hist.length() == 0) {
            Toast.makeText(mActivity, "No NFC tags scanned yet", Toast.LENGTH_SHORT).show();
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("MMM d HH:mm", Locale.US);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hist.length(); i++) {
            JSONObject o = hist.optJSONObject(i);
            if (o == null) continue;
            sb.append("• ").append(o.optString("uid"))
                .append("  (").append(fmt.format(new Date(o.optLong("timestamp_ms")))).append(")");
            String t = o.optString("primary_text", "");
            if (!t.isEmpty()) sb.append("\n  ").append(t);
            sb.append('\n');
        }
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Recent NFC Scans (" + hist.length() + ")")
                .setMessage(sb.toString().trim())
                .setPositiveButton("Clear History", (d, w) -> {
                    mEngine.clearTagHistory();
                    refreshNfcState();
                })
                .setNegativeButton("Close", null));
    }

    private void showMonospaceModal(@NonNull String title, @NonNull String content) {
        TextView tv = new TextView(mActivity);
        tv.setText(content);
        tv.setTextColor(0xFFECEFF1);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF101318);
        bg.setCornerRadius(dp(14));
        tv.setBackground(bg);
        ScrollView sv = new ScrollView(mActivity);
        sv.setPadding(dp(18), dp(10), dp(18), dp(6));
        sv.addView(tv);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("Copy", (d, w) -> copyToClipboard(title, content))
                .setNegativeButton("Close", null));
    }

    private void openNfcSystemSettings() {
        try {
            mActivity.startActivity(new Intent(Settings.ACTION_NFC_SETTINGS));
        } catch (Throwable ignored) {
            try { mActivity.startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS)); } catch (Throwable ignored2) {}
        }
    }

    private void openNfcJsonInByteMixer() {
        try {
            JSONObject payload = new JSONObject();
            payload.put("nfc_hardware", mEngine.hasNfcHardware());
            payload.put("nfc_enabled", mEngine.isNfcEnabled());
            payload.put("reader_mode_active", mEngine.isReaderModeActive());
            payload.put("auto_run_embedded_tasks", mEngine.isEmbeddedTaskAutoRunEnabled());
            if (mEngine.getLastTagJson() != null) payload.put("last_tag", mEngine.getLastTagJson());
            if (mEngine.getLastTransceiveOutput() != null) payload.put("last_rf_transceive", mEngine.getLastTransceiveOutput());
            if (mEngine.getLastMemoryDumpOutput() != null) payload.put("last_memory_dump", mEngine.getLastMemoryDumpOutput());
            JSONArray rules = new JSONArray();
            for (StudioNfcHardwareEngine.NfcTaskRule r : mEngine.listTaskRules()) rules.put(r.toJson());
            payload.put("uid_task_rules", rules);
            payload.put("tag_history", mEngine.getTagHistoryJson());
            mDialog.dismiss();
            new StudioCodePreviewDialog(
                mActivity,
                StudioCodePreviewDialog.CodeType.JSON,
                payload.toString(2),
                null,
                null,
                "nfc-suite-status.json").preRenderAndShow(null, null);
        } catch (Throwable ignored) {}
    }

    private void copyToClipboard(@NonNull String label, @NonNull String text) {
        ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(mActivity, "Copied", Toast.LENGTH_SHORT).show();
        }
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Clean Material 3 Curved UI Builders                                                          */
    /* -------------------------------------------------------------------------------------------- */

    private void selectPage(@NonNull Page page, int accent) {
        mPage = page;
        mStudioScroll.setVisibility(page == Page.TAG_STUDIO ? View.VISIBLE : View.GONE);
        mRfScroll.setVisibility(page == Page.RAW_RF_TASKS ? View.VISIBLE : View.GONE);
        styleSegmentPill(mPillStudio, page == Page.TAG_STUDIO, accent);
        styleSegmentPill(mPillRf, page == Page.RAW_RF_TASKS, accent);
    }

    private void applyCurvedWindowBounds() {
        if (mDialog == null || mDialog.getWindow() == null) return;
        Window w = mDialog.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.width = Math.max(dp(300), dm.widthPixels - dp(28));
        lp.height = Math.min((int) (dm.heightPixels * 0.82f), dp(660));
        lp.gravity = Gravity.CENTER;
        lp.dimAmount = 0.72f;
        w.setAttributes(lp);
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void addSectionLabel(@NonNull LinearLayout parent, @NonNull String text) {
        TextView tv = new TextView(mActivity);
        tv.setText(text);
        tv.setTextColor(0xFF7D8590);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(4), dp(6), dp(4), dp(6));
        parent.addView(tv);
    }

    @NonNull
    private LinearLayout createSurfaceCard() {
        LinearLayout card = new LinearLayout(mActivity);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1D232A);
        bg.setCornerRadius(dp(20));
        bg.setStroke(dp(1), 0xFF2D333B);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        card.setLayoutParams(lp);
        return card;
    }

    private void addHairlineDivider(@NonNull LinearLayout card) {
        View div = new View(mActivity);
        div.setBackgroundColor(0xFF282F38);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dLp.leftMargin = dp(14);
        dLp.rightMargin = dp(14);
        card.addView(div, dLp);
    }

    private void addListRow(@NonNull LinearLayout card,
                            @NonNull String title,
                            @NonNull String subtitle,
                            boolean addDivider,
                            @NonNull View.OnClickListener click) {
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));
        row.setOnClickListener(click);

        LinearLayout textCol = new LinearLayout(mActivity);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(mActivity);
        t.setText(title);
        t.setTextColor(0xFFECEFF1);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        textCol.addView(t);

        TextView s = new TextView(mActivity);
        s.setText(subtitle);
        s.setTextColor(0xFF9AA4B2);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        s.setPadding(0, dp(2), 0, 0);
        textCol.addView(s);
        row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chevron = new TextView(mActivity);
        chevron.setText("›");
        chevron.setTextColor(0xFF7D8590);
        chevron.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        chevron.setPadding(dp(8), 0, 0, 0);
        row.addView(chevron);
        card.addView(row);
        if (addDivider) addHairlineDivider(card);
    }

    @NonNull
    private SwitchCompat addSwitchRow(@NonNull LinearLayout card,
                                      @NonNull String title,
                                      @NonNull String subtitle,
                                      int accent,
                                      boolean addDivider) {
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(11), dp(12), dp(11));

        LinearLayout textCol = new LinearLayout(mActivity);
        textCol.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(mActivity);
        t.setText(title);
        t.setTextColor(0xFFECEFF1);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        textCol.addView(t);

        TextView s = new TextView(mActivity);
        s.setText(subtitle);
        s.setTextColor(0xFF9AA4B2);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        s.setPadding(0, dp(2), 0, 0);
        textCol.addView(s);
        row.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        SwitchCompat sw = new SwitchCompat(mActivity);
        sw.setThumbTintList(new ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{accent, 0xFF8B949E}));
        sw.setTrackTintList(new ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{(accent & 0x00FFFFFF) | 0x66000000, 0xFF30363D}));
        row.addView(sw);
        card.addView(row);
        if (addDivider) addHairlineDivider(card);
        return sw;
    }

    @NonNull
    private TextView createSegmentPill(@NonNull String label) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(10), dp(8), dp(10), dp(8));
        return tv;
    }

    private void styleSegmentPill(@NonNull TextView pill, boolean active, int accent) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(active ? accent : Color.TRANSPARENT);
        pill.setBackground(bg);
        pill.setTextColor(active ? 0xFF101318 : 0xFF9AA4B2);
    }

    @NonNull
    private Button createFooterPill(@NonNull String label, int bgColor, int textColor) {
        Button b = new Button(mActivity);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(textColor);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(999));
        b.setBackground(bg);
        return b;
    }

    @NonNull
    private TextView makeMiniPill(@NonNull String label, int textColor, int bgColor) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(999));
        tv.setBackground(bg);
        return tv;
    }

    private void styleMiniPill(@NonNull TextView tv, boolean active, int accent) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        bg.setColor(active ? accent : 0xFF252A30);
        tv.setTextColor(active ? 0xFF101318 : 0xFFECEFF1);
        tv.setBackground(bg);
    }

    @NonNull
    private EditText makeInput(@NonNull String hint) {
        EditText et = new EditText(mActivity);
        et.setHint(hint);
        et.setHintTextColor(0xFF8B949E);
        et.setTextColor(0xFFECEFF1);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        et.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF232832);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), 0xFF343C47);
        et.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        et.setLayoutParams(lp);
        return et;
    }

    @NonNull
    private LinearLayout wrapInputs(@NonNull View... views) {
        LinearLayout box = new LinearLayout(mActivity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(4));
        for (View v : views) box.addView(v);
        return box;
    }

    private int dp(int v) {
        return StudioThemeEngine.dpToPx(mActivity, v);
    }
}
