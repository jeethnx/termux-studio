package com.termux.app.custom;

import android.app.Activity;
import android.app.Dialog;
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
import androidx.annotation.Nullable;

import com.termux.app.TermuxActivity;
import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Material 3 Control Center for the <b>Native USB Port, OTG Host &amp; ADB Bridge</b>.
 *
 * <p>Accessible via a single tap on the HUD USB/ADB icon or from Settings -> Privileges &amp;
 * System Bridges -> USB Port, OTG &amp; ADB Bridge.</p>
 */
public final class StudioUsbAdbDialog {

    private enum Tab {
        USB_OTG,
        ADB_BRIDGE,
        FUNCTIONS
    }

    private final Activity mActivity;
    private final StudioUsbOtgBridge mBridge;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mWorker = Executors.newSingleThreadExecutor();

    private Dialog mDialog;
    private TextView mTabUsb;
    private TextView mTabAdb;
    private TextView mTabFuncs;
    private View mUsbView;
    private View mAdbView;
    private View mFuncsView;

    private LinearLayout mUsbDynamicCol;
    private TextView mWirelessStatusTv;
    private TextView mWirelessToggleBtn;
    private TextView mAdbDevicesOutputTv;
    private TextView mFuncConsoleTv;
    private EditText mCustomCmdInput;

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
        final int bgCard = 0xFF1B1E23;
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
        rootBg.setColor(bgCard);
        rootBg.setCornerRadius(dp(28));
        rootBg.setStroke(dp(1), (accent & 0x00FFFFFF) | 0x66000000);
        root.setBackground(rootBg);
        root.setClipToOutline(true);

        // --- Header ---
        LinearLayout header = new LinearLayout(mActivity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(13), dp(14), dp(11));
        header.setBackgroundColor(bgDeep);

        TextView badge = new TextView(mActivity);
        badge.setText("USB · ADB");
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(0xFF0E1114);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(accent);
        badgeBg.setCornerRadius(dp(99));
        badge.setBackground(badgeBg);
        header.addView(badge);

        LinearLayout seg = new LinearLayout(mActivity);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable segBg = new GradientDrawable();
        segBg.setColor(0xFF1C2026);
        segBg.setCornerRadius(dp(99));
        segBg.setStroke(dp(1), 0x33FFFFFF);
        seg.setBackground(segBg);
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        segLp.leftMargin = dp(8);
        seg.setLayoutParams(segLp);

        mTabUsb = makeSegment("USB / OTG");
        mTabAdb = makeSegment("ADB Bridge");
        mTabFuncs = makeSegment("Functions");
        seg.addView(mTabUsb);
        seg.addView(mTabAdb);
        seg.addView(mTabFuncs);
        header.addView(seg);

        View sp = new View(mActivity);
        header.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView closeBtn = makePill("✕", textPrimary, 0xFF2A2024, 0);
        closeBtn.setOnClickListener(v -> mDialog.dismiss());
        header.addView(closeBtn);

        root.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View div = new View(mActivity);
        div.setBackgroundColor(0x22FFFFFF);
        root.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        // --- Body ---
        FrameLayout body = new FrameLayout(mActivity);
        body.setBackgroundColor(bgCard);

        mUsbView = buildUsbOtgTab(accent, textPrimary, textSecondary);
        mAdbView = buildAdbBridgeTab(accent, textPrimary, textSecondary);
        mFuncsView = buildFunctionsTab(accent, textPrimary, textSecondary);

