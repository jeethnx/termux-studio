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
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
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
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.SwitchCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Simple, curved Material 3 <b>NFC &amp; Hardware Suite</b> matching {@link StudioProxyDialog}.
 *
 * <p>Completely separate from USB/OTG and Wired ADB. Uses a clean 2-pill switcher
 * (<b>NFC</b> | <b>Hardware</b>) with spacious Material 3 list cards and progressive sub-sheets:</p>
 * <ul>
 *   <li><b>NFC:</b> Live foreground tag reader, Write Text / URL / Wi-Fi WSC / Contact vCard /
 *       Executable Termux Task / Custom MIME, 1-tap Clone Last Scanned Tag, Scan History,
 *       Raw RF &amp; ISO-DEP APDU transceive, Erase / Permanent Read-Only Lock, and UID -> Termux
 *       Task Rules.</li>
 *   <li><b>Hardware:</b> Torch switch + Android 13+ brightness slider + SOS Morse beacon,
 *       Precision Haptics Studio, Infrared (IR) Transmitter, Audio &amp; Ringer controls, and
 *       Live Filtered Sensor Telemetry with Byte Mixer export.</li>
 * </ul>
 */
public final class StudioHardwareSuiteDialog {

    private enum Page {
        NFC,
        HARDWARE
    }

    private final Activity mActivity;
    private final StudioNfcHardwareEngine mEngine;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private Dialog mDialog;
    private Page mPage = Page.NFC;
    private TextView mSubtitleTv;
    private TextView mStatusPillTv;
    private TextView mPillNfc;
    private TextView mPillHw;
    private View mNfcScroll;
    private View mHwScroll;

    // Live references updated on tag discovery / sensor tick
    private TextView mLastTagSummaryTv;
    private SwitchCompat mAutoRunSwitch;
    private SwitchCompat mTorchSwitch;
    private TextView mLiveSensorsTv;
    private boolean mSyncingSwitches = false;

    private final StudioNfcHardwareEngine.Listener mListener = event -> {
        refreshHeaderAndNfc();
        refreshHardwareSwitches();
    };

    private final Runnable mSensorTick = new Runnable() {
        @Override
        public void run() {
            if (mDialog == null || !mDialog.isShowing()) return;
            if (mPage == Page.HARDWARE) refreshSensorsCard();
            mHandler.postDelayed(this, 500L);
        }
    };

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

