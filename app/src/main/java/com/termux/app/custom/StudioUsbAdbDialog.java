package com.termux.app.custom;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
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
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Simple, curved Material 3 Control Suite for <b>Wired USB, OTG Host/Peripheral &amp; Wired ADB</b>,
 * including removable SD Card &amp; USB OTG Storage Formatting.
 *
 * <p>Strictly dedicated to wired USB, OTG, and wired ADB connections (wireless ADB lives only in
 * Settings / long-press). Automatically detects whether this device is <b>hosting</b> a downstream
 * connection or <b>connected to an upstream host machine</b>, fetches telemetry from the connected
 * source in every scenario, and ensures every action button executes reliably with inline output.</p>
 */
public final class StudioUsbAdbDialog {

    private enum Tab {
        SOURCE_OTG,
        WIRED_ADB,
        STORAGE_FORMAT
    }

    private final Activity mActivity;
    private final StudioUsbOtgBridge mBridge;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mWorker = Executors.newSingleThreadExecutor();

    private Dialog mDialog;
    private TextView mTabSource;
    private TextView mTabWiredAdb;
    private TextView mTabStorage;

    private View mSourceView;
    private View mWiredAdbView;
    private View mStorageView;

    private LinearLayout mSourceDynamicCol;
    private TextView mAdbDirectionBannerTv;
    private TextView mWiredConsoleTv;
    private EditText mWiredCmdInput;
    private LinearLayout mStorageListCol;
    private TextView mStorageConsoleTv;

    private final StudioUsbOtgBridge.StateListener mUsbListener = () -> mHandler.post(this::refreshAll);

    private StudioUsbAdbDialog(@NonNull Activity activity) {
        mActivity = activity;
        mBridge = StudioUsbOtgBridge.getInstance(activity);
    }

