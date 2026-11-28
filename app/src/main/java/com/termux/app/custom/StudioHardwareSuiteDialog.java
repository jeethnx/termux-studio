package com.termux.app.custom;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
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
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Simple, curved Material 3 <b>On-Device NFC Tag &amp; Accessible Hardware Features Suite</b>.
 *
 * <p>Provides 4 unified pill tabs:</p>
 * <ul>
 *   <li><b>NFC Tag</b>: Live foreground reader, UID/tech/NDEF inspector, Write Text / URI / MIME /
 *       Termux Task tag, Erase NDEF, Lock Read-Only, and Raw RF/APDU transceive.</li>
 *   <li><b>NFC Tasks</b>: Bind NFC Tag UIDs (or {@code *}) to run Termux scripts/commands automatically
 *       on tap, plus embedded task tag toggle.</li>
 *   <li><b>Controls</b>: Torch ON/OFF + Android 13+ brightness slider + SOS Morse beacon, Precision
 *       Haptics &amp; custom waveform runner, and Infrared (IR) transmitter.</li>
 *   <li><b>Sensors</b>: Live streaming multi-sensor telemetry + Battery/Thermal/Audio hardware summary
 *       with one-tap <b>Byte Mixer</b> inspection.</li>
 * </ul>
 */
public final class StudioHardwareSuiteDialog {

    private enum Tab {
        NFC_TAG,
        NFC_TASKS,
        CONTROLS,
        SENSORS
    }

    private final Activity mActivity;
    private final StudioNfcHardwareEngine mEngine;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private Dialog mDialog;
    private TextView mTabNfc;
    private TextView mTabTasks;
    private TextView mTabControls;
    private TextView mTabSensors;

    private View mNfcView;
    private View mTasksView;
    private View mControlsView;
    private View mSensorsView;

    private TextView mNfcStatusCardTv;
    private TextView mNfcTagDumpTv;
    private LinearLayout mTaskRulesCol;
    private TextView mTorchStatusTv;
    private TextView mHardwareConsoleTv;
    private TextView mLiveSensorsTv;
    private Tab mActiveTab = Tab.NFC_TAG;

    private final StudioNfcHardwareEngine.Listener mListener = event -> {
        refreshNfcViews();
        refreshTasksList();
        refreshControlsState();
        if (event != null && !event.isEmpty() && mHardwareConsoleTv != null) {
            mHardwareConsoleTv.setText(event);
        }
    };

    private final Runnable mSensorTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (mDialog == null || !mDialog.isShowing()) return;
            if (mActiveTab == Tab.SENSORS) {
                refreshSensorsView();
            }
            mHandler.postDelayed(this, 450L);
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
        final int bgSurface = 0xFF1B1E23;
        final int bgDeep = StudioThemeEngine.CHARCOAL_BG;
        final int textPrimary = 0xFFE6EDF3;
        final int textSecondary = 0xFF9BA3AF;

        mDialog = new Dialog(mActivity);
        mDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        mDialog.setCancelable(true);
        mDialog.setCanceledOnTouchOutside(true);

        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(bgSurface);
        rootBg.setCornerRadius(dp(28));
        rootBg.setStroke(dp(1), (accent & 0x00FFFFFF) | 0x55000000);
        root.setBackground(rootBg);
        root.setClipToOutline(true);