        // Clean M3 Header (matches Proxy Dashboard)
        TextView titleTv = new TextView(mActivity);
        titleTv.setText("NFC & Hardware");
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
            }
        });
        root.addView(mStatusPillTv);

        // Simple 2-Pill Segment Toggle (NFC | Hardware)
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

        mPillNfc = createSegmentPill("NFC Tags & Tasks");
        mPillHw = createSegmentPill("Hardware & Sensors");
        seg.addView(mPillNfc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        seg.addView(mPillHw, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Body Pages
        android.widget.FrameLayout body = new android.widget.FrameLayout(mActivity);
        mNfcScroll = buildNfcPage(accent);
        mHwScroll = buildHardwarePage(accent);
        body.addView(mNfcScroll);
        body.addView(mHwScroll);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        bodyLp.bottomMargin = dp(12);
        root.addView(body, bodyLp);

        // Footer Pills (matches Proxy Dashboard)
        LinearLayout footer = new LinearLayout(mActivity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        Button jsonBtn = createFooterPill("Inspect JSON", 0xFF252A30, accent);
        jsonBtn.setOnClickListener(v -> openTelemetryInByteMixer());

        Button closeBtn = createFooterPill("Close", accent, 0xFF101318);
        closeBtn.setOnClickListener(v -> mDialog.dismiss());

        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        fLp.leftMargin = dp(8);
        footer.addView(jsonBtn, fLp);
        footer.addView(closeBtn, fLp);
        root.addView(footer);

        mPillNfc.setOnClickListener(v -> selectPage(Page.NFC, accent));
        mPillHw.setOnClickListener(v -> selectPage(Page.HARDWARE, accent));

        StudioFontHelper.applyGlobalFont(mActivity, root);
        if (mLiveSensorsTv != null) mLiveSensorsTv.setTypeface(Typeface.MONOSPACE);

        mDialog.setContentView(root);
        mDialog.setOnDismissListener(d -> {
            mHandler.removeCallbacksAndMessages(null);
            mEngine.removeListener(mListener);
            mEngine.stopLiveSensorStreaming();
        });

        mEngine.addListener(mListener);
        mEngine.enableForegroundReader(mActivity);
        mEngine.startLiveSensorStreaming();
        refreshHeaderAndNfc();
        refreshHardwareSwitches();
        refreshSensorsCard();
        selectPage(Page.NFC, accent);

        mDialog.show();
        applyCurvedWindowBounds();
        mHandler.postDelayed(mSensorTick, 500L);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Page 1: Simple Curved M3 NFC Tags & Automation                                               */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    private View buildNfcPage(int accent) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        sv.addView(col);

        // Last Scanned Tag Card
        addSectionLabel(col, "LAST SCANNED TAG");
        LinearLayout scanCard = createSurfaceCard();
        scanCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        mLastTagSummaryTv = new TextView(mActivity);
        mLastTagSummaryTv.setTextColor(0xFFECEFF1);
        mLastTagSummaryTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mLastTagSummaryTv.setLineSpacing(dp(2), 1.08f);
        scanCard.addView(mLastTagSummaryTv);
        scanCard.setOnClickListener(v -> showLastTagInspector());
        col.addView(scanCard);

        // Write & Control NFC Tag Card
        addSectionLabel(col, "WRITE, CLONE & CONTROL");
        LinearLayout writeCard = createSurfaceCard();
        addListRow(writeCard, "Write Text or Web URL",
            "Write plain text, link, tel: or mailto: NDEF record",
            true, v -> promptWriteTextOrUrl());
        addListRow(writeCard, "Write Wi-Fi Connect Tag",
            "Create a tap-to-join Wi-Fi credential NFC tag (WSC)",
            true, v -> promptWriteWifiTag());
        addListRow(writeCard, "Write Termux Task Tag",
            "Embed an executable shell command directly on the tag",
            true, v -> promptWriteTaskTag());
        addListRow(writeCard, "Write Contact vCard or Custom MIME",
            "Store a contact card (text/vcard) or any MIME payload",
            true, v -> promptWriteVcardOrMime());
        addListRow(writeCard, "Clone Last Scanned Tag",
            "Copy NDEF records from your last scanned tag onto a new tag",
            true, v -> {
                StudioUsbOtgBridge.CommandResult r = mEngine.queueOrExecuteCloneLastTag();
                Toast.makeText(mActivity, r.output, Toast.LENGTH_LONG).show();
                refreshHeaderAndNfc();
            });
        addListRow(writeCard, "Raw RF & ISO-DEP APDU Transceive",
            "Send custom hex frames over IsoDep, NfcA/B/F/V or Mifare",
            true, v -> promptRawTransceive());
        addListRow(writeCard, "Erase Tag or Lock Read-Only",
            "Format blank NDEF or permanently lock tag hardware",
            false, v -> showEraseOrLockSheet());
        col.addView(writeCard);

        // Automation & History Card
        addSectionLabel(col, "AUTOMATION & HISTORY");
        LinearLayout autoCard = createSurfaceCard();
        mAutoRunSwitch = addSwitchRow(autoCard, "Auto-Run Embedded Task Tags",
            "Execute Termux Task tags automatically on tap", accent, true);
        mAutoRunSwitch.setOnCheckedChangeListener((b, isChecked) -> {
            if (mSyncingSwitches) return;
            mEngine.setEmbeddedTaskAutoRunEnabled(isChecked);
        });
        addListRow(autoCard, "UID -> Termux Task Rules",
            "Bind specific NFC tag UIDs (or *) to run shell scripts",
            true, v -> showTaskRulesManager());
        addListRow(autoCard, "Recent Tag Scan History",
            "Inspect recent scanned UIDs & copy or export to Byte Mixer",
            true, v -> showTagHistorySheet());
        addListRow(autoCard, "Android NFC Settings",
            "Toggle on-device NFC adapter ON or OFF",
            false, v -> openNfcSystemSettings());
        col.addView(autoCard);

        return sv;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Page 2: Simple Curved M3 Hardware Controls & Live Sensors                                    */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    private View buildHardwarePage(int accent) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        sv.addView(col);

        // Torch & Lighting Card
        addSectionLabel(col, "TORCH & LIGHTING");
        LinearLayout torchCard = createSurfaceCard();
        mTorchSwitch = addSwitchRow(torchCard, "Camera Flashlight / Torch",
            mEngine.hasTorchHardware() ? "Instant torch ON/OFF control" : "No flash hardware reported",
            accent, true);
        mTorchSwitch.setOnCheckedChangeListener((b, isChecked) -> {
            if (mSyncingSwitches) return;
            StudioUsbOtgBridge.CommandResult r =
                mEngine.setTorchState(isChecked, mEngine.getCurrentTorchPercent());
            Toast.makeText(mActivity, r.output, Toast.LENGTH_SHORT).show();
            refreshHardwareSwitches();
        });

        if (mEngine.getMaxTorchStrength() > 1) {
            LinearLayout sliderWrap = new LinearLayout(mActivity);
            sliderWrap.setOrientation(LinearLayout.VERTICAL);
            sliderWrap.setPadding(dp(14), dp(8), dp(14), dp(10));
            TextView lvlTv = new TextView(mActivity);
            lvlTv.setText("Torch Brightness · " + mEngine.getCurrentTorchPercent() + "%");
            lvlTv.setTextColor(0xFF9AA4B2);
            lvlTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            sliderWrap.addView(lvlTv);

            SeekBar sb = new SeekBar(mActivity);
            sb.setMax(99);
            sb.setProgress(Math.max(0, mEngine.getCurrentTorchPercent() - 1));
            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    int pct = progress + 1;
                    lvlTv.setText("Torch Brightness · " + pct + "%");
                    if (fromUser && mEngine.isTorchEnabled()) {
                        mEngine.setTorchState(true, pct);
                    }
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {}
            });
            sliderWrap.addView(sb);
            torchCard.addView(sliderWrap);
            addHairlineDivider(torchCard);
        }

        addListRow(torchCard, "SOS Morse Flash Beacon",
            "Toggle (... --- ...) emergency flashlight signal",
            false, v -> Toast.makeText(mActivity, mEngine.triggerTorchSosBeacon().output, Toast.LENGTH_SHORT).show());
        col.addView(torchCard);

        // Haptics, Audio & IR Card
        addSectionLabel(col, "HAPTICS, AUDIO & INFRARED");
        LinearLayout ctrlCard = createSurfaceCard();
        addListRow(ctrlCard, "Haptics & Vibration Studio",
            "Crisp click, double pulse, heavy impact, SOS & custom waveform",
            true, v -> showHapticsSheet());
        addListRow(ctrlCard, "Audio & Ringer Quick Control",
            "Adjust media volume or switch Normal / Vibrate / Silent",
            true, v -> showAudioRingerSheet());
        addListRow(ctrlCard, "Infrared (IR) Blaster",
            mEngine.hasIrEmitter()
                ? "Transmit 38 kHz / custom IR pulse frames"
                : "No built-in IR emitter reported on this device",
            false, v -> promptTransmitIr());
        col.addView(ctrlCard);

        // Live Sensors Card
        addSectionLabel(col, "LIVE SENSORS & TELEMETRY");
        LinearLayout sensCard = createSurfaceCard();
        sensCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        mLiveSensorsTv = new TextView(mActivity);
        mLiveSensorsTv.setTextColor(0xFFECEFF1);
        mLiveSensorsTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mLiveSensorsTv.setTypeface(Typeface.MONOSPACE);
        mLiveSensorsTv.setLineSpacing(dp(2), 1.15f);
        mLiveSensorsTv.setTextIsSelectable(true);
        sensCard.addView(mLiveSensorsTv);
        col.addView(sensCard);

        return sv;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Live Refreshers                                                                              */
    /* -------------------------------------------------------------------------------------------- */

    private void refreshHeaderAndNfc() {
        if (mSubtitleTv == null || mStatusPillTv == null) return;
        boolean supported = mEngine.hasNfcHardware();
        boolean enabled = mEngine.isNfcEnabled();
        StudioNfcHardwareEngine.PendingTagAction pending = mEngine.getPendingAction();

        if (!supported) {
            mSubtitleTv.setText("NFC CLI & Hardware Bridge Ready · Hold tag on NFC-capable devices");
        } else if (!enabled) {
            mSubtitleTv.setText("NFC Adapter Disabled · Tap Android NFC Settings below to turn ON");
        } else {
            mSubtitleTv.setText("NFC Reader Active · Hold any tag against the back of your device");
        }

        if (pending != null) {
            mStatusPillTv.setText("⚡ ARMED: " + pending.description + "  (Tap here to cancel)");
            mStatusPillTv.setTextColor(0xFFFFB74D);
        } else {
            JSONObject hw = mEngine.getFullHardwareStatusJson();
            JSONObject batt = hw.optJSONObject("battery");
            String battStr = batt != null ? (batt.optInt("percent") + "% · " + batt.optDouble("temp_c") + "°C") : "n/a";
            mStatusPillTv.setText("NFC: " + (!supported ? "Ready" : (enabled ? "Active" : "Off"))
                + "   ·   Task Rules: " + mEngine.listTaskRules().size()
                + "   ·   Battery: " + battStr);
            mStatusPillTv.setTextColor(StudioThemeEngine.getActivePalette(mActivity).primaryLight);
        }

        if (mLastTagSummaryTv != null) {
            JSONObject last = mEngine.getLastTagJson();
            if (last == null) {
                mLastTagSummaryTv.setText("Waiting for NFC tag tap…\nTap here after scanning to inspect full NDEF records or copy UID.");
                mLastTagSummaryTv.setTextColor(0xFF9AA4B2);
            } else {
                String uid = last.optString("uid", "Unknown");
                String primary = last.optString("primary_text", "");
                int maxB = last.optInt("ndef_max_bytes", 0);
                boolean writable = last.optBoolean("ndef_writable", false);
                mLastTagSummaryTv.setText("UID: " + uid + (maxB > 0 ? ("  ·  " + maxB + " B") : "")
                    + (writable ? "  ·  Writable" : "")
                    + (primary.isEmpty() ? "\nTap to view full tag records" : ("\n" + primary)));
                mLastTagSummaryTv.setTextColor(0xFFECEFF1);
            }
        }
    }

    private void refreshHardwareSwitches() {
        mSyncingSwitches = true;
        try {
            if (mAutoRunSwitch != null) mAutoRunSwitch.setChecked(mEngine.isEmbeddedTaskAutoRunEnabled());
            if (mTorchSwitch != null) mTorchSwitch.setChecked(mEngine.isTorchEnabled());
        } finally {
            mSyncingSwitches = false;
        }
    }

    private void refreshSensorsCard() {
        if (mLiveSensorsTv == null) return;
        StringBuilder sb = new StringBuilder();
        JSONObject hw = mEngine.getFullHardwareStatusJson();
        JSONObject batt = hw.optJSONObject("battery");
        if (batt != null) {
            sb.append("Battery:  ").append(batt.optInt("percent")).append("% · ")
                .append(batt.optDouble("temp_c")).append(" °C · ")
                .append(String.format(Locale.US, "%.2f V", batt.optDouble("voltage_v"))).append('\n');
        }
        if (hw.has("thermal_status")) {
            sb.append("Thermal:  ").append(hw.optString("thermal_status")).append('\n');
        }
        sb.append("MediaVol: ").append(hw.optString("media_volume", "n/a")).append('\n');
        Map<String, String> readings = mEngine.getFormattedLiveSensorReadings();
        if (!readings.isEmpty()) {
            sb.append('\n');
            for (Map.Entry<String, String> e : readings.entrySet()) {
                sb.append(String.format(Locale.US, "%-14s %s\n", e.getKey() + ":", e.getValue()));
            }
        }
        mLiveSensorsTv.setText(sb.toString().trim());
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Clean Curved Material 3 Sub-Sheets                                                           */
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
                .setPositiveButton("Copy UID", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("NFC UID", uid));
                        Toast.makeText(mActivity, "Copied UID " + uid, Toast.LENGTH_SHORT).show();
                    }
                })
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
                        refreshHeaderAndNfc();
                    }
                })
                .setNeutralButton("Write URL", (d, w) -> {
                    String u = input.getText().toString().trim();
                    if (!u.isEmpty()) {
                        Toast.makeText(mActivity, mEngine.queueOrExecuteUriWrite(u).output, Toast.LENGTH_LONG).show();
                        refreshHeaderAndNfc();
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
                .setPositiveButton("Arm / Write", (d, w) -> {
                    String ssid = ssidIn.getText().toString().trim();
                    String pass = passIn.getText().toString();
                    if (ssid.isEmpty()) {
                        Toast.makeText(mActivity, "Enter a Wi-Fi SSID", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Toast.makeText(mActivity,
                        mEngine.queueOrExecuteWifiTagWrite(ssid, pass, pass.isEmpty()).output,
                        Toast.LENGTH_LONG).show();
                    refreshHeaderAndNfc();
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
                .setPositiveButton("Arm / Write", (d, w) -> {
                    String lbl = labelIn.getText().toString().trim();
                    String cmd = cmdIn.getText().toString().trim();
                    if (!cmd.isEmpty()) {
                        Toast.makeText(mActivity,
                            mEngine.queueOrExecuteTaskTagWrite(lbl.isEmpty() ? "NFC Task" : lbl, cmd).output,
                            Toast.LENGTH_LONG).show();
                        refreshHeaderAndNfc();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptWriteVcardOrMime() {
        String[] choices = {"Contact Card (vCard)", "Custom MIME Payload"};
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Write Structured Record")
                .setItems(choices, (d, which) -> {
                    if (which == 0) {
                        EditText nameIn = makeInput("Full Name");
                        EditText phoneIn = makeInput("Phone Number (optional)");
                        EditText emailIn = makeInput("Email (optional)");
                        StudioDialogHelper.showThemedDialog(mActivity,
                            StudioDialogHelper.newThemedBuilder(mActivity)
                                .setTitle("Write Contact vCard Tag")
                                .setView(wrapInputs(nameIn, phoneIn, emailIn))
                                .setPositiveButton("Arm / Write", (d2, w2) -> {
                                    String n = nameIn.getText().toString().trim();
                                    if (!n.isEmpty()) {
                                        Toast.makeText(mActivity,
                                            mEngine.queueOrExecuteVcardWrite(n, phoneIn.getText().toString(), emailIn.getText().toString()).output,
                                            Toast.LENGTH_LONG).show();
                                        refreshHeaderAndNfc();
                                    }
                                })
                                .setNegativeButton("Cancel", null));
                    } else {
                        EditText mimeIn = makeInput("MIME Type (e.g. application/json)");
                        mimeIn.setText("application/json");
                        EditText dataIn = makeInput("Payload");
                        dataIn.setMinLines(2);
                        StudioDialogHelper.showThemedDialog(mActivity,
                            StudioDialogHelper.newThemedBuilder(mActivity)
                                .setTitle("Write Custom MIME Record")
                                .setView(wrapInputs(mimeIn, dataIn))
                                .setPositiveButton("Arm / Write", (d2, w2) -> {
                                    String m = mimeIn.getText().toString().trim();
                                    if (!m.isEmpty()) {
                                        Toast.makeText(mActivity,
                                            mEngine.queueOrExecuteMimeWrite(m, dataIn.getText().toString()).output,
                                            Toast.LENGTH_LONG).show();
                                        refreshHeaderAndNfc();
                                    }
                                })
                                .setNegativeButton("Cancel", null));
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptRawTransceive() {
        EditText hexIn = makeInput("Hex APDU / RF bytes (e.g. 00 A4 04 00 00)");
        hexIn.setText("00 A4 04 00 00");
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Raw RF / ISO-DEP APDU Transceive")
                .setView(wrapInputs(hexIn))
                .setPositiveButton("Arm / Transceive", (d, w) -> {
                    String hex = hexIn.getText().toString().trim();
                    if (!hex.isEmpty()) {
                        Toast.makeText(mActivity, mEngine.queueOrExecuteRawTransceive(hex).output, Toast.LENGTH_LONG).show();
                        refreshHeaderAndNfc();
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
                        refreshHeaderAndNfc();
                    } else {
                        StudioDialogHelper.showThemedDialog(mActivity,
                            StudioDialogHelper.newThemedBuilder(mActivity)
                                .setTitle("Lock Tag Permanently?")
                                .setMessage("Setting read-only lock bits is irreversible on NFC tag hardware.")
                                .setPositiveButton("Lock Read-Only", (d2, w2) -> {
                                    Toast.makeText(mActivity, mEngine.queueOrExecuteLockReadOnly().output, Toast.LENGTH_LONG).show();
                                    refreshHeaderAndNfc();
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
                                    refreshHeaderAndNfc();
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
                        refreshHeaderAndNfc();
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
                .setPositiveButton("Clear History", (d, w) -> mEngine.clearTagHistory())
                .setNegativeButton("Close", null));
    }

    private void showHapticsSheet() {
        String[] presets = {"Crisp Click", "Double Pulse", "Heavy Impact", "SOS Vibration", "Custom Pulse…"};
        String[] keys = {"click", "double", "heavy", "sos", "custom"};
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Haptics & Vibration Studio")
                .setItems(presets, (d, which) -> {
                    if (!"custom".equals(keys[which])) {
                        Toast.makeText(mActivity, mEngine.triggerHapticPreset(keys[which]).output, Toast.LENGTH_SHORT).show();
                    } else {
                        EditText durIn = makeInput("Duration ms (10-5000)");
                        durIn.setInputType(InputType.TYPE_CLASS_NUMBER);
                        durIn.setText("140");
                        EditText ampIn = makeInput("Amplitude (1-255)");
                        ampIn.setInputType(InputType.TYPE_CLASS_NUMBER);
                        ampIn.setText("220");
                        StudioDialogHelper.showThemedDialog(mActivity,
                            StudioDialogHelper.newThemedBuilder(mActivity)
                                .setTitle("Custom Haptic Pulse")
                                .setView(wrapInputs(durIn, ampIn))
                                .setPositiveButton("Vibrate", (d2, w2) -> {
                                    long ms = StudioUsbOtgBridge.parseIntFlex(durIn.getText().toString(), 140);
                                    int amp = StudioUsbOtgBridge.parseIntFlex(ampIn.getText().toString(), 220);
                                    Toast.makeText(mActivity, mEngine.triggerCustomVibration(ms, amp).output, Toast.LENGTH_SHORT).show();
                                })
                                .setNegativeButton("Cancel", null));
                    }
                })
                .setNegativeButton("Close", null));
    }

    private void showAudioRingerSheet() {
        String[] opts = {
            "Media Volume: 100%",
            "Media Volume: 50%",
            "Media Volume: Mute (0%)",
            "Ringer: Normal",
            "Ringer: Vibrate",
            "Ringer: Silent"
        };
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Audio & Ringer Control")
                .setItems(opts, (d, which) -> {
                    StudioUsbOtgBridge.CommandResult r;
                    switch (which) {
                        case 0: r = mEngine.setMediaVolumePercent(100); break;
                        case 1: r = mEngine.setMediaVolumePercent(50); break;
                        case 2: r = mEngine.setMediaVolumePercent(0); break;
                        case 3: r = mEngine.setRingerMode(AudioManager.RINGER_MODE_NORMAL); break;
                        case 4: r = mEngine.setRingerMode(AudioManager.RINGER_MODE_VIBRATE); break;
                        default: r = mEngine.setRingerMode(AudioManager.RINGER_MODE_SILENT); break;
                    }
                    Toast.makeText(mActivity, r.output, Toast.LENGTH_SHORT).show();
                    refreshSensorsCard();
                })
                .setNegativeButton("Close", null));
    }

    private void promptTransmitIr() {
        EditText hzIn = makeInput("Carrier Frequency Hz (default 38000)");
        hzIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        hzIn.setText("38000");
        EditText patIn = makeInput("Pulse durations µs (comma-separated)");
        patIn.setText("9000,4500,560,560,560,1690,560");
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Infrared (IR) Transmitter")
                .setView(wrapInputs(hzIn, patIn))
                .setPositiveButton("Transmit", (d, w) -> {
                    int hz = StudioUsbOtgBridge.parseIntFlex(hzIn.getText().toString(), 38000);
                    Toast.makeText(mActivity,
                        mEngine.transmitInfrared(hz, patIn.getText().toString()).output,
                        Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Cancel", null));
    }

    private void openNfcSystemSettings() {
        try {
            mActivity.startActivity(new Intent(Settings.ACTION_NFC_SETTINGS));
        } catch (Throwable ignored) {
            try { mActivity.startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS)); } catch (Throwable ignored2) {}
        }
    }

    private void openTelemetryInByteMixer() {
        try {
            JSONObject payload = mEngine.getFullHardwareStatusJson();
            payload.put("live_sensors", mEngine.sampleSensorsJsonBlocking(120));
            payload.put("tag_history", mEngine.getTagHistoryJson());
            mDialog.dismiss();
            new StudioCodePreviewDialog(
                mActivity,
                StudioCodePreviewDialog.CodeType.JSON,
                payload.toString(2),
                null,
                null,
                "nfc-hardware-status.json").preRenderAndShow(null, null);
        } catch (Throwable ignored) {}
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Clean Material 3 Curved UI Builders (Unified with Proxy Dashboard & Settings)                */
    /* -------------------------------------------------------------------------------------------- */

    private void selectPage(@NonNull Page page, int accent) {
        mPage = page;
        mNfcScroll.setVisibility(page == Page.NFC ? View.VISIBLE : View.GONE);
        mHwScroll.setVisibility(page == Page.HARDWARE ? View.VISIBLE : View.GONE);
        styleSegmentPill(mPillNfc, page == Page.NFC, accent);
        styleSegmentPill(mPillHw, page == Page.HARDWARE, accent);
        if (page == Page.HARDWARE) refreshSensorsCard();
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
            new int[]{(accent & 0x00FFFFFF) | 0x55000000, 0xFF30363D}));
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
        tv.setPadding(dp(10), dp(8), dp(10), dp(8));
        return tv;
    }

    private void styleSegmentPill(@NonNull TextView tv, boolean active, int accent) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        if (active) {
            bg.setColor(accent);
            tv.setTextColor(0xFF101318);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            bg.setColor(Color.TRANSPARENT);
            tv.setTextColor(0xFF9AA4B2);
            tv.setTypeface(Typeface.DEFAULT);
        }
        tv.setBackground(bg);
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
