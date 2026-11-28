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
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Simple, curved Material 3 <b>USB &amp; OTG Suite</b> matching {@link StudioProxyDialog}.
 *
 * <p>Provides instant wired connection status (immediately reporting CONNECTED vs NOT CONNECTED
 * on cable plug/unplug), adaptive Host/Peripheral source telemetry, OTG device explorer, raw USB
 * descriptors &amp; control transfers, USB-Serial TCP bridge, and removable SD Card / USB drive
 * formatting.</p>
 */
public final class StudioUsbAdbDialog {

    private final Activity mActivity;
    private final StudioUsbOtgBridge mBridge;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mWorker = Executors.newSingleThreadExecutor();

    private Dialog mDialog;
    private TextView mSubtitleTv;
    private LinearLayout mConnectionBanner;
    private TextView mConnectionTitleTv;
    private TextView mConnectionDetailTv;
    private TextView mStatsPillTv;
    private LinearLayout mBodyCol;

    private final StudioUsbOtgBridge.StateListener mUsbListener = () -> mHandler.post(this::refreshUiAsync);

    private StudioUsbAdbDialog(@NonNull Activity activity) {
        mActivity = activity;
        mBridge = StudioUsbOtgBridge.getInstance(activity);
    }

    public static void show(@NonNull Activity activity) {
        showUsbOtg(activity);
    }