    public static void show(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        new StudioUsbAdbDialog(activity).present();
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
        titleTv.setText("USB, OTG & Wired ADB");
        titleTv.setTextColor(textPrimary);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(titleTv);

        TextView subTv = new TextView(mActivity);
        subTv.setText("Adaptive Host / Peripheral Bridge · Storage Formatter");
        subTv.setTextColor(textSecondary);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        titleCol.addView(subTv);
        header.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView nfcHwBtn = makePill("NFC & HW", textPrimary, 0xFF232830);
        LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nLp.rightMargin = dp(6);
        nfcHwBtn.setLayoutParams(nLp);
        nfcHwBtn.setOnClickListener(v -> {
            mDialog.dismiss();
            StudioHardwareSuiteDialog.show(mActivity);
        });
        header.addView(nfcHwBtn);

        TextView refreshBtn = makePill("↻", textPrimary, 0xFF232830);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rLp.rightMargin = dp(6);
        refreshBtn.setLayoutParams(rLp);
        refreshBtn.setOnClickListener(v -> refreshAll());
        header.addView(refreshBtn);

        TextView closeBtn = makePill("✕", textPrimary, 0xFF2A2024);
        closeBtn.setOnClickListener(v -> mDialog.dismiss());
        header.addView(closeBtn);
        root.addView(header);

        // --- Segmented Material 3 Pill Tabs ---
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

        mTabSource = createTabPill("Source & OTG");
        mTabWiredAdb = createTabPill("Wired ADB");
        mTabStorage = createTabPill("Storage & Format");
        tabRow.addView(mTabSource, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabRow.addView(mTabWiredAdb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabRow.addView(mTabStorage, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(tabRow);

        // --- Body ---
        FrameLayout body = new FrameLayout(mActivity);
        mSourceView = buildSourceAndOtgTab();
        mWiredAdbView = buildWiredAdbTab(accent, textPrimary, textSecondary);
        mStorageView = buildStorageAndFormatTab(accent, textPrimary, textSecondary);

        body.addView(mSourceView);
        body.addView(mWiredAdbView);
        body.addView(mStorageView);
        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- Footer ---
        LinearLayout footer = new LinearLayout(mActivity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(16), dp(10), dp(16), dp(12));
        footer.setBackgroundColor(bgDeep);

        TextView cliHint = new TextView(mActivity);
        cliHint.setText("CLI: usb-bridge · adb-bridge · termux-usb");
        cliHint.setTextColor(textSecondary);
        cliHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        cliHint.setTypeface(Typeface.MONOSPACE);
        footer.addView(cliHint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView mixerBtn = makePill("Byte Mixer JSON", 0xFF0E1114, accent);
        mixerBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mixerBtn.setOnClickListener(v -> openPortTelemetryInByteMixer());
        footer.addView(mixerBtn);
        root.addView(footer);

        mTabSource.setOnClickListener(v -> switchTab(Tab.SOURCE_OTG, accent, textSecondary));
        mTabWiredAdb.setOnClickListener(v -> switchTab(Tab.WIRED_ADB, accent, textSecondary));
        mTabStorage.setOnClickListener(v -> switchTab(Tab.STORAGE_FORMAT, accent, textSecondary));

        StudioFontHelper.applyGlobalFont(mActivity, root);
        mWiredConsoleTv.setTypeface(Typeface.MONOSPACE);
        mStorageConsoleTv.setTypeface(Typeface.MONOSPACE);

        mDialog.setContentView(root);
        mDialog.setOnDismissListener(d -> {
            mBridge.removeListener(mUsbListener);
            mWorker.shutdownNow();
        });

        mBridge.addListener(mUsbListener);
        refreshAll();
        switchTab(Tab.SOURCE_OTG, accent, textSecondary);

        mDialog.show();
        applyCurvedWindowBounds();
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Tab 1: Adaptive Connection Role, Connected-Source Telemetry & OTG Devices                    */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    private View buildSourceAndOtgTab() {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);
        mSourceDynamicCol = new LinearLayout(mActivity);
        mSourceDynamicCol.setOrientation(LinearLayout.VERTICAL);
        mSourceDynamicCol.setPadding(dp(14), dp(4), dp(14), dp(16));
        sv.addView(mSourceDynamicCol);
        return sv;
    }

    private void populateSourceAndOtgTab() {
        if (mSourceDynamicCol == null) return;
        mSourceDynamicCol.removeAllViews();
        final int accent = StudioThemeEngine.getActivePalette(mActivity).primary;

        StudioUsbOtgBridge.CollectionSummary summary = mBridge.getQuickSummary();

        // 1. Adaptive Connection Role & Connected Source Card
        LinearLayout roleCard = createCard(accent, true);
        TextView roleBadge = new TextView(mActivity);
        roleBadge.setText("● " + summary.role.badge);
        roleBadge.setTextColor(accent);
        roleBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        roleBadge.setTypeface(Typeface.DEFAULT_BOLD);
        roleCard.addView(roleBadge);

        TextView roleSummary = new TextView(mActivity);
        roleSummary.setText(summary.role.summary);
        roleSummary.setTextColor(0xFFE6EDF3);
        roleSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        roleSummary.setPadding(0, dp(4), 0, dp(8));
        roleCard.addView(roleSummary);

        final TextView liveReportTv = new TextView(mActivity);
        liveReportTv.setText(mBridge.fetchConnectedSourceReport(false));
        liveReportTv.setTextColor(0xFFB8C2CC);
        liveReportTv.setTypeface(Typeface.MONOSPACE);
        liveReportTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        liveReportTv.setTextIsSelectable(true);
        liveReportTv.setPadding(dp(10), dp(9), dp(10), dp(9));
        GradientDrawable repBg = new GradientDrawable();
        repBg.setColor(0xFF111419);
        repBg.setCornerRadius(dp(16));
        liveReportTv.setBackground(repBg);
        roleCard.addView(liveReportTv);

        addGridRow(roleCard,
            makeActionBtn("Deep-Fetch Source", accent, true, v -> {
                liveReportTv.setText("Probing connected source…");
                mWorker.execute(() -> {
                    String deep = mBridge.fetchConnectedSourceReport(true);
                    mHandler.post(() -> liveReportTv.setText(deep));
                });
            }),
            makeActionBtn("USB Preferences", accent, false, v -> openSystemUsbSettings()));
        mSourceDynamicCol.addView(roleCard);

        // 2. Active Serial-to-TCP Bridges (if running)
        JSONObject portJson = mBridge.getPortStatusJson();
        JSONArray bridges = portJson.optJSONArray("serial_bridges");
        if (bridges != null && bridges.length() > 0) {
            LinearLayout brCard = createCard(accent, false);
            addCardHeader(brCard, "Active USB-OTG Serial TCP Bridges");
            for (int i = 0; i < bridges.length(); i++) {
                JSONObject b = bridges.optJSONObject(i);
                if (b == null) continue;
                int port = b.optInt("port", StudioUsbOtgBridge.DEFAULT_SERIAL_TCP_PORT);
                LinearLayout row = new LinearLayout(mActivity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, dp(4), 0, dp(4));

                TextView info = new TextView(mActivity);
                info.setText(b.optString("endpoint") + " · " + b.optString("driver") + " @ " + b.optInt("baud"));
                info.setTextColor(0xFFA5E6A1);
                info.setTypeface(Typeface.MONOSPACE);
                info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView stopBtn = makePill("Stop", 0xFFFFB4AB, 0xFF3A1D21);
                stopBtn.setOnClickListener(v -> {
                    StudioUsbOtgBridge.CommandResult r = mBridge.stopSerialBridge(port);
                    Toast.makeText(mActivity, r.output, Toast.LENGTH_SHORT).show();
                    refreshAll();
                });
                row.addView(stopBtn);
                brCard.addView(row);
            }
            mSourceDynamicCol.addView(brCard);
        }

        // 3. Downstream OTG Hardware Cards
        UsbManager um = (UsbManager) mActivity.getSystemService(Context.USB_SERVICE);
        List<UsbDevice> devices = new ArrayList<>();
        if (um != null && um.getDeviceList() != null) {
            devices.addAll(um.getDeviceList().values());
        }
        if (devices.isEmpty()) {
            LinearLayout hintCard = createCard(accent, false);
            addCardHeader(hintCard, "Downstream USB OTG Bus");
            TextView tv = new TextView(mActivity);
            tv.setText("No downstream OTG peripheral attached right now.\nPlug in a USB-C OTG flash drive, SD reader, ESP32/Arduino/FTDI/CH340 UART board, or target Android phone to unlock direct hardware controls.");
            tv.setTextColor(0xFF9BA3AF);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tv.setLineSpacing(dp(2), 1.08f);
            hintCard.addView(tv);
            mSourceDynamicCol.addView(hintCard);
        } else if (um != null) {
            for (UsbDevice dev : devices) {
                mSourceDynamicCol.addView(buildOtgDeviceCard(um, dev, accent));
            }
        }
        StudioFontHelper.applyGlobalFont(mActivity, mSourceDynamicCol);
    }

    @NonNull
    private View buildOtgDeviceCard(@NonNull UsbManager um, @NonNull UsbDevice dev, int accent) {
        JSONObject j = StudioUsbOtgBridge.deviceToJson(um, dev);
        boolean hasPerm = j.optBoolean("has_permission", false);
        boolean isAdbPeer = j.optBoolean("is_otg_adb_peer", false);
        String devName = dev.getDeviceName();

        LinearLayout card = createCard(accent, false);
        String title = j.optString("product_name", "").trim();
        if (title.isEmpty()) title = j.optString("vendor_label", "USB Device") + " (" + j.optString("vid_pid_hex") + ")";
        addCardHeader(card, title);

        TextView meta = new TextView(mActivity);
        meta.setText("Path: " + devName + " · VID:PID " + j.optString("vid_pid_hex")
            + "\nClass: " + j.optString("device_class_name")
            + " · Driver: " + j.optString("detected_serial_driver")
            + (isAdbPeer ? " · [Wired ADB Interface]" : "")
            + "\nPermission: " + (hasPerm ? "GRANTED" : "NOT GRANTED"));
        meta.setTextColor(0xFFB8C2CC);
        meta.setTypeface(Typeface.MONOSPACE);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        meta.setPadding(0, 0, 0, dp(8));
        card.addView(meta);

        addGridRow(card,
            makeActionBtn(hasPerm ? "Perm Granted ✓" : "Grant Permission", accent, !hasPerm, v ->
                mWorker.execute(() -> {
                    boolean ok = mBridge.requestPermissionBlocking(dev, 30);
                    mHandler.post(() -> {
                        Toast.makeText(mActivity, ok ? "USB permission granted" : "USB permission denied", Toast.LENGTH_SHORT).show();
                        refreshAll();
                    });
                })),
            makeActionBtn("Raw Descriptors", accent, false, v ->
                mWorker.execute(() -> {
                    StudioUsbOtgBridge.CommandResult r = mBridge.dumpRawDescriptors(devName);
                    mHandler.post(() -> showTextModal("Descriptors · " + devName, r.output));
                })));

        addGridRow(card,
            makeActionBtn("Serial TCP Bridge", accent, false, v -> promptStartSerialBridge(devName)),
            makeActionBtn(isAdbPeer ? "Native ADB Probe" : "Control / Bulk I/O", accent, false, v -> {
                if (isAdbPeer) {
                    mWorker.execute(() -> {
                        StudioUsbOtgBridge.CommandResult r = mBridge.probeNativeUsbAdbPeer(devName);
                        mHandler.post(() -> showTextModal("Native Wired ADB Handshake", r.output));
                    });
                } else {
                    promptRawUsbTransfer(devName);
                }
            }));

        return card;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Tab 2: Adaptive Wired ADB (Inbound Receiver + Outbound Host) — Zero Wireless ADB             */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    private View buildWiredAdbTab(int accent, int textPrimary, int textSecondary) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(4), dp(14), dp(16));
        sv.addView(col);

        // 1. Adaptive Direction Card
        LinearLayout dirCard = createCard(accent, true);
        addCardHeader(dirCard, "Wired ADB Mode & Role Adaptation");
        mAdbDirectionBannerTv = new TextView(mActivity);
        mAdbDirectionBannerTv.setTextColor(textPrimary);
        mAdbDirectionBannerTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mAdbDirectionBannerTv.setLineSpacing(dp(2), 1.1f);
        dirCard.addView(mAdbDirectionBannerTv);
        col.addView(dirCard);

        // 2. Wired ADB Actions Card (Every button prints straight to mWiredConsoleTv below!)
        LinearLayout opsCard = createCard(accent, false);
        addCardHeader(opsCard, "Wired ADB Operations");

        addGridRow(opsCard,
            makeActionBtn("Wired Transports", accent, true, v ->
                runWiredTask("Inspecting wired ADB transports…", mBridge::inspectWiredAdbTransports)),
            makeActionBtn("Fetch Peer / Host", accent, false, v ->
                runWiredTask("Fetching connected source telemetry…",
                    () -> new StudioUsbOtgBridge.CommandResult(true, 0, mBridge.fetchConnectedSourceReport(true)))));

        addGridRow(opsCard,
            makeActionBtn("Native USB Probe", accent, false, v ->
                runWiredTask("Probing wired USB ADB interface…", () -> {
                    if (mBridge.getQuickSummary().hasOtgAdbPeer) {
                        return mBridge.probeNativeUsbAdbPeer("first");
                    }
                    return new StudioUsbOtgBridge.CommandResult(true, 0, mBridge.fetchConnectedSourceReport(true));
                })),
            makeActionBtn("Logcat Snapshot", accent, false, v ->
                runWiredTask("Capturing logcat tail…", () -> mBridge.captureWiredLogcatSnapshot(80))));

        addGridRow(opsCard,
            makeActionBtn("Port Forward", accent, false, v -> promptPortTunnel(true)),
            makeActionBtn("Port Reverse", accent, false, v -> promptPortTunnel(false)));

        addGridRow(opsCard,
            makeActionBtn("Push / Pull File", accent, false, v -> promptPushOrPull()),
            makeActionBtn("Install APK", accent, false, v -> promptInstallApk()));

        addGridRow(opsCard,
            makeActionBtn("Developer Options", accent, false, v -> openDeveloperOptions()),
            makeActionBtn("Install ADB Tools", accent, false, v -> installAdbToolsInTerminal()));
        col.addView(opsCard);

        // 3. Interactive Wired Shell / ADB Command Runner + Live Output Console
        LinearLayout cmdCard = createCard(accent, false);
        addCardHeader(cmdCard, "Wired Command Runner & Live Output");

        LinearLayout inputRow = new LinearLayout(mActivity);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams irLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        irLp.bottomMargin = dp(8);
        inputRow.setLayoutParams(irLp);

        mWiredCmdInput = makeInput("Shell command (e.g. getprop ro.product.model, dumpsys battery)");
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        inLp.rightMargin = dp(8);
        inLp.bottomMargin = 0;
        mWiredCmdInput.setLayoutParams(inLp);
        mWiredCmdInput.setSingleLine(true);
        mWiredCmdInput.setText("getprop ro.product.model && uname -r");
        inputRow.addView(mWiredCmdInput);

        TextView runBtn = makePill("Run", 0xFF0E1114, accent);
        runBtn.setTypeface(Typeface.DEFAULT_BOLD);
        runBtn.setPadding(dp(16), dp(10), dp(16), dp(10));
        runBtn.setOnClickListener(v -> {
            String cmd = mWiredCmdInput.getText().toString().trim();
            if (!cmd.isEmpty()) {
                runWiredTask("$ " + cmd, () -> mBridge.runAdaptiveWiredShell(cmd, 20));
            }
        });
        inputRow.addView(runBtn);
        cmdCard.addView(inputRow);

        mWiredConsoleTv = new TextView(mActivity);
        mWiredConsoleTv.setText("Wired console ready.");
        mWiredConsoleTv.setTextColor(0xFFA5E6A1);
        mWiredConsoleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mWiredConsoleTv.setTextIsSelectable(true);
        mWiredConsoleTv.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable conBg = new GradientDrawable();
        conBg.setColor(0xFF101318);
        conBg.setCornerRadius(dp(16));
        mWiredConsoleTv.setBackground(conBg);
        cmdCard.addView(mWiredConsoleTv);

        LinearLayout copyRow = new LinearLayout(mActivity);
        copyRow.setOrientation(LinearLayout.HORIZONTAL);
        copyRow.setGravity(Gravity.END);
        copyRow.setPadding(0, dp(8), 0, 0);
        TextView copyBtn = makePill("Copy Output", textPrimary, 0xFF252B35);
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && mWiredConsoleTv != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Wired ADB Output", mWiredConsoleTv.getText()));
                Toast.makeText(mActivity, "Copied output", Toast.LENGTH_SHORT).show();
            }
        });
        copyRow.addView(copyBtn);
        cmdCard.addView(copyRow);
        col.addView(cmdCard);

        return sv;
    }