        // --- Header ---
        LinearLayout header = new LinearLayout(mActivity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), dp(14), dp(14), dp(10));
        header.setBackgroundColor(bgDeep);

        LinearLayout titleCol = new LinearLayout(mActivity);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView titleTv = new TextView(mActivity);
        titleTv.setText("NFC & Hardware Suite");
        titleTv.setTextColor(textPrimary);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(titleTv);

        TextView subTv = new TextView(mActivity);
        subTv.setText("Tag Read/Write · Task Automation · Sensors & Controls");
        subTv.setTextColor(textSecondary);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        titleCol.addView(subTv);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView usbBtn = makePill("USB / OTG", textPrimary, 0xFF232830);
        LinearLayout.LayoutParams usbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        usbLp.rightMargin = dp(6);
        usbBtn.setLayoutParams(usbLp);
        usbBtn.setOnClickListener(v -> {
            mDialog.dismiss();
            StudioUsbAdbDialog.show(mActivity);
        });
        header.addView(usbBtn);

        TextView closeBtn = makePill("✕", textPrimary, 0xFF2A2024);
        closeBtn.setOnClickListener(v -> mDialog.dismiss());
        header.addView(closeBtn);
        root.addView(header);

        // --- Segmented Material 3 Pill Bar ---
        LinearLayout tabRow = new LinearLayout(mActivity);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        GradientDrawable tabBg = new GradientDrawable();
        tabBg.setColor(0xFF14181E);
        tabBg.setCornerRadius(dp(999));
        tabBg.setStroke(dp(1), 0x26FFFFFF);
        tabRow.setBackground(tabBg);
        LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabLp.setMargins(dp(14), dp(8), dp(14), dp(8));
        tabRow.setLayoutParams(tabLp);

        mTabNfc = createTabPill("NFC Tag");
        mTabTasks = createTabPill("NFC Tasks");
        mTabControls = createTabPill("Controls");
        mTabSensors = createTabPill("Sensors");
        tabRow.addView(mTabNfc, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabRow.addView(mTabTasks, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabRow.addView(mTabControls, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabRow.addView(mTabSensors, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(tabRow);

        // --- Body ---
        FrameLayout body = new FrameLayout(mActivity);
        mNfcView = buildNfcTagTab(accent, textPrimary, textSecondary);
        mTasksView = buildNfcTasksTab(accent, textPrimary, textSecondary);
        mControlsView = buildControlsTab(accent, textPrimary, textSecondary);
        mSensorsView = buildSensorsTab(accent, textPrimary, textSecondary);

        body.addView(mNfcView);
        body.addView(mTasksView);
        body.addView(mControlsView);
        body.addView(mSensorsView);
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- Footer ---
        LinearLayout footer = new LinearLayout(mActivity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(16), dp(10), dp(16), dp(12));
        footer.setBackgroundColor(bgDeep);

        TextView cliHint = new TextView(mActivity);
        cliHint.setText("CLI: nfc-bridge · hw-bridge · termux-nfc");
        cliHint.setTextColor(textSecondary);
        cliHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        cliHint.setTypeface(Typeface.MONOSPACE);
        footer.addView(cliHint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView mixerBtn = makePill("Byte Mixer JSON", 0xFF0E1114, accent);
        mixerBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mixerBtn.setOnClickListener(v -> openTelemetryInByteMixer());
        footer.addView(mixerBtn);
        root.addView(footer);

        mTabNfc.setOnClickListener(v -> switchTab(Tab.NFC_TAG, accent, textSecondary));
        mTabTasks.setOnClickListener(v -> switchTab(Tab.NFC_TASKS, accent, textSecondary));
        mTabControls.setOnClickListener(v -> switchTab(Tab.CONTROLS, accent, textSecondary));
        mTabSensors.setOnClickListener(v -> switchTab(Tab.SENSORS, accent, textSecondary));

        StudioFontHelper.applyGlobalFont(mActivity, root);
        mNfcTagDumpTv.setTypeface(Typeface.MONOSPACE);
        mLiveSensorsTv.setTypeface(Typeface.MONOSPACE);
        mHardwareConsoleTv.setTypeface(Typeface.MONOSPACE);

        mDialog.setContentView(root);
        mDialog.setOnDismissListener(d -> {
            mHandler.removeCallbacksAndMessages(null);
            mEngine.removeListener(mListener);
            mEngine.stopLiveSensorStreaming();
        });

        mEngine.addListener(mListener);
        mEngine.enableForegroundReader(mActivity);
        mEngine.startLiveSensorStreaming();
        refreshNfcViews();
        refreshTasksList();
        refreshControlsState();
        refreshSensorsView();
        switchTab(Tab.NFC_TAG, accent, textSecondary);

        mDialog.show();
        applyCurvedWindowBounds();
        mHandler.postDelayed(mSensorTickRunnable, 450L);
    }

    @NonNull
    private View buildNfcTagTab(int accent, int textPrimary, int textSecondary) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(4), dp(14), dp(16));
        sv.addView(col);

        // NFC Status Card
        LinearLayout statusCard = createCard(accent, true);
        mNfcStatusCardTv = new TextView(mActivity);
        mNfcStatusCardTv.setTextColor(textPrimary);
        mNfcStatusCardTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mNfcStatusCardTv.setLineSpacing(dp(2), 1.1f);
        statusCard.addView(mNfcStatusCardTv);

        LinearLayout topBtns = new LinearLayout(mActivity);
        topBtns.setOrientation(LinearLayout.HORIZONTAL);
        topBtns.setPadding(0, dp(10), 0, 0);

        TextView nfcSettingsBtn = makePill("NFC Settings", textPrimary, 0xFF252B35);
        nfcSettingsBtn.setOnClickListener(v -> openNfcSystemSettings());
        topBtns.addView(nfcSettingsBtn);

        TextView cancelPendingBtn = makePill("Clear Armed Op", textPrimary, 0xFF252B35);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.leftMargin = dp(8);
        cancelPendingBtn.setLayoutParams(cLp);
        cancelPendingBtn.setOnClickListener(v -> mEngine.clearPendingAction());
        topBtns.addView(cancelPendingBtn);
        statusCard.addView(topBtns);
        col.addView(statusCard);

        // Write & Control Actions Card
        LinearLayout opsCard = createCard(accent, false);
        addCardHeader(opsCard, "Write & Control NFC Tag", textPrimary);
        addGridRow(opsCard,
            makeActionBtn("Write Text", accent, true, v -> promptWriteText()),
            makeActionBtn("Write URL / URI", accent, false, v -> promptWriteUri()));
        addGridRow(opsCard,
            makeActionBtn("Write Task Tag", accent, false, v -> promptWriteTaskTag()),
            makeActionBtn("Write MIME", accent, false, v -> promptWriteMime()));
        addGridRow(opsCard,
            makeActionBtn("Raw RF / APDU", accent, false, v -> promptRawTransceive()),
            makeActionBtn("Erase / Blank", accent, false, v -> {
                StudioUsbOtgBridge.CommandResult r = mEngine.queueOrExecuteEraseTag();
                Toast.makeText(mActivity, r.output, Toast.LENGTH_SHORT).show();
                refreshNfcViews();
            }));

        TextView lockBtn = makeActionBtn("Lock Tag Read-Only (Permanent)", 0xFFFF8A80, false, v -> confirmLockReadOnly());
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lLp.topMargin = dp(6);
        opsCard.addView(lockBtn, lLp);
        col.addView(opsCard);

        // Last Scanned Tag Inspector Card
        LinearLayout dumpCard = createCard(accent, false);
        addCardHeader(dumpCard, "Scanned Tag Telemetry & NDEF Records", textPrimary);
        mNfcTagDumpTv = new TextView(mActivity);
        mNfcTagDumpTv.setTextColor(0xFFA5E6A1);
        mNfcTagDumpTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mNfcTagDumpTv.setTextIsSelectable(true);
        mNfcTagDumpTv.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable dumpBg = new GradientDrawable();
        dumpBg.setColor(0xFF111419);
        dumpBg.setCornerRadius(dp(16));
        mNfcTagDumpTv.setBackground(dumpBg);
        dumpCard.addView(mNfcTagDumpTv);
        col.addView(dumpCard);

        return sv;
    }

    @NonNull
    private View buildNfcTasksTab(int accent, int textPrimary, int textSecondary) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(4), dp(14), dp(16));
        sv.addView(col);

        LinearLayout introCard = createCard(accent, true);
        addCardHeader(introCard, "NFC Tag -> Termux Task Automation", textPrimary);
        TextView desc = new TextView(mActivity);
        desc.setText("Bind any NFC Tag UID (or '*' for any tag) to execute a shell command or script in Termux on tap. Executable hook script ~/.termux/hooks/on-nfc-tag.sh is also triggered automatically.");
        desc.setTextColor(textSecondary);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        desc.setPadding(0, 0, 0, dp(10));
        introCard.addView(desc);

        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView addRuleBtn = makePill("+ Bind UID Task", 0xFF0E1114, accent);
        addRuleBtn.setTypeface(Typeface.DEFAULT_BOLD);
        addRuleBtn.setOnClickListener(v -> promptAddTaskRule());
        row.addView(addRuleBtn);

        final TextView embToggle = makePill(
            mEngine.isEmbeddedTaskAutoRunEnabled() ? "Tag Tasks: Auto" : "Tag Tasks: Prompt",
            textPrimary, 0xFF252B35);
        LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        eLp.leftMargin = dp(8);
        embToggle.setLayoutParams(eLp);
        embToggle.setOnClickListener(v -> {
            boolean next = !mEngine.isEmbeddedTaskAutoRunEnabled();
            mEngine.setEmbeddedTaskAutoRunEnabled(next);
            embToggle.setText(next ? "Tag Tasks: Auto" : "Tag Tasks: Prompt");
        });
        row.addView(embToggle);
        introCard.addView(row);
        col.addView(introCard);

        mTaskRulesCol = new LinearLayout(mActivity);
        mTaskRulesCol.setOrientation(LinearLayout.VERTICAL);
        col.addView(mTaskRulesCol);
        return sv;
    }

    @NonNull
    private View buildControlsTab(int accent, int textPrimary, int textSecondary) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(4), dp(14), dp(16));
        sv.addView(col);

        // 1. Torch / Flashlight Card
        LinearLayout torchCard = createCard(accent, false);
        addCardHeader(torchCard, "Torch & Flash Beacon", textPrimary);
        mTorchStatusTv = new TextView(mActivity);
        mTorchStatusTv.setTextColor(textSecondary);
        mTorchStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mTorchStatusTv.setPadding(0, 0, 0, dp(8));
        torchCard.addView(mTorchStatusTv);

        addGridRow(torchCard,
            makeActionBtn("Toggle Torch", accent, true, v -> {
                StudioUsbOtgBridge.CommandResult r =
                    mEngine.setTorchState(!mEngine.isTorchEnabled(), mEngine.getCurrentTorchPercent());
                mHardwareConsoleTv.setText(r.output);
                refreshControlsState();
            }),
            makeActionBtn("SOS Morse Beacon", accent, false, v -> {
                StudioUsbOtgBridge.CommandResult r = mEngine.triggerTorchSosBeacon();
                mHardwareConsoleTv.setText(r.output);
                refreshControlsState();
            }));

        if (mEngine.getMaxTorchStrength() > 1) {
            TextView lvlLbl = new TextView(mActivity);
            lvlLbl.setText("Torch Brightness (" + mEngine.getCurrentTorchPercent() + "%)");
            lvlLbl.setTextColor(textSecondary);
            lvlLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            lvlLbl.setPadding(0, dp(8), 0, dp(2));
            torchCard.addView(lvlLbl);

            SeekBar sb = new SeekBar(mActivity);
            sb.setMax(99);
            sb.setProgress(Math.max(0, mEngine.getCurrentTorchPercent() - 1));
            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    int pct = progress + 1;
                    lvlLbl.setText("Torch Brightness (" + pct + "%)");
                    if (fromUser && mEngine.isTorchEnabled()) {
                        mEngine.setTorchState(true, pct);
                    }
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {}
            });
            torchCard.addView(sb);
        }
        col.addView(torchCard);

        // 2. Haptics & Waveform Generator Card
        LinearLayout hapCard = createCard(accent, false);
        addCardHeader(hapCard, "Precision Haptics & Vibration", textPrimary);
        addGridRow(hapCard,
            makeActionBtn("Crisp Click", accent, false, v -> runHwOp(mEngine.triggerHapticPreset("click"))),
            makeActionBtn("Double Pulse", accent, false, v -> runHwOp(mEngine.triggerHapticPreset("double"))));
        addGridRow(hapCard,
            makeActionBtn("Heavy Impact", accent, false, v -> runHwOp(mEngine.triggerHapticPreset("heavy"))),
            makeActionBtn("Custom Waveform", accent, false, v -> promptCustomVibration()));
        col.addView(hapCard);

        // 3. Infrared (IR) Transmitter Card
        LinearLayout irCard = createCard(accent, false);
        addCardHeader(irCard, "Infrared (IR) Transmitter", textPrimary);
        TextView irSub = new TextView(mActivity);
        irSub.setText(mEngine.hasIrEmitter()
            ? "IR Blaster detected · Transmit 38 kHz / custom carrier pulse frames."
            : "No built-in IR emitter reported on this handset (use USB-OTG IR dongle or inspect via CLI).");
        irSub.setTextColor(textSecondary);
        irSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        irSub.setPadding(0, 0, 0, dp(8));
        irCard.addView(irSub);
        irCard.addView(makeActionBtn("Transmit Custom IR Frame", accent, false, v -> promptTransmitIr()));
        col.addView(irCard);

        // Live Hardware Action Output
        LinearLayout outCard = createCard(accent, false);
        addCardHeader(outCard, "Hardware Output", textPrimary);
        mHardwareConsoleTv = new TextView(mActivity);
        mHardwareConsoleTv.setText("Ready.");
        mHardwareConsoleTv.setTextColor(0xFFA5E6A1);
        mHardwareConsoleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        outCard.addView(mHardwareConsoleTv);
        col.addView(outCard);

        return sv;
    }

    @NonNull
    private View buildSensorsTab(int accent, int textPrimary, int textSecondary) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(4), dp(14), dp(16));
        sv.addView(col);

        LinearLayout card = createCard(accent, true);
        addCardHeader(card, "Live Sensors, Thermal & Power Telemetry", textPrimary);

        mLiveSensorsTv = new TextView(mActivity);
        mLiveSensorsTv.setTextColor(textPrimary);
        mLiveSensorsTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mLiveSensorsTv.setLineSpacing(dp(2), 1.15f);
        mLiveSensorsTv.setTextIsSelectable(true);
        card.addView(mLiveSensorsTv);
        col.addView(card);
        return sv;
    }

    private void runHwOp(@NonNull StudioUsbOtgBridge.CommandResult res) {
        if (mHardwareConsoleTv != null) mHardwareConsoleTv.setText(res.output);
    }

    private void refreshNfcViews() {
        if (mNfcStatusCardTv == null || mNfcTagDumpTv == null) return;
        boolean supported = mEngine.hasNfcHardware();
        boolean enabled = mEngine.isNfcEnabled();
        StudioNfcHardwareEngine.PendingTagAction pending = mEngine.getPendingAction();

        StringBuilder sb = new StringBuilder();
        if (!supported) {
            sb.append("○ NFC Hardware: Not present on this device/emulator\n");
            sb.append("You can still configure NFC Task Rules, prepare NDEF payloads, and use Sensors & Hardware Controls.");
        } else if (!enabled) {
            sb.append("○ NFC Adapter: Disabled in Android Settings\n");
            sb.append("Tap 'NFC Settings' below to switch NFC ON.");
        } else {
            sb.append("● NFC Reader Active · Ready for Tag Tap\n");
            sb.append("Hold any NDEF, IsoDep, Mifare, or NFC-A/B/F/V tag against the device.");
        }
        if (pending != null) {
            sb.append("\n\n⚡ ARMED: ").append(pending.description);
        } else if (mEngine.getLastActionResult() != null) {
            sb.append("\nLast: ").append(mEngine.getLastActionResult());
        }
        mNfcStatusCardTv.setText(sb.toString());

        JSONObject last = mEngine.getLastTagJson();
        if (last == null) {
            mNfcTagDumpTv.setText("Waiting for NFC tag scan…\n(UID, RF parameters, NDEF records, and embedded tasks will appear here immediately on tap.)");
        } else {
            try {
                mNfcTagDumpTv.setText(last.toString(2));
            } catch (Throwable ignored) {
                mNfcTagDumpTv.setText(last.toString());
            }
        }
    }

    private void refreshTasksList() {
        if (mTaskRulesCol == null) return;
        mTaskRulesCol.removeAllViews();
        int accent = StudioThemeEngine.getActivePalette(mActivity).primary;
        List<StudioNfcHardwareEngine.NfcTaskRule> rules = mEngine.listTaskRules();
        if (rules.isEmpty()) {
            LinearLayout empty = createCard(accent, false);
            TextView tv = new TextView(mActivity);
            tv.setText("No UID task rules bound yet. Tap '+ Bind UID Task' above or write a portable Task Tag from the NFC Tag tab.");
            tv.setTextColor(0xFF9BA3AF);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            empty.addView(tv);
            mTaskRulesCol.addView(empty);
            return;
        }
        for (StudioNfcHardwareEngine.NfcTaskRule r : rules) {
            LinearLayout card = createCard(accent, false);
            TextView t = new TextView(mActivity);
            t.setText(r.label + "  [" + r.uidHex + "]");
            t.setTextColor(0xFFE6EDF3);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            card.addView(t);

            TextView cmd = new TextView(mActivity);
            cmd.setText(r.command);
            cmd.setTextColor(0xFFA5E6A1);
            cmd.setTypeface(Typeface.MONOSPACE);
            cmd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            cmd.setPadding(0, dp(4), 0, dp(8));
            card.addView(cmd);

            LinearLayout btns = new LinearLayout(mActivity);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            TextView runNow = makePill("Test Run", 0xFF0E1114, accent);
            runNow.setTypeface(Typeface.DEFAULT_BOLD);
            runNow.setOnClickListener(v -> {
                mDialog.dismiss();
                mEngine.executeCommandInTerminal(mActivity, r.command, r.label);
            });
            btns.addView(runNow);

            TextView del = makePill("Remove", 0xFFFFB4AB, 0xFF3A1D21);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dLp.leftMargin = dp(8);
            del.setLayoutParams(dLp);
            del.setOnClickListener(v -> {
                mEngine.removeTaskRule(r.uidHex);
                refreshTasksList();
            });
            btns.addView(del);
            card.addView(btns);
            mTaskRulesCol.addView(card);
        }
    }

    private void refreshControlsState() {
        if (mTorchStatusTv == null) return;
        if (!mEngine.hasTorchHardware()) {
            mTorchStatusTv.setText("Camera Torch: Not reported on this hardware");
        } else {
            mTorchStatusTv.setText("Camera Torch: " + (mEngine.isTorchEnabled() ? "ON" : "OFF")
                + " · Max Strength Levels: " + mEngine.getMaxTorchStrength());
        }
    }

    private void refreshSensorsView() {
        if (mLiveSensorsTv == null) return;
        StringBuilder sb = new StringBuilder();
        JSONObject hw = mEngine.getFullHardwareStatusJson();
        sb.append("Device:   ").append(hw.optString("device")).append('\n');
        JSONObject batt = hw.optJSONObject("battery");
        if (batt != null) {
            sb.append("Battery:  ").append(batt.optInt("percent")).append("% · ")
                .append(batt.optDouble("temp_c")).append(" °C · ")
                .append(String.format(java.util.Locale.US, "%.2f V", batt.optDouble("voltage_v"))).append('\n');
        }
        if (hw.has("thermal_status")) {
            sb.append("Thermal:  ").append(hw.optString("thermal_status")).append('\n');
        }
        sb.append("Audio:    Media Vol ").append(hw.optString("media_volume", "n/a")).append('\n');
        sb.append("\n── Live Sensor Stream ──\n");
        Map<String, String> readings = mEngine.getFormattedLiveSensorReadings();
        if (readings.isEmpty()) {
            sb.append("Sampling sensors…");
        } else {
            for (Map.Entry<String, String> e : readings.entrySet()) {
                sb.append(String.format(java.util.Locale.US, "%-15s %s\n", e.getKey() + ":", e.getValue()));
            }
        }
        mLiveSensorsTv.setText(sb.toString().trim());
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Curved Material 3 Sub-Dialogs for Tag Writing & Task Creation                                */
    /* -------------------------------------------------------------------------------------------- */

    private void promptWriteText() {
        EditText input = makeInput("Text to write onto NFC tag");
        input.setMinLines(2);
        LinearLayout box = wrapDialogInputs(input);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Write Text to NFC Tag")
                .setView(box)
                .setPositiveButton("Arm / Write", (d, w) -> {
                    String t = input.getText().toString().trim();
                    if (!t.isEmpty()) {
                        Toast.makeText(mActivity, mEngine.queueOrExecuteTextWrite(t).output, Toast.LENGTH_SHORT).show();
                        refreshNfcViews();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptWriteUri() {
        EditText input = makeInput("https://example.com or tel:+123456789");
        LinearLayout box = wrapDialogInputs(input);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Write URL / URI to NFC Tag")
                .setView(box)
                .setPositiveButton("Arm / Write", (d, w) -> {
                    String u = input.getText().toString().trim();
                    if (!u.isEmpty()) {
                        Toast.makeText(mActivity, mEngine.queueOrExecuteUriWrite(u).output, Toast.LENGTH_SHORT).show();
                        refreshNfcViews();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptWriteMime() {
        EditText mimeIn = makeInput("MIME type (e.g. application/json)");
        mimeIn.setText("application/json");
        EditText dataIn = makeInput("Payload content");
        dataIn.setMinLines(2);
        LinearLayout box = wrapDialogInputs(mimeIn, dataIn);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Write Custom MIME Record")
                .setView(box)
                .setPositiveButton("Arm / Write", (d, w) -> {
                    String m = mimeIn.getText().toString().trim();
                    String c = dataIn.getText().toString();
                    if (!m.isEmpty()) {
                        Toast.makeText(mActivity, mEngine.queueOrExecuteMimeWrite(m, c).output, Toast.LENGTH_SHORT).show();
                        refreshNfcViews();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptWriteTaskTag() {
        EditText labelIn = makeInput("Task name (e.g. Deploy Server)");
        EditText cmdIn = makeInput("Shell command (e.g. ~/deploy.sh && echo Done)");
        LinearLayout box = wrapDialogInputs(labelIn, cmdIn);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Write Executable Termux Task Tag")
                .setView(box)
                .setPositiveButton("Arm / Write", (d, w) -> {
                    String lbl = labelIn.getText().toString().trim();
                    String cmd = cmdIn.getText().toString().trim();
                    if (!cmd.isEmpty()) {
                        Toast.makeText(mActivity,
                            mEngine.queueOrExecuteTaskTagWrite(lbl.isEmpty() ? "NFC Task" : lbl, cmd).output,
                            Toast.LENGTH_SHORT).show();
                        refreshNfcViews();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptRawTransceive() {
        EditText hexIn = makeInput("Hex command / ISO-DEP APDU (e.g. 00 A4 04 00 00)");
        hexIn.setText("00 A4 04 00 00");
        LinearLayout box = wrapDialogInputs(hexIn);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Raw NFC RF / APDU Transceive")
                .setView(box)
                .setPositiveButton("Transceive", (d, w) -> {
                    String hex = hexIn.getText().toString().trim();
                    if (!hex.isEmpty()) {
                        Toast.makeText(mActivity, mEngine.queueOrExecuteRawTransceive(hex).output, Toast.LENGTH_SHORT).show();
                        refreshNfcViews();
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void confirmLockReadOnly() {
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Lock NFC Tag Permanently?")
                .setMessage("Making an NFC tag read-only sets permanent hardware lock bits and cannot be undone.")
                .setPositiveButton("Lock Read-Only", (d, w) -> {
                    Toast.makeText(mActivity, mEngine.queueOrExecuteLockReadOnly().output, Toast.LENGTH_SHORT).show();
                    refreshNfcViews();
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptAddTaskRule() {
        JSONObject last = mEngine.getLastTagJson();
        String prefillUid = last != null ? last.optString("uid", "") : "";
        EditText uidIn = makeInput("Tag UID Hex (e.g. 04:A1:2B:9C or * for any tag)");
        if (!prefillUid.isEmpty()) uidIn.setText(prefillUid);
        EditText labelIn = makeInput("Rule Label (e.g. Desk Tag -> SSH Tunnel)");
        EditText cmdIn = makeInput("Terminal Command (e.g. proot-distro login debian)");
        LinearLayout box = wrapDialogInputs(uidIn, labelIn, cmdIn);

        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Bind NFC UID to Termux Task")
                .setView(box)
                .setPositiveButton("Save Rule", (d, w) -> {
                    String uid = uidIn.getText().toString().trim();
                    String lbl = labelIn.getText().toString().trim();
                    String cmd = cmdIn.getText().toString().trim();
                    if (uid.isEmpty() || cmd.isEmpty()) {
                        Toast.makeText(mActivity, "Enter both Tag UID (or *) and command", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    mEngine.upsertTaskRule(new StudioNfcHardwareEngine.NfcTaskRule(
                        uid, lbl.isEmpty() ? uid : lbl, cmd, true));
                    refreshTasksList();
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptCustomVibration() {
        EditText durIn = makeInput("Duration ms (10 - 5000)");
        durIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        durIn.setText("120");
        EditText ampIn = makeInput("Amplitude (1 - 255)");
        ampIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        ampIn.setText("220");
        LinearLayout box = wrapDialogInputs(durIn, ampIn);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Custom Haptic Pulse")
                .setView(box)
                .setPositiveButton("Vibrate", (d, w) -> {
                    long ms = StudioUsbOtgBridge.parseIntFlex(durIn.getText().toString(), 120);
                    int amp = StudioUsbOtgBridge.parseIntFlex(ampIn.getText().toString(), 220);
                    runHwOp(mEngine.triggerCustomVibration(ms, amp));
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptTransmitIr() {
        EditText hzIn = makeInput("Carrier Frequency Hz (default 38000)");
        hzIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        hzIn.setText("38000");
        EditText patIn = makeInput("Pulse durations µs (comma-separated)");
        patIn.setText("9000,4500,560,560,560,1690,560");
        LinearLayout box = wrapDialogInputs(hzIn, patIn);
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Transmit Infrared Frame")
                .setView(box)
                .setPositiveButton("Transmit", (d, w) -> {
                    int hz = StudioUsbOtgBridge.parseIntFlex(hzIn.getText().toString(), 38000);
                    runHwOp(mEngine.transmitInfrared(hz, patIn.getText().toString()));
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
            String pretty = payload.toString(2);
            mDialog.dismiss();
            new StudioCodePreviewDialog(
                mActivity,
                StudioCodePreviewDialog.CodeType.JSON,
                pretty,
                null,
                null,
                "nfc-hardware-telemetry.json").preRenderAndShow(null, null);
        } catch (Throwable ignored) {}
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Shared Material 3 UI Builders                                                                */
    /* -------------------------------------------------------------------------------------------- */

    private void switchTab(@NonNull Tab tab, int accent, int muted) {
        mActiveTab = tab;
        mNfcView.setVisibility(tab == Tab.NFC_TAG ? View.VISIBLE : View.GONE);
        mTasksView.setVisibility(tab == Tab.NFC_TASKS ? View.VISIBLE : View.GONE);
        mControlsView.setVisibility(tab == Tab.CONTROLS ? View.VISIBLE : View.GONE);
        mSensorsView.setVisibility(tab == Tab.SENSORS ? View.VISIBLE : View.GONE);

        styleTabPill(mTabNfc, tab == Tab.NFC_TAG, accent, muted);
        styleTabPill(mTabTasks, tab == Tab.NFC_TASKS, accent, muted);
        styleTabPill(mTabControls, tab == Tab.CONTROLS, accent, muted);
        styleTabPill(mTabSensors, tab == Tab.SENSORS, accent, muted);
        if (tab == Tab.SENSORS) refreshSensorsView();
    }

    private void applyCurvedWindowBounds() {
        if (mDialog == null || mDialog.getWindow() == null) return;
        Window w = mDialog.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.width = Math.max(dp(310), dm.widthPixels - dp(20));
        lp.height = Math.max(dp(380), (int) (dm.heightPixels * 0.82f));
        lp.gravity = Gravity.CENTER;
        lp.dimAmount = 0.72f;
        w.setAttributes(lp);
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    @NonNull
    private LinearLayout createCard(int accent, boolean highlighted) {
        LinearLayout card = new LinearLayout(mActivity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(highlighted ? ((accent & 0x00FFFFFF) | 0x1E000000) : 0xFF21262E);
        bg.setCornerRadius(dp(22));
        bg.setStroke(dp(1), highlighted ? ((accent & 0x00FFFFFF) | 0x77000000) : 0xFF303742);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);
        return card;
    }

    private void addCardHeader(@NonNull LinearLayout card, @NonNull String title, int color) {
        TextView tv = new TextView(mActivity);
        tv.setText(title);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, dp(8));
        card.addView(tv);
    }

    private void addGridRow(@NonNull LinearLayout parent, @NonNull View left, @NonNull View right) {
        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rLp.bottomMargin = dp(6);
        row.setLayoutParams(rLp);

        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        l.rightMargin = dp(4);
        LinearLayout.LayoutParams r = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        r.leftMargin = dp(4);
        row.addView(left, l);
        row.addView(right, r);
        parent.addView(row);
    }

    @NonNull
    private TextView makeActionBtn(@NonNull String label, int accent, boolean filled, @NonNull View.OnClickListener click) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(10), dp(9), dp(10), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        if (filled) {
            bg.setColor(accent);
            tv.setTextColor(0xFF0E1114);
        } else {
            bg.setColor(0xFF282E38);
            bg.setStroke(dp(1), 0xFF394250);
            tv.setTextColor(accent == 0xFFFF8A80 ? accent : 0xFFE6EDF3);
        }
        tv.setBackground(bg);
        tv.setOnClickListener(click);
        return tv;
    }

    @NonNull
    private TextView createTabPill(@NonNull String label) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setPadding(dp(8), dp(7), dp(8), dp(7));
        return tv;
    }

    private void styleTabPill(@NonNull TextView tv, boolean active, int accent, int muted) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        if (active) {
            bg.setColor(accent);
            tv.setTextColor(0xFF0E1114);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            bg.setColor(Color.TRANSPARENT);
            tv.setTextColor(muted);
            tv.setTypeface(Typeface.DEFAULT);
        }
        tv.setBackground(bg);
    }

    @NonNull
    private TextView makePill(@NonNull String label, int textColor, int bgColor) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextColor(textColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(999));
        tv.setBackground(bg);
        return tv;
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
    private LinearLayout wrapDialogInputs(@NonNull View... views) {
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