        body.addView(mUsbView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        body.addView(mAdbView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        body.addView(mFuncsView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- Footer ---
        View bDiv = new View(mActivity);
        bDiv.setBackgroundColor(0x22FFFFFF);
        root.addView(bDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout footer = new LinearLayout(mActivity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(16), dp(9), dp(14), dp(12));
        footer.setBackgroundColor(bgDeep);

        TextView cliHint = new TextView(mActivity);
        cliHint.setText("CLI: usb-bridge · adb-bridge · termux-usb");
        cliHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        cliHint.setTextColor(textSecondary);
        footer.addView(cliHint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView refreshBtn = makePill("Refresh", 0xFF0E1114, accent, 0);
        refreshBtn.setTypeface(Typeface.DEFAULT_BOLD);
        refreshBtn.setOnClickListener(v -> refreshAll());
        footer.addView(refreshBtn);

        root.addView(footer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mTabUsb.setOnClickListener(v -> selectTab(Tab.USB_OTG, accent, textSecondary));
        mTabAdb.setOnClickListener(v -> selectTab(Tab.ADB_BRIDGE, accent, textSecondary));
        mTabFuncs.setOnClickListener(v -> selectTab(Tab.FUNCTIONS, accent, textSecondary));

        selectTab(Tab.USB_OTG, accent, textSecondary);

        StudioFontHelper.applyGlobalFont(mActivity, root);
        if (mAdbDevicesOutputTv != null) mAdbDevicesOutputTv.setTypeface(Typeface.MONOSPACE);
        if (mFuncConsoleTv != null) mFuncConsoleTv.setTypeface(Typeface.MONOSPACE);

        mBridge.addListener(mUsbListener);

        mDialog.setContentView(root);
        mDialog.setOnDismissListener(d -> {
            mBridge.removeListener(mUsbListener);
            mHandler.removeCallbacksAndMessages(null);
            mWorker.shutdownNow();
        });

        mDialog.show();
        Window w = mDialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = Math.max(dp(310), dm.widthPixels - dp(24));
            lp.height = Math.max(dp(400), (int) (dm.heightPixels * 0.78f));
            lp.gravity = Gravity.CENTER;
            lp.dimAmount = 0.70f;
            w.setAttributes(lp);
            w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }

        refreshAll();
    }

    @NonNull
    private View buildUsbOtgTab(int accent, int textPrimary, int textSecondary) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);

        mUsbDynamicCol = new LinearLayout(mActivity);
        mUsbDynamicCol.setOrientation(LinearLayout.VERTICAL);
        mUsbDynamicCol.setPadding(dp(14), dp(14), dp(14), dp(18));
        sv.addView(mUsbDynamicCol, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    @NonNull
    private View buildAdbBridgeTab(int accent, int textPrimary, int textSecondary) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);

        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(14), dp(14), dp(18));

        // 1. Wireless ADB Card
        LinearLayout wCard = makeCard();
        TextView wTitle = makeSectionTitle("Wireless Debugging & Pairing", accent);
        wCard.addView(wTitle);

        mWirelessStatusTv = new TextView(mActivity);
        mWirelessStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mWirelessStatusTv.setTextColor(textSecondary);
        mWirelessStatusTv.setLineSpacing(dp(2), 1.1f);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(4);
        stLp.bottomMargin = dp(10);
        wCard.addView(mWirelessStatusTv, stLp);

        LinearLayout wRow1 = new LinearLayout(mActivity);
        wRow1.setOrientation(LinearLayout.HORIZONTAL);
        wRow1.setGravity(Gravity.CENTER_VERTICAL);

        mWirelessToggleBtn = makePill("Toggle Wireless ADB", 0xFF0E1114, accent, 0);
        mWirelessToggleBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mWirelessToggleBtn.setOnClickListener(v -> {
            WirelessAdbEngine.toggleFromHud(mActivity);
            refreshAll();
        });
        wRow1.addView(mWirelessToggleBtn);

        TextView openSettingsBtn = makePill("Wireless Debug Settings", textPrimary, 0xFF262B33, 0x33FFFFFF);
        LinearLayout.LayoutParams osLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        osLp.leftMargin = dp(7);
        openSettingsBtn.setLayoutParams(osLp);
        openSettingsBtn.setOnClickListener(v -> WirelessAdbEngine.openWirelessDebuggingSettings(mActivity));
        wRow1.addView(openSettingsBtn);
        wCard.addView(wRow1);

        LinearLayout wRow2 = new LinearLayout(mActivity);
        wRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2Lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        r2Lp.topMargin = dp(8);
        wRow2.setLayoutParams(r2Lp);

        TextView pairCodeBtn = makePill("Pair with Code", textPrimary, 0xFF262B33, 0x33FFFFFF);
        pairCodeBtn.setOnClickListener(v -> showPairDialog());
        wRow2.addView(pairCodeBtn);

        TextView connectBtn = makePill("Connect Host:Port", textPrimary, 0xFF262B33, 0x33FFFFFF);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cbLp.leftMargin = dp(7);
        connectBtn.setLayoutParams(cbLp);
        connectBtn.setOnClickListener(v -> showConnectHostDialog());
        wRow2.addView(connectBtn);
        wCard.addView(wRow2);

        col.addView(wCard);

        // 2. ADB Daemon & Connected Targets Card
        LinearLayout dCard = makeCard();
        LinearLayout.LayoutParams dcLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dcLp.topMargin = dp(12);
        dCard.setLayoutParams(dcLp);

        dCard.addView(makeSectionTitle("ADB Targets & Transport Modes", accent));

        LinearLayout modeRow = new LinearLayout(mActivity);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mrLp.topMargin = dp(8);
        mrLp.bottomMargin = dp(8);
        modeRow.setLayoutParams(mrLp);

        TextView tcpBtn = makePill("TCP/IP 5555", textPrimary, 0xFF262B33, 0x33FFFFFF);
        tcpBtn.setOnClickListener(v -> runAdbAsync(Arrays.asList("tcpip", "5555"), true));
        modeRow.addView(tcpBtn);

        TextView usbModeBtn = makePill("USB Mode", textPrimary, 0xFF262B33, 0x33FFFFFF);
        LinearLayout.LayoutParams umLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        umLp.leftMargin = dp(6);
        usbModeBtn.setLayoutParams(umLp);
        usbModeBtn.setOnClickListener(v -> runAdbAsync(Collections.singletonList("usb"), true));
        modeRow.addView(usbModeBtn);

        TextView discBtn = makePill("Disconnect", textPrimary, 0xFF262B33, 0x33FFFFFF);
        LinearLayout.LayoutParams diLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        diLp.leftMargin = dp(6);
        discBtn.setLayoutParams(diLp);
        discBtn.setOnClickListener(v -> {
            WirelessAdbEngine.disconnect(mActivity);
            runAdbAsync(Collections.singletonList("disconnect"), true);
        });
        modeRow.addView(discBtn);
        dCard.addView(modeRow);

        if (!mBridge.isAdbBinaryInstalled()) {
            TextView installBtn = makePill("⬇ Install android-tools (adb/fastboot)", 0xFF0E1114, accent, 0);
            installBtn.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams ibLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ibLp.bottomMargin = dp(8);
            installBtn.setLayoutParams(ibLp);
            installBtn.setOnClickListener(v -> {
                sendCommandToTerminal("pkg install -y android-tools");
                mDialog.dismiss();
            });
            dCard.addView(installBtn);
        }

        mAdbDevicesOutputTv = new TextView(mActivity);
        mAdbDevicesOutputTv.setText("Querying adb devices...");
        mAdbDevicesOutputTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mAdbDevicesOutputTv.setTextColor(0xFFA5E6A1);
        mAdbDevicesOutputTv.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable termBg = new GradientDrawable();
        termBg.setColor(0xFF101317);
        termBg.setCornerRadius(dp(12));
        termBg.setStroke(dp(1), 0x22FFFFFF);
        mAdbDevicesOutputTv.setBackground(termBg);
        dCard.addView(mAdbDevicesOutputTv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        col.addView(dCard);
        sv.addView(col, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    @NonNull
    private View buildFunctionsTab(int accent, int textPrimary, int textSecondary) {
        ScrollView sv = new ScrollView(mActivity);
        sv.setFillViewport(true);

        LinearLayout col = new LinearLayout(mActivity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(14), dp(14), dp(14), dp(18));

        LinearLayout qCard = makeCard();
        qCard.addView(makeSectionTitle("Flexible ADB & USB Quick Functions", accent));

        // 2-column grid of quick actions
        String[][] actions = new String[][]{
            {"Devices -l", "adb:devices -l"},
            {"Port Forward", "dlg:forward"},
            {"Port Reverse", "dlg:reverse"},
            {"Self-Grant Perms", "grant_self"},
            {"Install APK", "dlg:install"},
            {"Push / Pull File", "dlg:pushpull"},
            {"Logcat Tail", "adb:logcat -d -t 80"},
            {"USB Port JSON", "bytemixer_port"},
            {"Developer Options", "dev_settings"},
            {"Reboot Menu", "dlg:reboot"}
        };

        for (int i = 0; i < actions.length; i += 2) {
            LinearLayout row = new LinearLayout(mActivity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.topMargin = dp(7);
            row.setLayoutParams(rLp);

            for (int j = 0; j < 2 && (i + j) < actions.length; j++) {
                final String label = actions[i + j][0];
                final String code = actions[i + j][1];
                TextView btn = makePill(label, textPrimary, 0xFF262B33, 0x33FFFFFF);
                btn.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (j == 1) bLp.leftMargin = dp(7);
                btn.setLayoutParams(bLp);
                btn.setOnClickListener(v -> dispatchQuickAction(code, accent));
                row.addView(btn);
            }
            qCard.addView(row);
        }
        col.addView(qCard);

        // Custom Interactive Runner
        LinearLayout cCard = makeCard();
        LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ccLp.topMargin = dp(12);
        cCard.setLayoutParams(ccLp);

        cCard.addView(makeSectionTitle("Interactive ADB / USB Bridge Runner", accent));

        LinearLayout inRow = new LinearLayout(mActivity);
        inRow.setOrientation(LinearLayout.HORIZONTAL);
        inRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams irLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        irLp.topMargin = dp(8);
        irLp.bottomMargin = dp(8);
        inRow.setLayoutParams(irLp);

        mCustomCmdInput = new EditText(mActivity);
        mCustomCmdInput.setHint("e.g. shell getprop ro.product.model  or  usb:status");
        mCustomCmdInput.setHintTextColor(0xFF6E7681);
        mCustomCmdInput.setTextColor(textPrimary);
        mCustomCmdInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mCustomCmdInput.setSingleLine(true);
        mCustomCmdInput.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable inBg = new GradientDrawable();
        inBg.setColor(0xFF101317);
        inBg.setCornerRadius(dp(99));
        inBg.setStroke(dp(1), 0x33FFFFFF);
        mCustomCmdInput.setBackground(inBg);
        inRow.addView(mCustomCmdInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView runBtn = makePill("Run", 0xFF0E1114, accent, 0);
        runBtn.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rbLp.leftMargin = dp(7);
        runBtn.setLayoutParams(rbLp);
        runBtn.setOnClickListener(v -> executeCustomInput());
        inRow.addView(runBtn);
        cCard.addView(inRow);

        mFuncConsoleTv = new TextView(mActivity);
        mFuncConsoleTv.setText("Ready. Prefix with 'usb:' for usb-bridge commands or enter any adb arguments.");
        mFuncConsoleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mFuncConsoleTv.setTextColor(0xFFE6EDF3);
        mFuncConsoleTv.setTextIsSelectable(true);
        mFuncConsoleTv.setPadding(dp(10), dp(8), dp(10), dp(10));
        GradientDrawable outBg = new GradientDrawable();
        outBg.setColor(0xFF101317);
        outBg.setCornerRadius(dp(12));
        outBg.setStroke(dp(1), 0x22FFFFFF);
        mFuncConsoleTv.setBackground(outBg);
        cCard.addView(mFuncConsoleTv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        col.addView(cCard);
        sv.addView(col, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return sv;
    }

    private void refreshAll() {
        if (mDialog == null || !mDialog.isShowing() || mActivity.isFinishing()) return;
        final int accent = StudioThemeEngine.getActivePalette(mActivity).primary;
        final int textPrimary = 0xFFE6EDF3;
        final int textSecondary = 0xFF9BA3AF;

        // 1. Rebuild USB / OTG tab
        if (mUsbDynamicCol != null) {
            mUsbDynamicCol.removeAllViews();
            StudioUsbOtgBridge.CollectionSummary sum = mBridge.getQuickSummary();

            LinearLayout pCard = makeCard();
            pCard.addView(makeSectionTitle("USB-C Port & OTG Host Telemetry", accent));

            String gadgetStr = sum.activeGadgetFunctions.isEmpty()
                ? "none"
                : android.text.TextUtils.join(", ", sum.activeGadgetFunctions);
            String portText = "Cable Plugged: " + (sum.usbCableConnected ? "Yes" : "No")
                + "   ·   OTG Host: " + (sum.otgHostActive ? "Active" : "Standby")
                + "\nWired ADB: " + (sum.wiredAdbActive ? "Active" : "Inactive")
                + "   ·   Functions: " + gadgetStr
                + "\nOTG Devices: " + sum.otgDeviceCount
                + "   ·   Accessories: " + sum.accessoryCount
                + "   ·   Serial Bridges: " + sum.activeSerialBridges;

            TextView pt = new TextView(mActivity);
            pt.setText(portText);
            pt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            pt.setTextColor(textSecondary);
            pt.setLineSpacing(dp(2), 1.12f);
            LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ptLp.topMargin = dp(6);
            ptLp.bottomMargin = dp(10);
            pCard.addView(pt, ptLp);

            LinearLayout pRow = new LinearLayout(mActivity);
            pRow.setOrientation(LinearLayout.HORIZONTAL);
            TextView sysUsbBtn = makePill("System USB Prefs", textPrimary, 0xFF262B33, 0x33FFFFFF);
            sysUsbBtn.setOnClickListener(v -> openSystemUsbSettings());
            pRow.addView(sysUsbBtn);

            TextView inspectJsonBtn = makePill("Open Telemetry in Byte Mixer", 0xFF0E1114, accent, 0);
            inspectJsonBtn.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams ijLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ijLp.leftMargin = dp(7);
            inspectJsonBtn.setLayoutParams(ijLp);
            inspectJsonBtn.setOnClickListener(v -> openPortTelemetryInByteMixer());
            pRow.addView(inspectJsonBtn);
            pCard.addView(pRow);
            mUsbDynamicCol.addView(pCard);

            // Attached USB OTG Devices
            UsbManager um = (UsbManager) mActivity.getSystemService(Activity.USB_SERVICE);
            List<UsbDevice> devices = (um != null && um.getDeviceList() != null)
                ? new ArrayList<>(um.getDeviceList().values()) : Collections.emptyList();

            if (devices.isEmpty()) {
                LinearLayout emptyCard = makeCard();
                LinearLayout.LayoutParams ecLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                ecLp.topMargin = dp(12);
                emptyCard.setLayoutParams(ecLp);
                emptyCard.addView(makeSectionTitle("Attached OTG Devices", accent));

                TextView hint = new TextView(mActivity);
                hint.setText("No USB OTG device currently attached.\n"
                    + "• Plug in any microcontroller (Arduino, ESP32, RP2040, STM32, FTDI, CP210x, CH340), flash drive, HID, SDR, or another Android phone over USB-C OTG.\n"
                    + "• Hotplug events automatically trigger ~/.termux/hooks/on-usb-attach.sh and light up the HUD USB icon.");
                hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
                hint.setTextColor(textSecondary);
                hint.setLineSpacing(dp(2), 1.12f);
                LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                hLp.topMargin = dp(6);
                emptyCard.addView(hint, hLp);
                mUsbDynamicCol.addView(emptyCard);
            } else {
                for (UsbDevice dev : devices) {
                    mUsbDynamicCol.addView(buildDeviceCard(um, dev, accent, textPrimary, textSecondary));
                }
            }

            // Active USB-Serial Bridges
            JSONArray bridges = mBridge.getPortStatusJson().optJSONArray("serial_bridges");
            if (bridges != null && bridges.length() > 0) {
                LinearLayout bCard = makeCard();
                LinearLayout.LayoutParams bcLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                bcLp.topMargin = dp(12);
                bCard.setLayoutParams(bcLp);
                bCard.addView(makeSectionTitle("Active USB-Serial TCP Bridges", accent));
                for (int i = 0; i < bridges.length(); i++) {
                    JSONObject b = bridges.optJSONObject(i);
                    if (b == null) continue;
                    final int port = b.optInt("port", StudioUsbOtgBridge.DEFAULT_SERIAL_TCP_PORT);
                    LinearLayout r = new LinearLayout(mActivity);
                    r.setOrientation(LinearLayout.HORIZONTAL);
                    r.setGravity(Gravity.CENTER_VERTICAL);
                    r.setPadding(0, dp(6), 0, dp(4));

                    TextView info = new TextView(mActivity);
                    info.setText("127.0.0.1:" + port + " · " + b.optString("driver") + " @ " + b.optInt("baud") + " baud");
                    info.setTextColor(textPrimary);
                    info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                    r.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                    TextView openNc = makePill("Terminal", 0xFF0E1114, accent, 0);
                    openNc.setOnClickListener(v -> {
                        sendCommandToTerminal("nc 127.0.0.1 " + port);
                        mDialog.dismiss();
                    });
                    r.addView(openNc);

                    TextView stopBtn = makePill("Stop", textPrimary, 0xFF3A2024, 0);
                    LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    sLp.leftMargin = dp(6);
                    stopBtn.setLayoutParams(sLp);
                    stopBtn.setOnClickListener(v -> mWorker.execute(() -> {
                        mBridge.stopSerialBridge(port);
                        mHandler.post(this::refreshAll);
                    }));
                    r.addView(stopBtn);
                    bCard.addView(r);
                }
                mUsbDynamicCol.addView(bCard);
            }
        }

        // 2. Refresh Wireless & ADB Bridge status
        if (mWirelessStatusTv != null) {
            boolean on = WirelessAdbEngine.isToggleEnabled(mActivity);
            mWirelessStatusTv.setText("Status: " + WirelessAdbEngine.getHumanStatus(mActivity)
                + "   ·   Auto-Connect: " + (on ? "Enabled" : "Off"));
            if (mWirelessToggleBtn != null) {
                mWirelessToggleBtn.setText(on ? "Disable Wireless ADB" : "Enable Wireless ADB");
            }
        }

        mWorker.execute(() -> {
            String devList = mBridge.isAdbBinaryInstalled()
                ? mBridge.runAdbCommand(Arrays.asList("devices", "-l"), 6).output
                : "adb not installed yet — tap 'Install android-tools' above or use Wireless ADB.";
            mHandler.post(() -> {
                if (mAdbDevicesOutputTv != null) mAdbDevicesOutputTv.setText(devList);
            });
        });
    }

    @NonNull
    private View buildDeviceCard(@Nullable UsbManager um,
                                 @NonNull UsbDevice dev,
                                 int accent,
                                 int textPrimary,
                                 int textSecondary) {
        LinearLayout card = makeCard();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        card.setLayoutParams(lp);

        JSONObject meta = StudioUsbOtgBridge.deviceToJson(um, dev);
        boolean hasPerm = meta.optBoolean("has_permission", false);
        String prod = meta.optString("product_name", "");
        String title = (!prod.isEmpty() ? prod : meta.optString("vendor_label", "USB Device"))
            + " (" + meta.optString("vid_pid_hex") + ")";
        card.addView(makeSectionTitle(title, accent));

        String detail = dev.getDeviceName()
            + " · " + meta.optString("device_class_name")
            + " · " + dev.getInterfaceCount() + " interface(s)"
            + "\nDriver Profile: " + meta.optString("detected_serial_driver")
            + " · Permission: " + (hasPerm ? "Granted ✓" : "Required")
            + (meta.optBoolean("is_otg_adb_peer") ? " · OTG Android ADB Peer!" : "");

        TextView tv = new TextView(mActivity);
        tv.setText(detail);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTextColor(textSecondary);
        tv.setPadding(0, dp(4), 0, dp(10));
        card.addView(tv);

        LinearLayout row = new LinearLayout(mActivity);
        row.setOrientation(LinearLayout.HORIZONTAL);

        if (!hasPerm) {
            TextView permBtn = makePill("Grant Permission", 0xFF0E1114, accent, 0);
            permBtn.setTypeface(Typeface.DEFAULT_BOLD);
            permBtn.setOnClickListener(v -> mWorker.execute(() -> {
                boolean ok = mBridge.requestPermissionBlocking(dev, 45);
                mHandler.post(() -> {
                    Toast.makeText(mActivity, ok ? "USB permission granted" : "USB permission denied", Toast.LENGTH_SHORT).show();
                    refreshAll();
                });
            }));
            row.addView(permBtn);
        }

        TextView serialBtn = makePill("Serial Bridge", 0xFF0E1114, accent, 0);
        serialBtn.setTypeface(Typeface.DEFAULT_BOLD);
        if (!hasPerm) {
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sLp.leftMargin = dp(6);
            serialBtn.setLayoutParams(sLp);
        }
        serialBtn.setOnClickListener(v -> showStartSerialDialog(dev));
        row.addView(serialBtn);

        TextView descBtn = makePill("Descriptors", textPrimary, 0xFF262B33, 0x33FFFFFF);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dLp.leftMargin = dp(6);
        descBtn.setLayoutParams(dLp);
        descBtn.setOnClickListener(v -> mWorker.execute(() -> {
            StudioUsbOtgBridge.CommandResult r = mBridge.dumpRawDescriptors(dev.getDeviceName());
            mHandler.post(() -> {
                StudioCodePreviewDialog viewer = new StudioCodePreviewDialog(
                    mActivity, StudioCodePreviewDialog.CodeType.CODE, r.output,
                    r.output.getBytes(StandardCharsets.UTF_8), null, dev.getDeviceName());
                viewer.preRenderAndShow(null, null);
            });
        }));
        row.addView(descBtn);

        TextView xferBtn = makePill("Raw I/O", textPrimary, 0xFF262B33, 0x33FFFFFF);
        LinearLayout.LayoutParams xLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        xLp.leftMargin = dp(6);
        xferBtn.setLayoutParams(xLp);
        xferBtn.setOnClickListener(v -> showRawTransferDialog(dev));
        row.addView(xferBtn);

        card.addView(row);
        return card;
    }

    private void showStartSerialDialog(@NonNull UsbDevice dev) {
        final String[] bauds = {"9600", "19200", "38400", "57600", "115200", "230400", "460800", "921600"};
        StudioDialogHelper.newThemedBuilder(mActivity)
            .setTitle("Start USB-Serial TCP Bridge (" + dev.getDeviceName() + ")")
            .setItems(bauds, (d, which) -> {
                final int baud = Integer.parseInt(bauds[which]);
                mWorker.execute(() -> {
                    StudioUsbOtgBridge.CommandResult res = mBridge.startSerialBridge(
                        dev.getDeviceName(), baud, StudioUsbOtgBridge.DEFAULT_SERIAL_TCP_PORT);
                    mHandler.post(() -> {
                        Toast.makeText(mActivity, res.output, Toast.LENGTH_LONG).show();
                        refreshAll();
                    });
                });
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showRawTransferDialog(@NonNull UsbDevice dev) {
        LinearLayout box = new LinearLayout(mActivity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        EditText cmdIn = new EditText(mActivity);
        cmdIn.setHint("control 0x80 0x06 0x0100 0 18   OR   bulk-in 0x81 64");
        cmdIn.setText("control 0x80 0x06 0x0100 0 18");
        cmdIn.setSingleLine(true);
        box.addView(cmdIn);

        StudioDialogHelper.newThemedBuilder(mActivity)
            .setTitle("Raw USB Endpoint Transfer")
            .setView(box)
            .setPositiveButton("Execute", (d, w) -> {
                String raw = cmdIn.getText().toString().trim();
                String[] parts = raw.split("\\s+");
                List<String> args = new ArrayList<>();
                if (parts.length > 0) {
                    args.add(parts[0]);
                    args.add(dev.getDeviceName());
                    for (int i = 1; i < parts.length; i++) args.add(parts[i]);
                }
                mWorker.execute(() -> {
                    StudioUsbOtgBridge.CommandResult res = mBridge.handleUsbBridgeCli(args, mActivity);
                    mHandler.post(() -> {
                        if (mFuncConsoleTv != null) mFuncConsoleTv.setText(res.output);
                        selectTab(Tab.FUNCTIONS, StudioThemeEngine.getActivePalette(mActivity).primary, 0xFF9BA3AF);
                    });
                });
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showPairDialog() {
        LinearLayout box = new LinearLayout(mActivity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        EditText hostPort = new EditText(mActivity);
        hostPort.setHint("Host:Port (leave blank if NSD beacon found)");
        hostPort.setSingleLine(true);
        box.addView(hostPort);

        EditText codeIn = new EditText(mActivity);
        codeIn.setHint("6-digit Pairing Code");
        codeIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        codeIn.setSingleLine(true);
        box.addView(codeIn);

        StudioDialogHelper.newThemedBuilder(mActivity)
            .setTitle("Pair Wireless ADB")
            .setView(box)
            .setPositiveButton("Pair", (d, w) -> {
                String hp = hostPort.getText().toString().trim();
                String code = codeIn.getText().toString().trim();
                if (code.isEmpty()) return;
                if (hp.isEmpty()) {
                    WirelessAdbEngine.submitPairingCode(mActivity, code);
                } else {
                    runAdbAsync(Arrays.asList("pair", hp, code), true);
                }
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void showConnectHostDialog() {
        EditText hpIn = new EditText(mActivity);
        hpIn.setHint("127.0.0.1:5555 or 192.168.1.x:port");
        hpIn.setSingleLine(true);
        LinearLayout box = new LinearLayout(mActivity);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        box.addView(hpIn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        StudioDialogHelper.newThemedBuilder(mActivity)
            .setTitle("Connect ADB Target")
            .setView(box)
            .setPositiveButton("Connect", (d, w) -> {
                String hp = hpIn.getText().toString().trim();
                if (!hp.isEmpty()) runAdbAsync(Arrays.asList("connect", hp), true);
            })
            .setNegativeButton("Cancel", null)
            .show();
    }

    private void dispatchQuickAction(@NonNull String code, int accent) {
        if (code.startsWith("adb:")) {
            String[] parts = code.substring(4).split("\\s+");
            runAdbAsync(Arrays.asList(parts), false);
            return;
        }
        switch (code) {
            case "grant_self":
                StudioNativeAuthority.selfElevateAllPrivileges(mActivity);
                Toast.makeText(mActivity, "Triggered ADB/Shizuku self-privilege elevation", Toast.LENGTH_SHORT).show();
                break;
            case "bytemixer_port":
                openPortTelemetryInByteMixer();
                break;
            case "dev_settings":
                try {
                    mActivity.startActivity(new android.content.Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                } catch (Throwable t) {
                    Toast.makeText(mActivity, "Unable to open Developer Options", Toast.LENGTH_SHORT).show();
                }
                break;
            case "dlg:forward":
            case "dlg:reverse": {
                final boolean isRev = "dlg:reverse".equals(code);
                EditText in = new EditText(mActivity);
                in.setHint("localPort remotePort (e.g. 8080 8080)");
                in.setText("8080 8080");
                LinearLayout box = new LinearLayout(mActivity);
                box.setPadding(dp(20), dp(12), dp(20), dp(4));
                box.addView(in, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                StudioDialogHelper.newThemedBuilder(mActivity)
                    .setTitle(isRev ? "ADB Port Reverse" : "ADB Port Forward")
                    .setView(box)
                    .setPositiveButton("Apply", (d, w) -> {
                        String[] p = in.getText().toString().trim().split("\\s+");
                        if (p.length >= 2) {
                            runAdbAsync(Arrays.asList(isRev ? "reverse" : "forward",
                                p[0].contains(":") ? p[0] : ("tcp:" + p[0]),
                                p[1].contains(":") ? p[1] : ("tcp:" + p[1])), false);
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
                break;
            }
            case "dlg:install": {
                EditText in = new EditText(mActivity);
                in.setHint("/sdcard/Download/app.apk");
                LinearLayout box = new LinearLayout(mActivity);
                box.setPadding(dp(20), dp(12), dp(20), dp(4));
                box.addView(in, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                StudioDialogHelper.newThemedBuilder(mActivity)
                    .setTitle("ADB Install APK")
                    .setView(box)
                    .setPositiveButton("Install", (d, w) -> {
                        String path = in.getText().toString().trim();
                        if (!path.isEmpty()) runAdbAsync(Arrays.asList("install", "-r", path), false);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
                break;
            }
            case "dlg:pushpull": {
                LinearLayout box = new LinearLayout(mActivity);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setPadding(dp(20), dp(12), dp(20), dp(4));
                EditText src = new EditText(mActivity);
                src.setHint("Source path");
                EditText dst = new EditText(mActivity);
                dst.setHint("Destination path");
                box.addView(src);
                box.addView(dst);
                StudioDialogHelper.newThemedBuilder(mActivity)
                    .setTitle("ADB Push / Pull")
                    .setView(box)
                    .setPositiveButton("Push", (d, w) -> runAdbAsync(
                        Arrays.asList("push", src.getText().toString().trim(), dst.getText().toString().trim()), false))
                    .setNeutralButton("Pull", (d, w) -> runAdbAsync(
                        Arrays.asList("pull", src.getText().toString().trim(), dst.getText().toString().trim()), false))
                    .setNegativeButton("Cancel", null)
                    .show();
                break;
            }
            case "dlg:reboot": {
                final String[] modes = {"Reboot System", "Reboot Recovery", "Reboot Bootloader", "Reboot Fastbootd"};
                final String[] args = {"", "recovery", "bootloader", "fastboot"};
                StudioDialogHelper.newThemedBuilder(mActivity)
                    .setTitle("ADB Reboot Target")
                    .setItems(modes, (d, which) -> {
                        List<String> cmd = args[which].isEmpty()
                            ? Collections.singletonList("reboot")
                            : Arrays.asList("reboot", args[which]);
                        runAdbAsync(cmd, false);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
                break;
            }
        }
    }

    private void executeCustomInput() {
        if (mCustomCmdInput == null) return;
        String raw = mCustomCmdInput.getText().toString().trim();
        if (raw.isEmpty()) return;
        if (mFuncConsoleTv != null) mFuncConsoleTv.setText("Running: " + raw + " ...");

        mWorker.execute(() -> {
            StudioUsbOtgBridge.CommandResult res;
            if (raw.toLowerCase(Locale.ROOT).startsWith("usb:")) {
                String rest = raw.substring(4).trim();
                List<String> args = rest.isEmpty()
                    ? Collections.singletonList("status")
                    : Arrays.asList(rest.split("\\s+"));
                res = mBridge.handleUsbBridgeCli(args, mActivity);
            } else {
                String cleaned = raw.startsWith("adb ") ? raw.substring(4).trim() : raw;
                res = mBridge.handleAdbBridgeCli(Arrays.asList(cleaned.split("\\s+")), mActivity);
            }
            final String out = res.output;
            mHandler.post(() -> {
                if (mFuncConsoleTv != null) mFuncConsoleTv.setText(out);
            });
        });
    }

    private void runAdbAsync(@NonNull List<String> args, boolean refreshDevicesAfter) {
        if (mFuncConsoleTv != null) {
            mFuncConsoleTv.setText("$ adb " + android.text.TextUtils.join(" ", args) + "\nRunning...");
        }
        mWorker.execute(() -> {
            StudioUsbOtgBridge.CommandResult res = mBridge.runAdbCommand(args, 20);
            mHandler.post(() -> {
                if (mFuncConsoleTv != null) mFuncConsoleTv.setText(res.output);
                Toast.makeText(mActivity, res.output.length() > 90 ? res.output.substring(0, 90) : res.output, Toast.LENGTH_SHORT).show();
                if (refreshDevicesAfter) refreshAll();
            });
        });
    }

    private void openPortTelemetryInByteMixer() {
        try {
            String json = mBridge.getPortStatusJson().toString(2);
            StudioCodePreviewDialog viewer = new StudioCodePreviewDialog(
                mActivity, StudioCodePreviewDialog.CodeType.JSON, json, null, null, "usb_port_telemetry.json");
            viewer.preRenderAndShow(null, null);
        } catch (Throwable ignored) {}
    }

    private void openSystemUsbSettings() {
        String[] actions = new String[]{
            "android.settings.USB_SETTINGS",
            Settings.ACTION_DEVICE_INFO_SETTINGS,
            Settings.ACTION_SETTINGS
        };
        for (String act : actions) {
            try {
                android.content.Intent i = new android.content.Intent(act);
                if (i.resolveActivity(mActivity.getPackageManager()) != null) {
                    mActivity.startActivity(i);
                    return;
                }
            } catch (Throwable ignored) {}
        }
    }

    private void sendCommandToTerminal(@NonNull String command) {
        if (mActivity instanceof TermuxActivity) {
            TerminalSession session = ((TermuxActivity) mActivity).getCurrentSession();
            if (session != null && session.isRunning()) {
                byte[] payload = (command + "\n").getBytes(StandardCharsets.UTF_8);
                session.write(payload, 0, payload.length);
                return;
            }
        }
        StudioPrefsManager.sPendingTerminalCommand = command;
    }

    private void selectTab(@NonNull Tab tab, int accent, int mutedText) {
        if (mUsbView != null) mUsbView.setVisibility(tab == Tab.USB_OTG ? View.VISIBLE : View.GONE);
        if (mAdbView != null) mAdbView.setVisibility(tab == Tab.ADB_BRIDGE ? View.VISIBLE : View.GONE);
        if (mFuncsView != null) mFuncsView.setVisibility(tab == Tab.FUNCTIONS ? View.VISIBLE : View.GONE);

        styleSegment(mTabUsb, tab == Tab.USB_OTG, accent, mutedText);
        styleSegment(mTabAdb, tab == Tab.ADB_BRIDGE, accent, mutedText);
        styleSegment(mTabFuncs, tab == Tab.FUNCTIONS, accent, mutedText);
    }

    private TextView makeSegment(@NonNull String label) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setPadding(dp(9), dp(5), dp(9), dp(5));
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        return tv;
    }

    private void styleSegment(@Nullable TextView tv, boolean active, int accent, int muted) {
        if (tv == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(99));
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

    private LinearLayout makeCard() {
        LinearLayout c = new LinearLayout(mActivity);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF15181D);
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), 0x22FFFFFF);
        c.setBackground(bg);
        return c;
    }

    private TextView makeSectionTitle(@NonNull String title, int accent) {
        TextView tv = new TextView(mActivity);
        tv.setText(title);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(accent);
        return tv;
    }

    private TextView makePill(@NonNull String label, int textColor, int bgColor, int strokeColor) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTextColor(textColor);
        tv.setPadding(dp(11), dp(6), dp(11), dp(6));
        tv.setMaxLines(1);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(99));
        if (strokeColor != 0) bg.setStroke(dp(1), strokeColor);
        tv.setBackground(bg);
        return tv;
    }

    private int dp(int v) {
        return (int) (v * mActivity.getResources().getDisplayMetrics().density + 0.5f);
    }
}