    private interface TaskSupplier {
        @NonNull StudioUsbOtgBridge.CommandResult get();
    }

    private void runWiredTask(@NonNull String header, @NonNull TaskSupplier task) {
        if (mWiredConsoleTv != null) mWiredConsoleTv.setText(header + "\n…");
        mWorker.execute(() -> {
            StudioUsbOtgBridge.CommandResult res = task.get();
            mHandler.post(() -> {
                if (mWiredConsoleTv != null) {
                    mWiredConsoleTv.setText(res.output);
                }
            });
        });
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Tab 3: Removable SD Card & USB OTG Storage Formatting                                        */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    private View buildStorageAndFormatTab(int accent, int textPrimary, int textSecondary) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(4), dp(14), dp(16));
        sv.addView(col);

        LinearLayout safetyCard = createCard(accent, true);
        addCardHeader(safetyCard, "SD Card & Connected USB Storage Formatter");
        TextView info = new TextView(mActivity);
        info.setText("Inspect and format removable SD cards and attached USB OTG drives. Internal phone storage is hardware-locked and never shown here.");
        info.setTextColor(textSecondary);
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        info.setPadding(0, 0, 0, dp(10));
        safetyCard.addView(info);

        addGridRow(safetyCard,
            makeActionBtn("Refresh Volumes", accent, true, v -> populateStorageList()),
            makeActionBtn("Storage Settings", accent, false, v -> openSystemStorageSettings()));
        col.addView(safetyCard);