    public static void showUsbOtg(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        new StudioUsbAdbDialog(activity).present();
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
        titleTv.setText("USB & OTG");
        titleTv.setTextColor(accent);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18.5f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(titleTv);

        mSubtitleTv = new TextView(mActivity);
        mSubtitleTv.setText("Live wired USB port monitor, OTG peripherals & removable storage");
        mSubtitleTv.setTextColor(0xFF9AA4B2);
        mSubtitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mSubtitleTv.setPadding(0, dp(3), 0, dp(10));
        root.addView(mSubtitleTv);

        // Instant Wired Connection Status Banner (prominently shows CONNECTED vs NOT CONNECTED)
        mConnectionBanner = new LinearLayout(mActivity);
        mConnectionBanner.setOrientation(LinearLayout.VERTICAL);
        mConnectionBanner.setPadding(dp(14), dp(11), dp(14), dp(11));
        mConnectionTitleTv = new TextView(mActivity);
        mConnectionTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        mConnectionTitleTv.setTypeface(Typeface.DEFAULT_BOLD);
        mConnectionBanner.addView(mConnectionTitleTv);

        mConnectionDetailTv = new TextView(mActivity);
        mConnectionDetailTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mConnectionDetailTv.setPadding(0, dp(2), 0, 0);
        mConnectionBanner.addView(mConnectionDetailTv);
        root.addView(mConnectionBanner);

        // Live Summary Pill
        mStatsPillTv = new TextView(mActivity);
        mStatsPillTv.setTextColor(palette.primaryLight);
        mStatsPillTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mStatsPillTv.setPadding(dp(14), dp(9), dp(14), dp(9));
        GradientDrawable statBg = new GradientDrawable();
        statBg.setColor(0xFF1D232A);
        statBg.setCornerRadius(dp(16));
        statBg.setStroke(dp(1), 0xFF2D333B);
        mStatsPillTv.setBackground(statBg);
        LinearLayout.LayoutParams statLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statLp.topMargin = dp(8);
        root.addView(mStatsPillTv, statLp);

        // Scrollable Clean Material 3 List Cards
        ScrollView sv = new ScrollView(mActivity);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        svLp.topMargin = dp(10);
        svLp.bottomMargin = dp(12);
        mBodyCol = new LinearLayout(mActivity);
        mBodyCol.setOrientation(LinearLayout.VERTICAL);
        sv.addView(mBodyCol);
        root.addView(sv, svLp);

        // Clean Footer Pill Row
        LinearLayout footer = new LinearLayout(mActivity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        Button refreshBtn = createFooterPill("Refresh", 0xFF252A30, accent);
        refreshBtn.setOnClickListener(v -> refreshUiAsync());

        Button jsonBtn = createFooterPill("Inspect JSON", 0xFF252A30, accent);
        jsonBtn.setOnClickListener(v -> openTelemetryInByteMixer());

        Button closeBtn = createFooterPill("Close", accent, 0xFF101318);
        closeBtn.setOnClickListener(v -> mDialog.dismiss());

        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        bLp.leftMargin = dp(8);
        footer.addView(refreshBtn, bLp);
        footer.addView(jsonBtn, bLp);
        footer.addView(closeBtn, bLp);
        root.addView(footer);

        mDialog.setContentView(root);
        mDialog.setOnDismissListener(d -> {
            mBridge.removeListener(mUsbListener);
            mWorker.shutdownNow();
        });

        mBridge.addListener(mUsbListener);
        StudioFontHelper.applyGlobalFont(mActivity, root);
        mDialog.show();
        applyCurvedWindowBounds();
        refreshUiAsync();
    }

    private void refreshUiAsync() {
        if (mDialog == null || mActivity.isFinishing() || mActivity.isDestroyed()) return;
        try {
            mWorker.execute(() -> {
                StudioUsbOtgBridge.CollectionSummary sum = mBridge.getQuickSummary();
                List<StudioUsbOtgBridge.RemovableStorageItem> drives = mBridge.listRemovableStorageItems();
                mHandler.post(() -> {
                    if (mDialog == null || !mDialog.isShowing() || mActivity.isFinishing() || mActivity.isDestroyed()) return;
                    renderUi(sum, drives);
                });
            });
        } catch (Throwable ignored) {}
    }

    private void renderUi(@NonNull StudioUsbOtgBridge.CollectionSummary sum,
                          @NonNull List<StudioUsbOtgBridge.RemovableStorageItem> drives) {
        if (mBodyCol == null) return;
        boolean connected = sum.usbCableConnected || sum.otgDeviceCount > 0 || sum.accessoryCount > 0;

        GradientDrawable bannerBg = new GradientDrawable();
        bannerBg.setCornerRadius(dp(18));
        if (connected) {
            bannerBg.setColor(0xFF132D24);
            bannerBg.setStroke(dp(1), 0xFF34D399);
            mConnectionTitleTv.setTextColor(0xFF6EE7B7);
            mConnectionDetailTv.setTextColor(0xFFD1FAE5);
            String modeSuffix = "";
            if (!sum.activeGadgetFunctions.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < sum.activeGadgetFunctions.size(); i++) {
                    if (i > 0) sb.append(", ");
                    sb.append(sum.activeGadgetFunctions.get(i).toUpperCase(java.util.Locale.ROOT));
                }
                modeSuffix = " · " + sb;
            }
            if (sum.otgDeviceCount > 0) {
                mConnectionTitleTv.setText("● CONNECTED — USB OTG Host (" + sum.otgDeviceCount + " device"
                    + (sum.otgDeviceCount == 1 ? "" : "s") + ")");
                mConnectionDetailTv.setText(sum.role.summary);
            } else {
                mConnectionTitleTv.setText("● CONNECTED — Wired USB Link" + modeSuffix);
                mConnectionDetailTv.setText(sum.role.badge + " · " + sum.role.summary);
            }
        } else {
            bannerBg.setColor(0xFF1E222A);
            bannerBg.setStroke(dp(1), 0xFF47505E);
            mConnectionTitleTv.setTextColor(0xFFE2E8F0);
            mConnectionDetailTv.setTextColor(0xFF9AA4B2);
            mConnectionTitleTv.setText("○ NOT CONNECTED");
            mConnectionDetailTv.setText("No wired USB cable or OTG device detected · Updates instantly on plug-in");
        }
        mConnectionBanner.setBackground(bannerBg);

        mSubtitleTv.setText(sum.role.badge + " · Instant wired cable & OTG hardware monitor");
        mStatsPillTv.setText("OTG Devices: " + sum.otgDeviceCount
            + "   ·   Drives: " + drives.size()
            + "   ·   Serial Bridges: " + sum.activeSerialBridges);

        populateUsbOtgBody(sum, drives);
        StudioFontHelper.applyGlobalFont(mActivity, mBodyCol);
    }

    private void populateUsbOtgBody(@NonNull StudioUsbOtgBridge.CollectionSummary sum,
                                    @NonNull List<StudioUsbOtgBridge.RemovableStorageItem> drives) {
        mBodyCol.removeAllViews();

        // Card 1: Connection & Hardware
        addSectionLabel("CONNECTION & OTG HARDWARE");
        LinearLayout connCard = createSurfaceCard();
        addListRow(connCard, "Connected Source Telemetry",
            "Inspect USB role, controller, power/speed & connected peer",
            true, v -> showConnectedSourceSheet());
        addListRow(connCard, "Attached OTG Devices (" + sum.otgDeviceCount + ")",
            sum.otgDeviceCount > 0
                ? "Grant USB permission, inspect descriptors & raw transfers"
                : "No OTG peripheral plugged in · Tap to rescan bus",
            true, v -> showOtgDevicesSheet());
        addListRow(connCard, "USB-Serial & UART Bridge (" + sum.activeSerialBridges + " active)",
            "Start local TCP serial tunnel & send AT / Hex frames",
            true, v -> showSerialBridgeManagerSheet());
        addListRow(connCard, "Android USB Preferences",
            "Switch USB mode (File Transfer, MIDI, PTP, Charging)",
            false, v -> openSystemUsbSettings());
        mBodyCol.addView(connCard);

        // Card 2: Removable SD Card & USB Storage
        addSectionLabel("SD CARD & USB STORAGE");
        LinearLayout storageCard = createSurfaceCard();
        addListRow(storageCard, "Format SD Card or USB Drive",
            drives.isEmpty()
                ? "Insert SD card or OTG flash drive (internal storage locked)"
                : drives.size() + " removable volume(s) ready for FAT32 / exFAT format",
            true, v -> showRemovableStorageSheet());
        addListRow(storageCard, "Android Storage Settings",
            "Open system removable media & eject controls",
            false, v -> openSystemStorageSettings());
        mBodyCol.addView(storageCard);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Clean Curved M3 Sub-Sheets (USB/OTG)                                                         */
    /* -------------------------------------------------------------------------------------------- */

    private void showConnectedSourceSheet() {
        mWorker.execute(() -> {
            String quick = mBridge.fetchConnectedSourceReport(false);
            mHandler.post(() -> {
                if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
                final TextView reportTv = new TextView(mActivity);
                reportTv.setText(quick);
                reportTv.setTextColor(0xFFECEFF1);
                reportTv.setTypeface(Typeface.MONOSPACE);
                reportTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                reportTv.setTextIsSelectable(true);
                reportTv.setPadding(dp(14), dp(12), dp(14), dp(12));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xFF101318);
                bg.setCornerRadius(dp(16));
                reportTv.setBackground(bg);

                ScrollView sv = new ScrollView(mActivity);
                sv.setPadding(dp(20), dp(10), dp(20), dp(6));
                sv.addView(reportTv);

                StudioDialogHelper.showThemedDialog(mActivity,
                    StudioDialogHelper.newThemedBuilder(mActivity)
                        .setTitle("Connected Source Telemetry")
                        .setView(sv)
                        .setPositiveButton("Deep-Fetch", (d, w) -> {
                            Toast.makeText(mActivity, "Probing connected source…", Toast.LENGTH_SHORT).show();
                            mWorker.execute(() -> {
                                String deep = mBridge.fetchConnectedSourceReport(true);
                                mHandler.post(() -> showTextModal("Deep Source Report", deep));
                            });
                        })
                        .setNeutralButton("Copy", (d, w) -> copyToClipboard("USB Source", reportTv.getText().toString()))
                        .setNegativeButton("Close", null));
            });
        });
    }