        mStorageListCol = new LinearLayout(mActivity);
        mStorageListCol.setOrientation(LinearLayout.VERTICAL);
        col.addView(mStorageListCol);

        LinearLayout outCard = createCard(accent, false);
        addCardHeader(outCard, "Storage Formatter Log");
        mStorageConsoleTv = new TextView(mActivity);
        mStorageConsoleTv.setText("Select a removable SD card or USB OTG drive above to inspect or format.");
        mStorageConsoleTv.setTextColor(0xFFA5E6A1);
        mStorageConsoleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mStorageConsoleTv.setTextIsSelectable(true);
        outCard.addView(mStorageConsoleTv);
        col.addView(outCard);

        return sv;
    }

    private void populateStorageList() {
        if (mStorageListCol == null) return;
        mStorageListCol.removeAllViews();
        final int accent = StudioThemeEngine.getActivePalette(mActivity).primary;
        List<StudioUsbOtgBridge.RemovableStorageItem> items = mBridge.listRemovableStorageItems();

        if (items.isEmpty()) {
            LinearLayout empty = createCard(accent, false);
            TextView tv = new TextView(mActivity);
            tv.setText("No removable SD card or USB OTG storage volume detected.\nInsert a microSD card or plug a USB flash drive / card reader into the USB-C OTG port, then tap 'Refresh Volumes'.");
            tv.setTextColor(0xFF9BA3AF);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tv.setLineSpacing(dp(2), 1.08f);
            empty.addView(tv);
            mStorageListCol.addView(empty);
            return;
        }

        for (StudioUsbOtgBridge.RemovableStorageItem item : items) {
            LinearLayout card = createCard(accent, false);
            addCardHeader(card, item.title + ("USB_OTG".equals(item.kind) ? "  [USB OTG]" : "  [SD Card]"));

            StringBuilder meta = new StringBuilder();
            meta.append("State: ").append(item.state);
            if (item.totalBytes > 0) {
                meta.append(" · Capacity: ").append(StudioCodePreviewDialog.formatBytes(item.totalBytes));
                if (item.freeBytes > 0) {
                    meta.append(" (").append(StudioCodePreviewDialog.formatBytes(item.freeBytes)).append(" free)");
                }
            }
            if (item.mountPath != null) meta.append("\nMount: ").append(item.mountPath);
            if (item.usbDeviceName != null) meta.append("\nUSB Bus: ").append(item.usbDeviceName).append(" (Direct SCSI Format Ready)");
            if (item.volumeId != null) meta.append("\nVolume ID: ").append(item.volumeId);

            TextView mTv = new TextView(mActivity);
            mTv.setText(meta.toString());
            mTv.setTextColor(0xFFB8C2CC);
            mTv.setTypeface(Typeface.MONOSPACE);
            mTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            mTv.setPadding(0, 0, 0, dp(10));
            card.addView(mTv);

            TextView fmtBtn = makeActionBtn("Format " + item.title, 0xFFFF8A80, false,
                v -> promptFormatRemovableVolume(item));
            card.addView(fmtBtn);
            mStorageListCol.addView(card);
        }
        StudioFontHelper.applyGlobalFont(mActivity, mStorageListCol);
    }

    private void promptFormatRemovableVolume(@NonNull StudioUsbOtgBridge.RemovableStorageItem item) {
        final String[] selectedFs = {"FAT32"};
        final int accent = StudioThemeEngine.getActivePalette(mActivity).primary;

        LinearLayout box = new LinearLayout(mActivity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(6));

        TextView warn = new TextView(mActivity);
        warn.setText("WARNING: Formatting '" + item.title + "' (" + item.id + ") permanently erases all files on this removable media.");
        warn.setTextColor(0xFFFFB4AB);
        warn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        warn.setPadding(0, 0, 0, dp(10));
        box.addView(warn);

        LinearLayout fsRow = new LinearLayout(mActivity);
        fsRow.setOrientation(LinearLayout.HORIZONTAL);
        fsRow.setPadding(0, 0, 0, dp(10));
        final TextView fatBtn = makePill("FAT32 (Universal)", 0xFF0E1114, accent);
        final TextView exfatBtn = makePill("exFAT", 0xFFE6EDF3, 0xFF252B35);
        LinearLayout.LayoutParams exLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        exLp.leftMargin = dp(8);
        exfatBtn.setLayoutParams(exLp);

        fatBtn.setOnClickListener(v -> {
            selectedFs[0] = "FAT32";
            styleSelectorPill(fatBtn, true, accent);
            styleSelectorPill(exfatBtn, false, accent);
        });
        exfatBtn.setOnClickListener(v -> {
            selectedFs[0] = "EXFAT";
            styleSelectorPill(fatBtn, false, accent);
            styleSelectorPill(exfatBtn, true, accent);
        });
        fsRow.addView(fatBtn);
        fsRow.addView(exfatBtn);
        box.addView(fsRow);

        EditText labelIn = makeInput("Volume Label (max 11 chars, e.g. STUDIO_USB)");
        labelIn.setText("STUDIO_USB");
        box.addView(labelIn);

        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Format Removable Drive")
                .setView(box)
                .setPositiveButton("Erase & Format", (d, w) -> {
                    String lbl = labelIn.getText().toString().trim();
                    if (mStorageConsoleTv != null) {
                        mStorageConsoleTv.setText("Formatting " + item.title + " (" + selectedFs[0] + ")…");
                    }
                    mWorker.execute(() -> {
                        StudioUsbOtgBridge.CommandResult res =
                            mBridge.formatRemovableStorage(item.id, selectedFs[0], lbl);
                        mHandler.post(() -> {
                            if (mStorageConsoleTv != null) mStorageConsoleTv.setText(res.output);
                            Toast.makeText(mActivity, res.ok ? "Format complete" : "See Formatter Log", Toast.LENGTH_SHORT).show();
                            populateStorageList();
                        });
                    });
                })
                .setNegativeButton("Cancel", null));
    }

    private void styleSelectorPill(@NonNull TextView tv, boolean selected, int accent) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(999));
        if (selected) {
            bg.setColor(accent);
            tv.setTextColor(0xFF0E1114);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            bg.setColor(0xFF252B35);
            tv.setTextColor(0xFFE6EDF3);
            tv.setTypeface(Typeface.DEFAULT);
        }
        tv.setBackground(bg);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Refresh & Curved Material 3 Sub-Dialogs                                                      */
    /* -------------------------------------------------------------------------------------------- */

    private void refreshAll() {
        if (mDialog == null) return;
        populateSourceAndOtgTab();
        populateStorageList();
        refreshWiredAdbBanner();
    }

    private void refreshWiredAdbBanner() {
        if (mAdbDirectionBannerTv == null) return;
        StudioUsbOtgBridge.CollectionSummary s = mBridge.getQuickSummary();
        boolean adbInstalled = mBridge.isAdbBinaryInstalled();
        StringBuilder sb = new StringBuilder();
        sb.append("Active Role: ").append(s.role.badge).append('\n');
        switch (s.role) {
            case HOSTING_OTG_ADB:
                sb.append("Outbound Mode: Downstream Android ADB device detected over OTG. Commands automatically dispatch via wired USB (-d).");
                break;
            case HOSTING_OTG_PERIPHERAL:
                sb.append("Host Mode: Hosting a non-ADB USB peripheral (").append(s.otgDeviceCount)
                    .append(" device). Attach an Android target with USB Debugging ON for outbound ADB, or run local receiver commands below.");
                break;
            case CONNECTED_TO_HOST_MACHINE:
                sb.append("Inbound Receiver Mode: Plugged into an upstream host computer. Your device is ready to receive host ADB commands; running commands below inspects local receiver state.");
                break;
            default:
                sb.append("Standby Mode: Connect an OTG cable to control another phone (outbound) or plug into a PC/Mac/Linux host (inbound).");
                break;
        }
        sb.append("\nTermux ADB Binary: ").append(adbInstalled ? "Installed ✓" : "Not installed (Native USB probe + local shell active)");
        mAdbDirectionBannerTv.setText(sb.toString());
    }

    private void promptStartSerialBridge(@NonNull String devName) {
        EditText baudIn = makeInput("Baud rate (e.g. 115200, 9600)");
        baudIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        baudIn.setText("115200");
        EditText portIn = makeInput("Local TCP port");
        portIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        portIn.setText(String.valueOf(StudioUsbOtgBridge.DEFAULT_SERIAL_TCP_PORT));

        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Start USB-Serial TCP Bridge")
                .setView(wrapInputs(baudIn, portIn))
                .setPositiveButton("Start", (d, w) -> {
                    int baud = StudioUsbOtgBridge.parseIntFlex(baudIn.getText().toString(), 115200);
                    int port = StudioUsbOtgBridge.parseIntFlex(portIn.getText().toString(), StudioUsbOtgBridge.DEFAULT_SERIAL_TCP_PORT);
                    mWorker.execute(() -> {
                        StudioUsbOtgBridge.CommandResult r = mBridge.startSerialBridge(devName, baud, port);
                        mHandler.post(() -> {
                            Toast.makeText(mActivity, r.ok ? "Serial Bridge running on 127.0.0.1:" + port : r.output, Toast.LENGTH_LONG).show();
                            refreshAll();
                        });
                    });
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptRawUsbTransfer(@NonNull String devName) {
        EditText reqTypeIn = makeInput("bmRequestType (hex, e.g. 0x80 GET_STATUS)");
        reqTypeIn.setText("0x80");
        EditText reqIn = makeInput("bRequest (hex, e.g. 0x06 GET_DESCRIPTOR)");
        reqIn.setText("0x06");
        EditText valIn = makeInput("wValue (hex, e.g. 0x0100)");
        valIn.setText("0x0100");
        EditText lenIn = makeInput("Length / Hex Payload");
        lenIn.setText("18");

        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Raw USB Control Transfer")
                .setView(wrapInputs(reqTypeIn, reqIn, valIn, lenIn))
                .setPositiveButton("Execute", (d, w) -> {
                    int rt = StudioUsbOtgBridge.parseIntFlex(reqTypeIn.getText().toString(), 0x80);
                    int rq = StudioUsbOtgBridge.parseIntFlex(reqIn.getText().toString(), 0x06);
                    int vl = StudioUsbOtgBridge.parseIntFlex(valIn.getText().toString(), 0x0100);
                    int ln = StudioUsbOtgBridge.parseIntFlex(lenIn.getText().toString(), 18);
                    mWorker.execute(() -> {
                        StudioUsbOtgBridge.CommandResult r =
                            mBridge.performControlTransfer(devName, rt, rq, vl, 0, null, ln, 2000);
                        mHandler.post(() -> showTextModal("USB Transfer Output", r.output));
                    });
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptPortTunnel(boolean isForward) {
        String verb = isForward ? "forward" : "reverse";
        EditText localIn = makeInput("Local TCP Port (e.g. 8080)");
        localIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        localIn.setText("8080");
        EditText remoteIn = makeInput("Remote TCP Port (e.g. 8080)");
        remoteIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        remoteIn.setText("8080");

        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle(isForward ? "Wired ADB Port Forward" : "Wired ADB Port Reverse")
                .setView(wrapInputs(localIn, remoteIn))
                .setPositiveButton("Apply", (d, w) -> {
                    String lp = localIn.getText().toString().trim();
                    String rp = remoteIn.getText().toString().trim();
                    if (!lp.isEmpty() && !rp.isEmpty()) {
                        runWiredTask("Applying adb -d " + verb + "…",
                            () -> mBridge.runAdbCommand(Arrays.asList("-d", verb, "tcp:" + lp, "tcp:" + rp), 12));
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptPushOrPull() {
        EditText srcIn = makeInput("Source Path (e.g. ~/file.txt or /sdcard/Download/file.txt)");
        EditText dstIn = makeInput("Destination Path (e.g. /sdcard/Download/ or ~/)");

        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Wired ADB Push / Pull")
                .setView(wrapInputs(srcIn, dstIn))
                .setPositiveButton("Push -> Target", (d, w) -> {
                    String s = srcIn.getText().toString().trim();
                    String dst = dstIn.getText().toString().trim();
                    if (!s.isEmpty() && !dst.isEmpty()) {
                        runWiredTask("Pushing file over wired ADB…",
                            () -> mBridge.runAdbCommand(Arrays.asList("-d", "push", s, dst), 60));
                    }
                })
                .setNeutralButton("Pull <- Target", (d, w) -> {
                    String s = srcIn.getText().toString().trim();
                    String dst = dstIn.getText().toString().trim();
                    if (!s.isEmpty() && !dst.isEmpty()) {
                        runWiredTask("Pulling file over wired ADB…",
                            () -> mBridge.runAdbCommand(Arrays.asList("-d", "pull", s, dst), 60));
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptInstallApk() {
        EditText apkIn = makeInput("Local APK Path (e.g. ~/app-debug.apk)");
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Wired ADB Install APK")
                .setView(wrapInputs(apkIn))
                .setPositiveButton("Install (-r)", (d, w) -> {
                    String path = apkIn.getText().toString().trim();
                    if (!path.isEmpty()) {
                        runWiredTask("Installing APK over wired ADB…",
                            () -> mBridge.runAdbCommand(Arrays.asList("-d", "install", "-r", path), 90));
                    }
                })
                .setNegativeButton("Cancel", null));
    }

    private void installAdbToolsInTerminal() {
        String installCmd = "pkg update -y && pkg install -y android-tools && adb version\n";
        if (mActivity instanceof TermuxActivity) {
            TerminalSession s = ((TermuxActivity) mActivity).getCurrentSession();
            if (s != null && s.isRunning()) {
                mDialog.dismiss();
                s.write(installCmd);
                Toast.makeText(mActivity, "Installing android-tools (adb & fastboot) in terminal…", Toast.LENGTH_LONG).show();
                return;
            }
        }
        Toast.makeText(mActivity, "Run in terminal: pkg install -y android-tools", Toast.LENGTH_LONG).show();
    }

    private void openSystemUsbSettings() {
        String[] actions = {
            "android.settings.USB_SETTINGS",
            "android.settings.CONNECTED_DEVICE_SETTINGS",
            Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
        };
        for (String act : actions) {
            try {
                mActivity.startActivity(new Intent(act));
                return;
            } catch (Throwable ignored) {}
        }
    }

    private void openSystemStorageSettings() {
        String[] actions = {
            Settings.ACTION_MEMORY_CARD_SETTINGS,
            Settings.ACTION_INTERNAL_STORAGE_SETTINGS
        };
        for (String act : actions) {
            try {
                mActivity.startActivity(new Intent(act));
                return;
            } catch (Throwable ignored) {}
        }
    }

    private void openDeveloperOptions() {
        try {
            mActivity.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (Throwable ignored) {
            Toast.makeText(mActivity, "Enable Developer Options in Settings -> About Phone first", Toast.LENGTH_LONG).show();
        }
    }

    private void openPortTelemetryInByteMixer() {
        try {
            String json = mBridge.getPortStatusJson().toString(2);
            mDialog.dismiss();
            new StudioCodePreviewDialog(
                mActivity,
                StudioCodePreviewDialog.CodeType.JSON,
                json,
                null,
                null,
                "wired-usb-otg-status.json").preRenderAndShow(null, null);
        } catch (Throwable ignored) {}
    }

    private void showTextModal(@NonNull String title, @NonNull String content) {
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle(title)
                .setMessage(content)
                .setPositiveButton("Close", null));
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Shared Material 3 Curved UI Helpers                                                          */
    /* -------------------------------------------------------------------------------------------- */

    private void switchTab(@NonNull Tab tab, int accent, int muted) {
        mSourceView.setVisibility(tab == Tab.SOURCE_OTG ? View.VISIBLE : View.GONE);
        mWiredAdbView.setVisibility(tab == Tab.WIRED_ADB ? View.VISIBLE : View.GONE);
        mStorageView.setVisibility(tab == Tab.STORAGE_FORMAT ? View.VISIBLE : View.GONE);

        styleTabPill(mTabSource, tab == Tab.SOURCE_OTG, accent, muted);
        styleTabPill(mTabWiredAdb, tab == Tab.WIRED_ADB, accent, muted);
        styleTabPill(mTabStorage, tab == Tab.STORAGE_FORMAT, accent, muted);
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

    private void addCardHeader(@NonNull LinearLayout card, @NonNull String title) {
        TextView tv = new TextView(mActivity);
        tv.setText(title);
        tv.setTextColor(0xFFE6EDF3);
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