    private void showOtgDevicesSheet() {
        UsbManager um = (UsbManager) mActivity.getSystemService(Context.USB_SERVICE);
        List<UsbDevice> devices = new ArrayList<>();
        if (um != null && um.getDeviceList() != null) devices.addAll(um.getDeviceList().values());
        if (devices.isEmpty()) {
            showTextModal("Attached OTG Devices",
                "No downstream USB OTG device detected right now.\n\nPlug in a USB-C OTG flash drive, SD reader, ESP32/Arduino/FTDI/CH340 UART adapter, or USB peripheral.");
            return;
        }
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            UsbDevice d = devices.get(i);
            JSONObject j = StudioUsbOtgBridge.deviceToJson(um, d);
            String name = j.optString("product_name", "").trim();
            if (name.isEmpty()) name = j.optString("vendor_label", "USB Device");
            labels[i] = name + " (" + j.optString("vid_pid_hex") + ")"
                + (j.optBoolean("has_permission") ? " ✓" : " · Needs Perm");
        }
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Attached OTG Devices")
                .setItems(labels, (d, which) -> showSingleOtgDeviceActions(um, devices.get(which)))
                .setNegativeButton("Close", null));
    }

    private void showSingleOtgDeviceActions(@NonNull UsbManager um, @NonNull UsbDevice dev) {
        JSONObject j = StudioUsbOtgBridge.deviceToJson(um, dev);
        String devName = dev.getDeviceName();
        boolean hasPerm = j.optBoolean("has_permission", false);
        String[] ops = {
            hasPerm ? "Permission Already Granted ✓" : "Grant USB Permission",
            "Dump Raw USB Descriptors & Hex",
            "Start USB-Serial TCP Bridge",
            "Raw Control Transfer",
            "Open Full JSON in Byte Mixer"
        };
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle(j.optString("vendor_label") + " · " + j.optString("vid_pid_hex"))
                .setItems(ops, (d, which) -> {
                    switch (which) {
                        case 0:
                            mWorker.execute(() -> {
                                boolean ok = mBridge.requestPermissionBlocking(dev, 30);
                                mHandler.post(() -> {
                                    Toast.makeText(mActivity, ok ? "USB permission granted" : "Permission denied", Toast.LENGTH_SHORT).show();
                                    refreshUiAsync();
                                });
                            });
                            break;
                        case 1:
                            mWorker.execute(() -> {
                                StudioUsbOtgBridge.CommandResult r = mBridge.dumpRawDescriptors(devName);
                                mHandler.post(() -> showTextModal("USB Descriptors · " + devName, r.output));
                            });
                            break;
                        case 2:
                            promptStartSerialBridge(devName);
                            break;
                        case 3:
                            promptRawUsbTransfer(devName);
                            break;
                        case 4:
                            try {
                                mDialog.dismiss();
                                new StudioCodePreviewDialog(mActivity, StudioCodePreviewDialog.CodeType.JSON,
                                    j.toString(2), null, null, "usb-device-" + j.optString("vid_pid_hex") + ".json")
                                    .preRenderAndShow(null, null);
                            } catch (Throwable ignored) {}
                            break;
                    }
                })
                .setNegativeButton("Close", null));
    }

    private void showSerialBridgeManagerSheet() {
        JSONArray bridges = mBridge.getPortStatusJson().optJSONArray("serial_bridges");
        List<String> items = new ArrayList<>();
        List<Integer> ports = new ArrayList<>();
        items.add("+ Start New USB-Serial TCP Bridge");
        if (bridges != null) {
            for (int i = 0; i < bridges.length(); i++) {
                JSONObject b = bridges.optJSONObject(i);
                if (b == null) continue;
                int port = b.optInt("port", StudioUsbOtgBridge.DEFAULT_SERIAL_TCP_PORT);
                ports.add(port);
                items.add("Active: " + b.optString("endpoint") + " · " + b.optString("driver")
                    + " @ " + b.optInt("baud") + " baud");
            }
        }
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("USB-Serial & UART Bridge")
                .setItems(items.toArray(new String[0]), (d, which) -> {
                    if (which == 0) {
                        promptStartSerialBridge("first");
                    } else {
                        int port = ports.get(which - 1);
                        showActiveSerialBridgeActions(port);
                    }
                })
                .setNegativeButton("Close", null));
    }

    private void showActiveSerialBridgeActions(int port) {
        String[] ops = {"Send AT / Text Line", "Send Raw Hex Bytes", "Stop Bridge on Port " + port};
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Serial Bridge 127.0.0.1:" + port)
                .setItems(ops, (d, which) -> {
                    if (which == 2) {
                        Toast.makeText(mActivity, mBridge.stopSerialBridge(port).output, Toast.LENGTH_SHORT).show();
                        refreshUiAsync();
                        return;
                    }
                    boolean hex = (which == 1);
                    EditText in = makeInput(hex ? "Hex bytes (e.g. 41 54 0D 0A)" : "Command (e.g. AT+GMR)");
                    in.setText(hex ? "41 54 0D 0A" : "AT");
                    StudioDialogHelper.showThemedDialog(mActivity,
                        StudioDialogHelper.newThemedBuilder(mActivity)
                            .setTitle(hex ? "Send Hex to Serial" : "Send Command to Serial")
                            .setView(wrapInputs(in))
                            .setPositiveButton("Send", (d2, w2) -> {
                                String payload = in.getText().toString().trim();
                                mWorker.execute(() -> {
                                    StudioUsbOtgBridge.CommandResult r =
                                        mBridge.sendToActiveSerialBridge(port, payload, hex);
                                    mHandler.post(() -> showTextModal("Serial Bridge Reply", r.output));
                                });
                            })
                            .setNegativeButton("Cancel", null));
                })
                .setNegativeButton("Close", null));
    }

    private void showRemovableStorageSheet() {
        mWorker.execute(() -> {
            List<StudioUsbOtgBridge.RemovableStorageItem> drives = mBridge.listRemovableStorageItems();
            mHandler.post(() -> {
                if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
                if (drives.isEmpty()) {
                    StudioDialogHelper.showThemedDialog(mActivity,
                        StudioDialogHelper.newThemedBuilder(mActivity)
                            .setTitle("Removable SD & USB Storage")
                            .setMessage("No removable SD card or USB OTG drive detected.\n\nInsert a microSD card or plug a USB flash drive / reader into the USB-C port. Internal device storage is hardware-locked and never shown.")
                            .setPositiveButton("Storage Settings", (d, w) -> openSystemStorageSettings())
                            .setNegativeButton("Close", null));
                    return;
                }
                String[] labels = new String[drives.size()];
                for (int i = 0; i < drives.size(); i++) {
                    StudioUsbOtgBridge.RemovableStorageItem item = drives.get(i);
                    String cap = item.totalBytes > 0 ? (" · " + StudioCodePreviewDialog.formatBytes(item.totalBytes)) : "";
                    labels[i] = item.title + " [" + ("USB_OTG".equals(item.kind) ? "USB" : "SD") + "]" + cap;
                }
                StudioDialogHelper.showThemedDialog(mActivity,
                    StudioDialogHelper.newThemedBuilder(mActivity)
                        .setTitle("Select Removable Drive to Format")
                        .setItems(labels, (d, which) -> promptFormatRemovableVolume(drives.get(which)))
                        .setNegativeButton("Cancel", null));
            });
        });
    }

    private void promptFormatRemovableVolume(@NonNull StudioUsbOtgBridge.RemovableStorageItem item) {
        final String[] selectedFs = {"FAT32"};
        final int accent = StudioThemeEngine.getActivePalette(mActivity).primary;

        LinearLayout box = new LinearLayout(mActivity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(10), dp(20), dp(6));

        TextView warn = new TextView(mActivity);
        warn.setText("Formatting '" + item.title + "' (" + item.id + ") erases all data on this removable volume.");
        warn.setTextColor(0xFFFFB4AB);
        warn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        warn.setPadding(0, 0, 0, dp(10));
        box.addView(warn);

        LinearLayout fsRow = new LinearLayout(mActivity);
        fsRow.setOrientation(LinearLayout.HORIZONTAL);
        fsRow.setPadding(0, 0, 0, dp(10));
        final TextView fatBtn = makeMiniPill("FAT32 (Universal)", 0xFF101318, accent);
        final TextView exfatBtn = makeMiniPill("exFAT", 0xFFECEFF1, 0xFF252A30);
        LinearLayout.LayoutParams exLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        exLp.leftMargin = dp(8);
        exfatBtn.setLayoutParams(exLp);
        fatBtn.setOnClickListener(v -> {
            selectedFs[0] = "FAT32";
            styleMiniPill(fatBtn, true, accent);
            styleMiniPill(exfatBtn, false, accent);
        });
        exfatBtn.setOnClickListener(v -> {
            selectedFs[0] = "EXFAT";
            styleMiniPill(fatBtn, false, accent);
            styleMiniPill(exfatBtn, true, accent);
        });
        fsRow.addView(fatBtn);
        fsRow.addView(exfatBtn);
        box.addView(fsRow);

        EditText labelIn = makeInput("Volume Label (max 11 chars)");
        labelIn.setText("STUDIO_USB");
        box.addView(labelIn);

        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Format " + item.title)
                .setView(box)
                .setPositiveButton("Erase & Format", (d, w) -> {
                    String lbl = labelIn.getText().toString().trim();
                    Toast.makeText(mActivity, "Formatting " + item.title + "…", Toast.LENGTH_SHORT).show();
                    mWorker.execute(() -> {
                        StudioUsbOtgBridge.CommandResult res =
                            mBridge.formatRemovableStorage(item.id, selectedFs[0], lbl);
                        mHandler.post(() -> {
                            showTextModal(res.ok ? "Format Complete" : "Formatter Output", res.output);
                            refreshUiAsync();
                        });
                    });
                })
                .setNegativeButton("Cancel", null));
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
                            refreshUiAsync();
                        });
                    });
                })
                .setNegativeButton("Cancel", null));
    }

    private void promptRawUsbTransfer(@NonNull String devName) {
        EditText reqTypeIn = makeInput("bmRequestType (hex, e.g. 0x80)");
        reqTypeIn.setText("0x80");
        EditText reqIn = makeInput("bRequest (hex, e.g. 0x06)");
        reqIn.setText("0x06");
        EditText valIn = makeInput("wValue (hex, e.g. 0x0100)");
        valIn.setText("0x0100");
        EditText lenIn = makeInput("Length (bytes)");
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

    /* -------------------------------------------------------------------------------------------- */
    /* System Intents & Helpers                                                                     */
    /* -------------------------------------------------------------------------------------------- */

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

    private void openTelemetryInByteMixer() {
        mWorker.execute(() -> {
            String json;
            try {
                json = mBridge.getPortStatusJson().toString(2);
            } catch (Throwable t) {
                return;
            }
            mHandler.post(() -> {
                if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
                if (mDialog != null && mDialog.isShowing()) mDialog.dismiss();
                new StudioCodePreviewDialog(
                    mActivity,
                    StudioCodePreviewDialog.CodeType.JSON,
                    json,
                    null,
                    null,
                    "usb-otg-status.json")
                    .preRenderAndShow(null, null);
            });
        });
    }

    private void copyToClipboard(@NonNull String label, @NonNull String text) {
        ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(mActivity, "Copied", Toast.LENGTH_SHORT).show();
        }
    }

    private void showTextModal(@NonNull String title, @NonNull String content) {
        if (mActivity.isFinishing() || mActivity.isDestroyed()) return;
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle(title)
                .setMessage(content)
                .setPositiveButton("Close", null));
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Clean Material 3 Curved Component Builders (Unified with Proxy Dashboard & Settings)         */
    /* -------------------------------------------------------------------------------------------- */

    private void applyCurvedWindowBounds() {
        if (mDialog == null || mDialog.getWindow() == null) return;
        Window w = mDialog.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.width = Math.max(dp(300), dm.widthPixels - dp(28));
        lp.height = Math.min((int) (dm.heightPixels * 0.80f), dp(640));
        lp.gravity = Gravity.CENTER;
        lp.dimAmount = 0.72f;
        w.setAttributes(lp);
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void addSectionLabel(@NonNull String text) {
        TextView tv = new TextView(mActivity);
        tv.setText(text);
        tv.setTextColor(0xFF7D8590);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(4), dp(6), dp(4), dp(6));
        mBodyCol.addView(tv);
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

        if (addDivider) {
            View div = new View(mActivity);
            div.setBackgroundColor(0xFF282F38);
            LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            dLp.leftMargin = dp(14);
            dLp.rightMargin = dp(14);
            card.addView(div, dLp);
        }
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
