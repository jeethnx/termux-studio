package com.termux.app.custom;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * <b>Native USB Port, OTG Host/Peripheral Role Engine, Wired ADB Bridge &amp; Removable Storage Formatter</b>.
 *
 * <p>Detects whether this device is <b>hosting</b> a downstream USB/OTG connection (sending commands to a
 * connected Android phone, Mass Storage drive, or UART/MCU peripheral) OR <b>connected to an upstream
 * host machine</b> (receiving wired USB/ADB commands from a PC/Mac/Linux host), fetches detailed source
 * telemetry for every scenario, executes wired ADB / native USB transfers, and formats removable SD cards
 * and connected USB OTG drives safely.</p>
 */
public final class StudioUsbOtgBridge {

    private static final String LOG_TAG = "StudioUsbOtgBridge";
    public static final String ACTION_USB_PERMISSION = "com.termux.studio.USB_PERMISSION";
    public static final int DEFAULT_SERIAL_TCP_PORT = 18880;

    // Native Wired USB ADB protocol constants
    public static final int ADB_CMD_CNXN = 0x4E584E43; // "CNXN"
    public static final int ADB_CMD_AUTH = 0x48545541; // "AUTH"
    public static final int ADB_VERSION = 0x01000001;
    public static final int ADB_MAXDATA = 256 * 1024;

    // USB Mass Storage Bulk-Only Transport (BOT) signatures
    private static final int USB_BOT_CBW_SIGNATURE = 0x43425355; // "USBC"
    private static final int USB_BOT_CSW_SIGNATURE = 0x53425355; // "USBS"
    private static final AtomicInteger sBotTagGenerator = new AtomicInteger(100);

    public enum ConnectionRole {
        HOSTING_OTG_ADB(
            "HOSTING · OUTBOUND WIRED ADB",
            "This device is the USB Host driving a connected Android target over OTG."),
        HOSTING_OTG_PERIPHERAL(
            "HOSTING · DOWNSTREAM USB OTG",
            "This device is the USB Host powering an attached USB peripheral / storage drive."),
        CONNECTED_TO_HOST_MACHINE(
            "PERIPHERAL · CONNECTED TO HOST",
            "Plugged into an upstream host machine (PC/Mac/Linux/Host) — ready to receive wired USB / ADB."),
        ACCESSORY_MODE(
            "ACCESSORY · UPSTREAM AOA HOST",
            "Connected to an Android Open Accessory host controller."),
        IDLE_STANDALONE(
            "STANDALONE · PORT READY",
            "No active wired peer detected. Ready to host OTG hardware or accept a host cable.");

        @NonNull public final String badge;
        @NonNull public final String summary;

        ConnectionRole(@NonNull String badge, @NonNull String summary) {
            this.badge = badge;
            this.summary = summary;
        }
    }

    public interface StateListener {
        void onUsbOrAdbStateChanged();
    }

    public static final class CommandResult {
        public final boolean ok;
        public final int exitCode;
        @NonNull public final String output;

        public CommandResult(boolean ok, int exitCode, @NonNull String output) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    public static final class RemovableStorageItem {
        @NonNull public final String id;
        @NonNull public final String title;
        @NonNull public final String kind; // "SD_CARD" or "USB_OTG"
        @NonNull public final String state;
        @Nullable public final String mountPath;
        @Nullable public final String volumeId; // e.g. public:179,65
        @Nullable public final String usbDeviceName; // e.g. /dev/bus/usb/001/002
        public final long totalBytes;
        public final long freeBytes;
        public final boolean canDirectUsbFormat;

        public RemovableStorageItem(@NonNull String id,
                                    @NonNull String title,
                                    @NonNull String kind,
                                    @NonNull String state,
                                    @Nullable String mountPath,
                                    @Nullable String volumeId,
                                    @Nullable String usbDeviceName,
                                    long totalBytes,
                                    long freeBytes,
                                    boolean canDirectUsbFormat) {
            this.id = id;
            this.title = title;
            this.kind = kind;
            this.state = state;
            this.mountPath = mountPath;
            this.volumeId = volumeId;
            this.usbDeviceName = usbDeviceName;
            this.totalBytes = totalBytes;
            this.freeBytes = freeBytes;
            this.canDirectUsbFormat = canDirectUsbFormat;
        }
    }

    public static final class SerialBridgeSession {
        public final int tcpPort;
        public final int baudRate;
        @NonNull public final String deviceName;
        @NonNull public final String driverProfile;
        private final AtomicBoolean mRunning = new AtomicBoolean(true);
        @Nullable private ServerSocket mServer;
        @Nullable private UsbDeviceConnection mConn;
        @Nullable private UsbInterface mDataInterface;
        @Nullable private UsbInterface mCtrlInterface;

        SerialBridgeSession(int tcpPort, int baudRate, @NonNull String deviceName, @NonNull String driverProfile) {
            this.tcpPort = tcpPort;
            this.baudRate = baudRate;
            this.deviceName = deviceName;
            this.driverProfile = driverProfile;
        }

        public boolean isRunning() {
            return mRunning.get() && mServer != null && !mServer.isClosed();
        }

        public void stop() {
            mRunning.set(false);
            try { if (mServer != null) mServer.close(); } catch (Throwable ignored) {}
            try {
                if (mConn != null) {
                    if (mDataInterface != null) mConn.releaseInterface(mDataInterface);
                    if (mCtrlInterface != null && mCtrlInterface != mDataInterface) {
                        mConn.releaseInterface(mCtrlInterface);
                    }
                    mConn.close();
                }
            } catch (Throwable ignored) {}
        }
    }

    private static volatile StudioUsbOtgBridge sInstance;

    private final Context mContext;
    private final CopyOnWriteArrayList<StateListener> mListeners = new CopyOnWriteArrayList<>();
    private final Map<Integer, SerialBridgeSession> mSerialBridges = new ConcurrentHashMap<>();
    private boolean mReceiverRegistered = false;

    // Live cached state from system broadcasts for instant wired cable detection.
    private volatile boolean mLiveUsbStateSeen = false;
    private volatile boolean mLiveUsbConnected = false;
    private volatile boolean mLiveUsbConfigured = false;
    private volatile boolean mLiveUsbHost = false;
    @NonNull private volatile List<String> mLiveUsbFunctions = Collections.emptyList();
    private volatile boolean mLivePowerSeen = false;
    private volatile boolean mLiveUsbPowerPlugged = false;

    private final BroadcastReceiver mUsbStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String action = intent.getAction();
            if ("android.hardware.usb.action.USB_STATE".equals(action)) {
                mLiveUsbStateSeen = true;
                mLiveUsbConnected = intent.getBooleanExtra("connected", false);
                mLiveUsbConfigured = intent.getBooleanExtra("configured", false);
                mLiveUsbHost = intent.getBooleanExtra("host_connected", false);
                List<String> fns = new ArrayList<>();
                for (String fn : new String[]{"adb", "mtp", "ptp", "rndis", "midi", "ncm", "accessory", "mass_storage"}) {
                    if (intent.getBooleanExtra(fn, false)) fns.add(fn);
                }
                mLiveUsbFunctions = fns;
            } else if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                mLivePowerSeen = true;
                mLiveUsbPowerPlugged = (plugged & BatteryManager.BATTERY_PLUGGED_USB) != 0;
            } else if (Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
                mLivePowerSeen = true;
                mLiveUsbPowerPlugged = false;
                if (!mLiveUsbHost) {
                    mLiveUsbConnected = false;
                    mLiveUsbConfigured = false;
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice detached = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice.class);
                if (detached != null) {
                    stopSerialBridgesForDevice(detached.getDeviceName());
                }
            }
            notifyListeners();
        }
    };

    private StudioUsbOtgBridge(@NonNull Context context) {
        mContext = context.getApplicationContext();
        ensureReceiverRegistered();
    }

    @NonNull
    public static StudioUsbOtgBridge getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (StudioUsbOtgBridge.class) {
                if (sInstance == null) {
                    sInstance = new StudioUsbOtgBridge(context);
                }
            }
        }
        return sInstance;
    }

    private synchronized void ensureReceiverRegistered() {
        if (mReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            filter.addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED);
            filter.addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED);
            filter.addAction("android.hardware.usb.action.USB_STATE");
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
            filter.addAction(Intent.ACTION_BATTERY_CHANGED);
            filter.addAction(Intent.ACTION_MEDIA_MOUNTED);
            filter.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
            // System USB & Power broadcasts require RECEIVER_EXPORTED on Android 13+/14+.
            ContextCompat.registerReceiver(mContext, mUsbStateReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
            mReceiverRegistered = true;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed registering USB state receiver: " + t.getMessage());
        }
    }

    public void addListener(@NonNull StateListener listener) {
        mListeners.addIfAbsent(listener);
    }

    public void removeListener(@NonNull StateListener listener) {
        mListeners.remove(listener);
    }

    public void notifyListeners() {
        for (StateListener l : mListeners) {
            try { l.onUsbOrAdbStateChanged(); } catch (Throwable ignored) {}
        }
    }

    public boolean hasActiveOtgOrBridgeActivity() {
        if (!mSerialBridges.isEmpty()) return true;
        try {
            UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
            if (um != null) {
                Map<String, UsbDevice> devs = um.getDeviceList();
                if (devs != null && !devs.isEmpty()) return true;
                UsbAccessory[] acc = um.getAccessoryList();
                if (acc != null && acc.length > 0) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Adaptive Bidirectional Role Detection & Connected-Source Telemetry                           */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public static ConnectionRole classifyConnectionRole(int otgDeviceCount,
                                                        boolean hasOtgAdbInterface,
                                                        int accessoryCount,
                                                        boolean usbCableConnected,
                                                        boolean usbPowerPlugged,
                                                        @Nullable String typecDataRole) {
        if (otgDeviceCount > 0) {
            return hasOtgAdbInterface
                ? ConnectionRole.HOSTING_OTG_ADB
                : ConnectionRole.HOSTING_OTG_PERIPHERAL;
        }
        if (accessoryCount > 0) {
            return ConnectionRole.ACCESSORY_MODE;
        }
        boolean roleSaysDevice = typecDataRole != null
            && (typecDataRole.contains("[device]") || "device".equalsIgnoreCase(typecDataRole.trim()));
        if (usbCableConnected || usbPowerPlugged || roleSaysDevice) {
            return ConnectionRole.CONNECTED_TO_HOST_MACHINE;
        }
        return ConnectionRole.IDLE_STANDALONE;
    }

    @NonNull
    public ConnectionRole detectConnectionRole() {
        CollectionSummary s = getQuickSummary();
        return s.role;
    }

    /** Pure, unit-testable helper determining if a physical wired USB link is currently active. */
    public static boolean isWiredConnectionActive(int otgDeviceCount,
                                                  int accessoryCount,
                                                  boolean usbConnected,
                                                  boolean usbConfigured,
                                                  boolean usbPowerPlugged,
                                                  @Nullable String udcState,
                                                  @Nullable String typecDataRole) {
        if (otgDeviceCount > 0 || accessoryCount > 0) return true;
        if (usbConnected || usbConfigured || usbPowerPlugged) return true;
        if (udcState != null) {
            String st = udcState.trim().toLowerCase(Locale.ROOT);
            if ("configured".equals(st) || "attached".equals(st) || "addressed".equals(st)) {
                return true;
            }
        }
        if (typecDataRole != null) {
            String r = typecDataRole.trim().toLowerCase(Locale.ROOT);
            if (r.contains("[device]") || "device".equals(r) || r.contains("[host]") || "host".equals(r)) {
                return true;
            }
        }
        return false;
    }

    @NonNull
    public CollectionSummary getQuickSummary() {
        int devCount = 0;
        int accCount = 0;
        boolean hasOtgAdbPeer = false;
        boolean usbConnected = mLiveUsbStateSeen && mLiveUsbConnected;
        boolean usbConfigured = mLiveUsbStateSeen && mLiveUsbConfigured;
        boolean usbHost = mLiveUsbStateSeen && mLiveUsbHost;
        boolean usbPowerPlugged = mLivePowerSeen && mLiveUsbPowerPlugged;
        boolean usbAdb = false;
        List<String> functions = new ArrayList<>();
        if (mLiveUsbStateSeen && !mLiveUsbFunctions.isEmpty()) {
            functions.addAll(mLiveUsbFunctions);
        }
        String udcState = null;
        try {
            UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
            if (um != null) {
                Map<String, UsbDevice> map = um.getDeviceList();
                if (map != null) {
                    devCount = map.size();
                    for (UsbDevice d : map.values()) {
                        if (isUsbAdbDevice(d)) {
                            hasOtgAdbPeer = true;
                            break;
                        }
                    }
                }
                UsbAccessory[] acc = um.getAccessoryList();
                if (acc != null) accCount = acc.length;
            }
            Intent usb = mContext.registerReceiver(null, new IntentFilter("android.hardware.usb.action.USB_STATE"));
            if (usb != null) {
                usbConnected = usb.getBooleanExtra("connected", false);
                usbConfigured = usb.getBooleanExtra("configured", false);
                usbHost = usb.getBooleanExtra("host_connected", false);
                functions.clear();
                for (String fn : new String[]{"adb", "mtp", "ptp", "rndis", "midi", "ncm", "accessory", "mass_storage"}) {
                    if (usb.getBooleanExtra(fn, false)) functions.add(fn);
                }
            }
            String udcCtrl = getSystemProp("sys.usb.controller");
            if (!udcCtrl.isEmpty() && !"none".equalsIgnoreCase(udcCtrl)) {
                udcState = readFirstSysfsLine("/sys/class/udc/" + udcCtrl + "/state");
                if (udcState != null) {
                    String st = udcState.trim().toLowerCase(Locale.ROOT);
                    if ("configured".equals(st) || "attached".equals(st)) {
                        usbConfigured = true;
                    }
                }
            }
            Intent batt = mContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int plugged = batt.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                usbPowerPlugged = (plugged & BatteryManager.BATTERY_PLUGGED_USB) != 0;
            }
            // Only populate gadget functions from sys.usb.state when an actual wired link is present
            // (prevents false-positive "adb" badges when unplugged or using Wireless ADB).
            boolean wiredSignal = usbConnected || usbConfigured || usbPowerPlugged;
            if (wiredSignal && functions.isEmpty()) {
                String sysUsbState = getSystemProp("sys.usb.state");
                if (!sysUsbState.isEmpty() && !"none".equalsIgnoreCase(sysUsbState)) {
                    for (String tok : sysUsbState.split(",")) {
                        String f = tok.trim();
                        if (!f.isEmpty() && !functions.contains(f)) functions.add(f);
                    }
                }
            }
            int adbGlobal = Settings.Global.getInt(mContext.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
            usbAdb = hasOtgAdbPeer || (wiredSignal && adbGlobal == 1);
        } catch (Throwable ignored) {}

        String typecRole = readFirstSysfsLine(
            "/sys/class/typec/port0/data_role",
            "/sys/class/dual_role_usb/otg_default/data_role");
        boolean wiredActive = isWiredConnectionActive(
            devCount, accCount, usbConnected, usbConfigured, usbPowerPlugged, udcState, typecRole);
        ConnectionRole role = classifyConnectionRole(
            devCount, hasOtgAdbPeer, accCount, usbConnected || usbConfigured, usbPowerPlugged, typecRole);

        return new CollectionSummary(devCount, accCount, mSerialBridges.size(),
            wiredActive,
            usbHost || devCount > 0,
            usbAdb,
            hasOtgAdbPeer,
            role,
            functions);
    }

    public static final class CollectionSummary {
        public final int otgDeviceCount;
        public final int accessoryCount;
        public final int activeSerialBridges;
        public final boolean usbCableConnected;
        public final boolean otgHostActive;
        public final boolean wiredAdbActive;
        public final boolean hasOtgAdbPeer;
        @NonNull public final ConnectionRole role;
        @NonNull public final List<String> activeGadgetFunctions;

        CollectionSummary(int otgDeviceCount, int accessoryCount, int activeSerialBridges,
                          boolean usbCableConnected, boolean otgHostActive, boolean wiredAdbActive,
                          boolean hasOtgAdbPeer, @NonNull ConnectionRole role,
                          @NonNull List<String> activeGadgetFunctions) {
            this.otgDeviceCount = otgDeviceCount;
            this.accessoryCount = accessoryCount;
            this.activeSerialBridges = activeSerialBridges;
            this.usbCableConnected = usbCableConnected;
            this.otgHostActive = otgHostActive;
            this.wiredAdbActive = wiredAdbActive;
            this.hasOtgAdbPeer = hasOtgAdbPeer;
            this.role = role;
            this.activeGadgetFunctions = Collections.unmodifiableList(activeGadgetFunctions);
        }
    }

    public static boolean isUsbAdbDevice(@Nullable UsbDevice dev) {
        if (dev == null) return false;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface intf = dev.getInterface(i);
            if (intf.getInterfaceClass() == 0xFF
                && intf.getInterfaceSubclass() == 0x42
                && intf.getInterfaceProtocol() == 0x01) {
                return true;
            }
        }
        return false;
    }

    public static boolean isUsbMassStorageDevice(@Nullable UsbDevice dev) {
        if (dev == null) return false;
        if (dev.getDeviceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) return true;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            if (dev.getInterface(i).getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) {
                return true;
            }
        }
        return false;
    }

    /**
     * Fetches comprehensive telemetry about the connected source regardless of whether this device
     * is hosting an OTG peer/peripheral, plugged into a host computer, in AOA accessory mode, or idle.
     */
    @NonNull
    public String fetchConnectedSourceReport(boolean deepProbe) {
        StringBuilder sb = new StringBuilder();
        CollectionSummary s = getQuickSummary();
        sb.append("Role:      ").append(s.role.badge).append('\n');
        sb.append("Direction: ");
        switch (s.role) {
            case HOSTING_OTG_ADB:
                sb.append("OUTBOUND (This device -> Downstream Android ADB Target)\n");
                break;
            case HOSTING_OTG_PERIPHERAL:
                sb.append("OUTBOUND (This device -> Attached OTG USB Hardware)\n");
                break;
            case CONNECTED_TO_HOST_MACHINE:
                sb.append("INBOUND (Upstream Host Machine -> This Android Device)\n");
                break;
            case ACCESSORY_MODE:
                sb.append("BIDIRECTIONAL AOA (Accessory Host <-> This Device)\n");
                break;
            default:
                sb.append("LOCAL / STANDBY (Waiting for OTG or Host USB link)\n");
                break;
        }

        String dataRole = readFirstSysfsLine(
            "/sys/class/typec/port0/data_role",
            "/sys/class/dual_role_usb/otg_default/data_role");
        String powerRole = readFirstSysfsLine(
            "/sys/class/typec/port0/power_role",
            "/sys/class/dual_role_usb/otg_default/power_role");
        if (dataRole != null || powerRole != null) {
            sb.append("Type-C:    data=").append(dataRole != null ? dataRole : "n/a")
                .append("  power=").append(powerRole != null ? powerRole : "n/a").append('\n');
        }

        try {
            UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
            if (s.otgDeviceCount > 0 && um != null) {
                Map<String, UsbDevice> map = um.getDeviceList();
                if (map != null) {
                    for (UsbDevice dev : map.values()) {
                        sb.append("\n── Connected Downstream USB Source ──\n");
                        sb.append("Path:      ").append(dev.getDeviceName()).append('\n');
                        sb.append("VID:PID:   ").append(String.format(Locale.US, "%04x:%04x", dev.getVendorId(), dev.getProductId()))
                            .append(" (").append(lookupUsbVendorName(dev.getVendorId())).append(")\n");
                        String prod = safeDeviceProduct(dev);
                        String mfg = safeDeviceManufacturer(dev);
                        if (!prod.isEmpty() || !mfg.isEmpty()) {
                            sb.append("Identity:  ").append(mfg).append(mfg.isEmpty() ? "" : " ").append(prod).append('\n');
                        }
                        sb.append("Class:     ").append(decodeUsbClassName(dev.getDeviceClass()))
                            .append(" · ").append(dev.getInterfaceCount()).append(" interface(s)\n");
                        boolean perm = um.hasPermission(dev);
                        sb.append("USB Perm:  ").append(perm ? "GRANTED" : "NOT GRANTED (Tap Grant Permission)").append('\n');

                        if (perm) {
                            UsbDeviceConnection conn = um.openDevice(dev);
                            if (conn != null) {
                                try {
                                    byte[] raw = conn.getRawDescriptors();
                                    if (raw != null && raw.length >= 18) {
                                        int bcdUsb = ((raw[3] & 0xFF) << 8) | (raw[2] & 0xFF);
                                        sb.append("USB Spec:  USB ").append(String.format(Locale.US, "%x.%02x",
                                            (bcdUsb >> 8) & 0xFF, bcdUsb & 0xFF));
                                        int maxPowerMa = parseMaxPowerMilliamps(raw, bcdUsb);
                                        if (maxPowerMa > 0) sb.append(" · MaxPower ").append(maxPowerMa).append(" mA");
                                        sb.append('\n');
                                    }
                                } finally {
                                    conn.close();
                                }
                            }
                            if (deepProbe && isUsbMassStorageDevice(dev)) {
                                String scsiInfo = queryMassStorageSummary(um, dev);
                                if (scsiInfo != null) sb.append("Storage:   ").append(scsiInfo).append('\n');
                            }
                            if (deepProbe && isUsbAdbDevice(dev) && !isAdbBinaryInstalled()) {
                                CommandResult banner = probeNativeUsbAdbPeer(dev.getDeviceName());
                                sb.append("ADB Peer:  ").append(banner.output).append('\n');
                            }
                        }
                    }
                }
                if (deepProbe && s.hasOtgAdbPeer && isAdbBinaryInstalled()) {
                    CommandResult peerProps = runAdbCommand(Arrays.asList("-d", "shell",
                        "echo \"$(getprop ro.product.manufacturer) $(getprop ro.product.model) · Android $(getprop ro.build.version.release) (SDK $(getprop ro.build.version.sdk)) · Serial $(getprop ro.serialno)\""), 6);
                    if (peerProps.ok) {
                        sb.append("ADB Target: ").append(peerProps.output).append('\n');
                    }
                }
            } else if (s.accessoryCount > 0 && um != null) {
                UsbAccessory[] accs = um.getAccessoryList();
                if (accs != null) {
                    for (UsbAccessory acc : accs) {
                        sb.append("\n── Connected Upstream USB Accessory Host ──\n");
                        sb.append("Host:      ").append(acc.getManufacturer()).append(' ').append(acc.getModel()).append('\n');
                        sb.append("Desc:      ").append(acc.getDescription()).append(" (v").append(acc.getVersion()).append(")\n");
                        if (acc.getUri() != null) sb.append("URI:       ").append(acc.getUri()).append('\n');
                    }
                }
            } else {
                // Connected to Host Machine OR Standalone: inspect upstream gadget, adbd, USB power & local host-facing identity
                sb.append("\n── Upstream Host Link & Local Receiver Telemetry ──\n");
                String usbController = getSystemProp("sys.usb.controller");
                String usbState = getSystemProp("sys.usb.state");
                String usbConfig = getSystemProp("sys.usb.config");
                String adbdSvc = getSystemProp("init.svc.adbd");
                int adbEnabled = 0;
                try {
                    adbEnabled = Settings.Global.getInt(mContext.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
                } catch (Throwable ignored) {}

                sb.append("USB Gadget: ").append(!usbState.isEmpty() ? usbState
                    : (!s.activeGadgetFunctions.isEmpty() ? android.text.TextUtils.join(",", s.activeGadgetFunctions) : "none")).append('\n');
                if (!usbController.isEmpty()) {
                    sb.append("UDC Ctrl:   ").append(usbController).append('\n');
                }
                if (!usbConfig.isEmpty() && !usbConfig.equals(usbState)) {
                    sb.append("USB Config: ").append(usbConfig).append('\n');
                }
                sb.append("USB Debug:  ").append(adbEnabled == 1 ? "ENABLED" : "DISABLED")
                    .append(" · adbd=").append(!adbdSvc.isEmpty() ? adbdSvc : (adbEnabled == 1 ? "active" : "idle")).append('\n');

                Intent batt = mContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (batt != null) {
                    int mv = batt.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
                    int plugged = batt.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                    String pSrc = (plugged & BatteryManager.BATTERY_PLUGGED_USB) != 0 ? "USB Host Bus Power"
                        : ((plugged & BatteryManager.BATTERY_PLUGGED_AC) != 0 ? "AC Charger" : "Battery");
                    sb.append("VBUS Power: ").append(pSrc);
                    if (mv > 0) sb.append(" (").append(String.format(Locale.US, "%.2f V", mv / 1000f)).append(')');
                    sb.append('\n');
                }

                sb.append("This Node:  ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append(" · Android ").append(Build.VERSION.RELEASE)
                    .append(" (SDK ").append(Build.VERSION.SDK_INT).append(", ").append(Build.SUPPORTED_ABIS[0]).append(")\n");
            }
        } catch (Throwable t) {
            sb.append("Telemetry warning: ").append(t.getMessage()).append('\n');
        }
        return sb.toString().trim();
    }

    private static int parseMaxPowerMilliamps(@NonNull byte[] rawDesc, int bcdUsb) {
        int i = 0;
        while (i + 8 < rawDesc.length) {
            int len = rawDesc[i] & 0xFF;
            int type = rawDesc[i + 1] & 0xFF;
            if (len < 2) break;
            if (type == 0x02 && i + 8 < rawDesc.length) { // Configuration descriptor
                int rawUnits = rawDesc[i + 8] & 0xFF;
                return (bcdUsb >= 0x0300) ? (rawUnits * 8) : (rawUnits * 2);
            }
            i += len;
        }
        return 0;
    }

    @NonNull
    private static String safeDeviceProduct(@NonNull UsbDevice d) {
        try {
            String p = d.getProductName();
            return p != null ? p.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    @NonNull
    private static String safeDeviceManufacturer(@NonNull UsbDevice d) {
        try {
            String m = d.getManufacturerName();
            return m != null ? m.trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    @NonNull
    private static String getSystemProp(@NonNull String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object v = get.invoke(null, key, "");
            return v != null ? String.valueOf(v).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Native Zero-Dependency USB ADB Wire Handshake (CNXN Probe over Bulk Endpoints)               */
    /* -------------------------------------------------------------------------------------------- */

    /**
     * Builds a 24-byte wired ADB transport packet header + payload (little-endian).
     */
    @NonNull
    public static byte[] buildAdbCnxnPacket(@NonNull String banner) {
        byte[] payload = (banner.endsWith("\0") ? banner : (banner + "\0")).getBytes(StandardCharsets.UTF_8);
        int sum = 0;
        for (byte b : payload) sum += (b & 0xFF);

        ByteBuffer buf = ByteBuffer.allocate(24 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(ADB_CMD_CNXN);
        buf.putInt(ADB_VERSION);
        buf.putInt(ADB_MAXDATA);
        buf.putInt(payload.length);
        buf.putInt(sum);
        buf.putInt(~ADB_CMD_CNXN);
        buf.put(payload);
        return buf.array();
    }

    /**
     * Parses a 24-byte ADB transport header, returning a human-readable command summary.
     */
    @NonNull
    public static String parseAdbPacketSummary(@NonNull byte[] header, @Nullable byte[] payload) {
        if (header.length < 24) return "Short ADB packet (" + header.length + " bytes)";
        ByteBuffer bb = ByteBuffer.wrap(header, 0, 24).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = bb.getInt();
        int arg0 = bb.getInt();
        int arg1 = bb.getInt();
        int dataLen = bb.getInt();
        String tag = new String(new byte[]{
            (byte) (cmd & 0xFF),
            (byte) ((cmd >> 8) & 0xFF),
            (byte) ((cmd >> 16) & 0xFF),
            (byte) ((cmd >> 24) & 0xFF)
        }, StandardCharsets.US_ASCII);
        if (cmd == ADB_CMD_CNXN && payload != null && payload.length > 0) {
            String banner = new String(payload, 0, Math.min(payload.length, Math.max(0, dataLen)), StandardCharsets.UTF_8)
                .replace("\0", "").trim();
            return "CNXN (" + banner + ")";
        }
        if (cmd == ADB_CMD_AUTH) {
            return "AUTH required on target phone (arg0=" + arg0 + " · accept RSA debugging prompt)";
        }
        return tag + " (arg0=0x" + Integer.toHexString(arg0) + ", arg1=0x" + Integer.toHexString(arg1) + ", len=" + dataLen + ")";
    }

    @NonNull
    public CommandResult probeNativeUsbAdbPeer(@Nullable String deviceQuery) {
        UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (um == null) return new CommandResult(false, 1, "UsbManager unavailable");
        UsbDevice dev = findDevice(deviceQuery);
        if (dev == null) return new CommandResult(false, 1, "No downstream USB OTG device attached");
        if (!isUsbAdbDevice(dev)) {
            return new CommandResult(false, 1, "Attached USB device does not expose an ADB interface (0xFF/0x42/0x01)");
        }
        if (!um.hasPermission(dev) && !requestPermissionBlocking(dev, 30)) {
            return new CommandResult(false, 1, "USB permission denied for " + dev.getDeviceName());
        }

        UsbInterface adbIntf = null;
        UsbEndpoint epIn = null;
        UsbEndpoint epOut = null;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface intf = dev.getInterface(i);
            if (intf.getInterfaceClass() == 0xFF && intf.getInterfaceSubclass() == 0x42 && intf.getInterfaceProtocol() == 0x01) {
                adbIntf = intf;
                for (int e = 0; e < intf.getEndpointCount(); e++) {
                    UsbEndpoint ep = intf.getEndpoint(e);
                    if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.getDirection() == UsbConstants.USB_DIR_IN) epIn = ep;
                        else epOut = ep;
                    }
                }
                break;
            }
        }
        if (adbIntf == null || epIn == null || epOut == null) {
            return new CommandResult(false, 1, "Incomplete ADB bulk endpoints on " + dev.getDeviceName());
        }

        UsbDeviceConnection conn = um.openDevice(dev);
        if (conn == null) return new CommandResult(false, 1, "Failed opening USB connection to " + dev.getDeviceName());
        try {
            if (!conn.claimInterface(adbIntf, true)) {
                return new CommandResult(false, 1, "ADB interface busy (claimed by local adb server)");
            }
            byte[] cnxn = buildAdbCnxnPacket("host::features=shell_v2,cmd,stat_v2");
            int sentHdr = conn.bulkTransfer(epOut, cnxn, 24, 1500);
            int sentBody = conn.bulkTransfer(epOut, Arrays.copyOfRange(cnxn, 24, cnxn.length), cnxn.length - 24, 1500);
            if (sentHdr < 0 || sentBody < 0) {
                return new CommandResult(false, 1, "USB ADB CNXN write failed");
            }
            byte[] rxHdr = new byte[24];
            int nHdr = conn.bulkTransfer(epIn, rxHdr, 24, 2000);
            if (nHdr < 24) {
                return new CommandResult(false, 1, "No ADB response header from target (check target USB Debugging)");
            }
            int payloadLen = ByteBuffer.wrap(rxHdr, 12, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
            byte[] rxPayload = null;
            if (payloadLen > 0 && payloadLen <= 65536) {
                rxPayload = new byte[payloadLen];
                conn.bulkTransfer(epIn, rxPayload, payloadLen, 1500);
            }
            return new CommandResult(true, 0, parseAdbPacketSummary(rxHdr, rxPayload));
        } finally {
            try { conn.releaseInterface(adbIntf); } catch (Throwable ignored) {}
            conn.close();
        }
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Port Status, Device & Endpoint JSON Builders                                                 */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public JSONObject getPortStatusJson() {
        JSONObject out = new JSONObject();
        try {
            CollectionSummary s = getQuickSummary();
            out.put("connection_role", s.role.name());
            out.put("connection_badge", s.role.badge);
            out.put("connection_summary", s.role.summary);
            out.put("usb_connected", s.usbCableConnected);
            out.put("otg_host_active", s.otgHostActive);
            out.put("wired_adb_active", s.wiredAdbActive);
            out.put("has_otg_adb_peer", s.hasOtgAdbPeer);
            out.put("otg_device_count", s.otgDeviceCount);
            out.put("accessory_count", s.accessoryCount);
            out.put("active_serial_bridges", s.activeSerialBridges);
            out.put("usb_host_feature", mContext.getPackageManager().hasSystemFeature("android.hardware.usb.host"));
            out.put("gadget_functions", new JSONArray(s.activeGadgetFunctions));
            out.put("usb_gadget_state", getSystemProp("sys.usb.state"));
            out.put("usb_controller", getSystemProp("sys.usb.controller"));
            out.put("adbd_service", getSystemProp("init.svc.adbd"));

            Intent batt = mContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int plugged = batt.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                out.put("usb_power_plugged", (plugged & BatteryManager.BATTERY_PLUGGED_USB) != 0);
            }
            String typecRole = readFirstSysfsLine(
                "/sys/class/typec/port0/data_role",
                "/sys/class/dual_role_usb/otg_default/data_role");
            if (typecRole != null) out.put("typec_data_role", typecRole);

            out.put("local_identity", new JSONObject()
                .put("manufacturer", Build.MANUFACTURER)
                .put("model", Build.MODEL)
                .put("android_release", Build.VERSION.RELEASE)
                .put("sdk_int", Build.VERSION.SDK_INT));

            out.put("devices", listDevicesJson(true));
            out.put("accessories", listAccessoriesJson());
            out.put("removable_storage", listRemovableStorageJson());

            JSONArray bridges = new JSONArray();
            for (SerialBridgeSession b : mSerialBridges.values()) {
                bridges.put(new JSONObject()
                    .put("port", b.tcpPort)
                    .put("endpoint", "127.0.0.1:" + b.tcpPort)
                    .put("baud", b.baudRate)
                    .put("device", b.deviceName)
                    .put("driver", b.driverProfile)
                    .put("running", b.isRunning()));
            }
            out.put("serial_bridges", bridges);
        } catch (Throwable ignored) {}
        return out;
    }

    @NonNull
    public JSONArray listDevicesJson(boolean verbose) {
        JSONArray arr = new JSONArray();
        try {
            UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
            if (um == null) return arr;
            Map<String, UsbDevice> map = um.getDeviceList();
            if (map == null) return arr;
            for (UsbDevice dev : map.values()) {
                if (!verbose) {
                    arr.put(dev.getDeviceName());
                } else {
                    arr.put(deviceToJson(um, dev));
                }
            }
        } catch (Throwable ignored) {}
        return arr;
    }

    @NonNull
    public JSONArray listAccessoriesJson() {
        JSONArray arr = new JSONArray();
        try {
            UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
            if (um == null) return arr;
            UsbAccessory[] list = um.getAccessoryList();
            if (list == null) return arr;
            for (UsbAccessory acc : list) {
                JSONObject o = new JSONObject();
                o.put("manufacturer", acc.getManufacturer());
                o.put("model", acc.getModel());
                o.put("description", acc.getDescription());
                o.put("version", acc.getVersion());
                o.put("uri", acc.getUri());
                o.put("has_permission", um.hasPermission(acc));
                arr.put(o);
            }
        } catch (Throwable ignored) {}
        return arr;
    }

    @NonNull
    public static JSONObject deviceToJson(@Nullable UsbManager um, @NonNull UsbDevice dev) {
        JSONObject o = new JSONObject();
        try {
            int vid = dev.getVendorId();
            int pid = dev.getProductId();
            boolean hasPerm = um != null && um.hasPermission(dev);
            o.put("device_name", dev.getDeviceName());
            o.put("device_id", dev.getDeviceId());
            o.put("vendor_id", vid);
            o.put("product_id", pid);
            o.put("vid_pid_hex", String.format(Locale.US, "%04x:%04x", vid, pid));
            o.put("vendor_label", lookupUsbVendorName(vid));
            o.put("device_class", dev.getDeviceClass());
            o.put("device_class_name", decodeUsbClassName(dev.getDeviceClass()));
            o.put("device_subclass", dev.getDeviceSubclass());
            o.put("device_protocol", dev.getDeviceProtocol());
            o.put("has_permission", hasPerm);
            try { o.put("manufacturer_name", dev.getManufacturerName()); } catch (Throwable ignored) {}
            try { o.put("product_name", dev.getProductName()); } catch (Throwable ignored) {}
            try { o.put("version", dev.getVersion()); } catch (Throwable ignored) {}
            if (hasPerm) {
                try { o.put("serial_number", dev.getSerialNumber()); } catch (Throwable ignored) {}
            }

            boolean isAdbPeer = false;
            boolean isMassStorage = false;
            JSONArray ifaces = new JSONArray();
            for (int i = 0; i < dev.getInterfaceCount(); i++) {
                UsbInterface intf = dev.getInterface(i);
                if (intf.getInterfaceClass() == 0xFF
                    && intf.getInterfaceSubclass() == 0x42
                    && intf.getInterfaceProtocol() == 0x01) {
                    isAdbPeer = true;
                }
                if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) {
                    isMassStorage = true;
                }
                JSONObject io = new JSONObject();
                io.put("id", intf.getId());
                io.put("alternate_setting", intf.getAlternateSetting());
                io.put("name", intf.getName());
                io.put("class", intf.getInterfaceClass());
                io.put("class_name", decodeUsbClassName(intf.getInterfaceClass()));
                io.put("subclass", intf.getInterfaceSubclass());
                io.put("protocol", intf.getInterfaceProtocol());

                JSONArray eps = new JSONArray();
                for (int e = 0; e < intf.getEndpointCount(); e++) {
                    UsbEndpoint ep = intf.getEndpoint(e);
                    JSONObject eo = new JSONObject();
                    eo.put("address", String.format(Locale.US, "0x%02x", ep.getAddress()));
                    eo.put("number", ep.getEndpointNumber());
                    eo.put("direction", ep.getDirection() == UsbConstants.USB_DIR_IN ? "IN" : "OUT");
                    eo.put("type", decodeEndpointType(ep.getType()));
                    eo.put("max_packet_size", ep.getMaxPacketSize());
                    eo.put("interval", ep.getInterval());
                    eps.put(eo);
                }
                io.put("endpoints", eps);
                ifaces.put(io);
            }
            o.put("configuration_count", dev.getConfigurationCount());
            o.put("interface_count", dev.getInterfaceCount());
            o.put("interfaces", ifaces);
            o.put("is_otg_adb_peer", isAdbPeer);
            o.put("is_mass_storage", isMassStorage);
            o.put("detected_serial_driver", detectSerialDriverProfile(vid, pid, dev));
        } catch (Throwable ignored) {}
        return o;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Removable SD Card & USB OTG Storage Discovery + Safe Formatting                              */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public List<RemovableStorageItem> listRemovableStorageItems() {
        List<RemovableStorageItem> items = new ArrayList<>();
        try {
            StorageManager sm = (StorageManager) mContext.getSystemService(Context.STORAGE_SERVICE);
            if (sm != null) {
                for (StorageVolume vol : sm.getStorageVolumes()) {
                    // STRICT SAFETY GUARD: NEVER list primary or non-removable internal storage!
                    if (vol.isPrimary() || !vol.isRemovable()) continue;

                    String desc = vol.getDescription(mContext);
                    if (desc == null || desc.trim().isEmpty()) desc = "Removable Storage";
                    String lower = desc.toLowerCase(Locale.ROOT);
                    String kind = (lower.contains("usb") || lower.contains("otg") || lower.contains("flash"))
                        ? "USB_OTG" : "SD_CARD";

                    String volId = invokeStringGetter(vol, "getId");
                    if (volId != null && (volId.startsWith("emulated") || volId.startsWith("private"))) {
                        continue;
                    }
                    String mountPath = null;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        File dir = vol.getDirectory();
                        if (dir != null) mountPath = dir.getAbsolutePath();
                    } else {
                        mountPath = invokeStringGetter(vol, "getPath");
                    }
                    if (mountPath != null && mountPath.contains("/emulated")) continue;

                    long total = 0L;
                    long free = 0L;
                    if (mountPath != null) {
                        File f = new File(mountPath);
                        if (f.exists()) {
                            try {
                                StatFs sf = new StatFs(mountPath);
                                total = sf.getTotalBytes();
                                free = sf.getAvailableBytes();
                            } catch (Throwable ignored) {}
                        }
                    }
                    String id = volId != null ? volId : (vol.getUuid() != null ? vol.getUuid() : desc);
                    items.add(new RemovableStorageItem(
                        id, desc, kind, vol.getState(), mountPath, volId, null, total, free, false));
                }
            }

            // Also inspect directly attached USB OTG Mass Storage hardware (works even if unmounted/raw!)
            UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
            if (um != null) {
                Map<String, UsbDevice> devs = um.getDeviceList();
                if (devs != null) {
                    for (UsbDevice dev : devs.values()) {
                        if (!isUsbMassStorageDevice(dev)) continue;
                        String label = (safeDeviceManufacturer(dev) + " " + safeDeviceProduct(dev)).trim();
                        if (label.isEmpty()) {
                            label = lookupUsbVendorName(dev.getVendorId()) + " USB Drive ("
                                + String.format(Locale.US, "%04x:%04x", dev.getVendorId(), dev.getProductId()) + ")";
                        }
                        long totalBytes = 0L;
                        boolean perm = um.hasPermission(dev);
                        if (perm) {
                            long[] cap = queryMassStorageCapacity(um, dev);
                            if (cap != null) totalBytes = cap[0] * cap[1];
                        }
                        items.add(new RemovableStorageItem(
                            dev.getDeviceName(),
                            label,
                            "USB_OTG",
                            perm ? "usb-host-ready" : "usb-permission-needed",
                            null,
                            null,
                            dev.getDeviceName(),
                            totalBytes,
                            0L,
                            true));
                    }
                }
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Removable storage scan error: " + t.getMessage());
        }
        return items;
    }

    @NonNull
    public JSONArray listRemovableStorageJson() {
        JSONArray arr = new JSONArray();
        for (RemovableStorageItem it : listRemovableStorageItems()) {
            try {
                arr.put(new JSONObject()
                    .put("id", it.id)
                    .put("title", it.title)
                    .put("kind", it.kind)
                    .put("state", it.state)
                    .put("mount_path", it.mountPath != null ? it.mountPath : "")
                    .put("volume_id", it.volumeId != null ? it.volumeId : "")
                    .put("usb_device", it.usbDeviceName != null ? it.usbDeviceName : "")
                    .put("total_bytes", it.totalBytes)
                    .put("free_bytes", it.freeBytes)
                    .put("direct_usb_format", it.canDirectUsbFormat));
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    @Nullable
    private static String invokeStringGetter(@NonNull Object target, @NonNull String method) {
        try {
            Method m = target.getClass().getMethod(method);
            Object v = m.invoke(target);
            return v != null ? String.valueOf(v) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Formats a removable SD card or attached USB OTG Mass Storage drive.
     * Refuses any target that is not explicitly a removable public volume or attached USB Mass Storage device.
     */
    @NonNull
    public CommandResult formatRemovableStorage(@NonNull String targetIdOrUsbPath,
                                                @NonNull String filesystem,
                                                @Nullable String volumeLabel) {
        String cleanFs = filesystem.trim().toUpperCase(Locale.ROOT);
        if (!"FAT32".equals(cleanFs) && !"EXFAT".equals(cleanFs)) {
            cleanFs = "FAT32";
        }
        String cleanLabel = sanitizeVolumeLabel(volumeLabel != null ? volumeLabel : "STUDIO_USB");

        // Block any attempt to pass internal paths
        String lowerTarget = targetIdOrUsbPath.trim().toLowerCase(Locale.ROOT);
        if (lowerTarget.isEmpty() || lowerTarget.contains("emulated") || lowerTarget.contains("private")
            || lowerTarget.startsWith("/data") || lowerTarget.startsWith("/system")) {
            return new CommandResult(false, 1, "Refused: Only removable SD cards and OTG USB drives may be formatted.");
        }

        List<RemovableStorageItem> removable = listRemovableStorageItems();
        RemovableStorageItem matched = null;
        for (RemovableStorageItem item : removable) {
            if (targetIdOrUsbPath.equalsIgnoreCase(item.id)
                || (item.usbDeviceName != null && targetIdOrUsbPath.equalsIgnoreCase(item.usbDeviceName))
                || (item.volumeId != null && targetIdOrUsbPath.equalsIgnoreCase(item.volumeId))) {
                matched = item;
                break;
            }
        }
        if (matched == null) {
            return new CommandResult(false, 1, "Removable volume/USB drive not found: " + targetIdOrUsbPath);
        }

        // Strategy 1: Direct USB Mass Storage BOT SCSI formatter (works zero-root for OTG USB drives!)
        if (matched.usbDeviceName != null) {
            return formatUsbMassStorageDirect(matched.usbDeviceName, cleanFs, cleanLabel);
        }

        // Strategy 2: Android StorageManager `sm format <public:X,Y>` via Shizuku or ADB loopback
        if (matched.volumeId != null && matched.volumeId.matches("^public:[0-9]+,[0-9]+$")) {
            String volId = matched.volumeId;
            if (StudioSystemBridge.isShizukuAvailable()) {
                StudioSystemBridge.runShellCommandsViaShizuku(new String[]{
                    "sm unmount " + volId,
                    "sm format " + volId,
                    "sm mount " + volId
                });
                notifyListeners();
                return new CommandResult(true, 0,
                    "Formatted removable volume " + matched.title + " (" + volId + ") via Shizuku StorageManager.");
            }
            if (isAdbBinaryInstalled()) {
                CommandResult r = runAdbCommand(Arrays.asList("shell",
                    "sm unmount " + volId + " && sm format " + volId + " && sm mount " + volId), 45);
                if (r.ok) {
                    notifyListeners();
                    return new CommandResult(true, 0,
                        "Formatted removable volume " + matched.title + " (" + volId + ").\n" + r.output);
                }
            }
        }

        return new CommandResult(false, 2,
            "Formatting mounted SD card '" + matched.title + "' requires Shizuku / Admin ADB authority or Android System Storage Settings.\n"
                + "Tip: Tap 'System Storage Settings' to format the SD card via Android OS, or plug USB drives in via OTG for direct zero-root formatting.");
    }

    @NonNull
    public static String sanitizeVolumeLabel(@NonNull String raw) {
        StringBuilder sb = new StringBuilder(11);
        String up = raw.trim().toUpperCase(Locale.ROOT);
        for (int i = 0; i < up.length() && sb.length() < 11; i++) {
            char c = up.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else if (c == ' ') {
                sb.append('_');
            }
        }
        return sb.length() == 0 ? "STUDIO_USB" : sb.toString();
    }

    /** Builds a standard 512-byte Master Boot Record with a single primary LBA partition. */
    @NonNull
    public static byte[] buildMbrSector(long partitionStartLba, long partitionSectors, byte partitionType) {
        byte[] mbr = new byte[512];
        int pOff = 446;
        mbr[pOff] = (byte) 0x00; // non-bootable data partition
        mbr[pOff + 1] = (byte) 0x20;
        mbr[pOff + 2] = (byte) 0x21;
        mbr[pOff + 3] = (byte) 0x00;
        mbr[pOff + 4] = partitionType; // 0x0C = FAT32 LBA, 0x07 = exFAT
        mbr[pOff + 5] = (byte) 0xFE;
        mbr[pOff + 6] = (byte) 0xFF;
        mbr[pOff + 7] = (byte) 0xFF;
        ByteBuffer le = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN);
        le.putInt(pOff + 8, (int) Math.min(0xFFFFFFFFL, partitionStartLba));
        le.putInt(pOff + 12, (int) Math.min(0xFFFFFFFFL, partitionSectors));
        mbr[510] = (byte) 0x55;
        mbr[511] = (byte) 0xAA;
        return mbr;
    }

    /** Builds a standards-compliant 512-byte FAT32 Volume Boot Record (BPB). */
    @NonNull
    public static byte[] buildFat32BootSector(long partitionSectors,
                                              int bytesPerSector,
                                              int sectorsPerCluster,
                                              int reservedSectors,
                                              int sectorsPerFat,
                                              long hiddenSectors,
                                              @NonNull String label) {
        byte[] bs = new byte[bytesPerSector];
        bs[0] = (byte) 0xEB;
        bs[1] = (byte) 0x58;
        bs[2] = (byte) 0x90;
        byte[] oem = "MSWIN4.1".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(oem, 0, bs, 3, 8);

        ByteBuffer le = ByteBuffer.wrap(bs).order(ByteOrder.LITTLE_ENDIAN);
        le.putShort(11, (short) bytesPerSector);
        bs[13] = (byte) sectorsPerCluster;
        le.putShort(14, (short) reservedSectors);
        bs[16] = 2; // 2 FAT copies
        le.putShort(17, (short) 0); // RootEntCnt = 0 on FAT32
        le.putShort(19, (short) 0);
        bs[21] = (byte) 0xF8; // Fixed/removable block media descriptor
        le.putShort(22, (short) 0);
        le.putShort(24, (short) 63);
        le.putShort(26, (short) 255);
        le.putInt(28, (int) hiddenSectors);
        le.putInt(32, (int) Math.min(0xFFFFFFFFL, partitionSectors));

        // FAT32 Extended BPB
        le.putInt(36, sectorsPerFat);
        le.putShort(40, (short) 0);
        le.putShort(42, (short) 0);
        le.putInt(44, 2); // Root directory cluster = 2
        le.putShort(48, (short) 1); // FSInfo sector = 1
        le.putShort(50, (short) 6); // Backup boot sector = 6
        bs[64] = (byte) 0x80;
        bs[66] = (byte) 0x29; // Extended boot signature
        le.putInt(67, (int) (System.currentTimeMillis() & 0x7FFFFFFFL));

        byte[] paddedLabel = new byte[11];
        Arrays.fill(paddedLabel, (byte) ' ');
        byte[] lblBytes = sanitizeVolumeLabel(label).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(lblBytes, 0, paddedLabel, 0, Math.min(11, lblBytes.length));
        System.arraycopy(paddedLabel, 0, bs, 71, 11);

        byte[] fsType = "FAT32   ".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(fsType, 0, bs, 82, 8);

        bs[510] = (byte) 0x55;
        bs[511] = (byte) 0xAA;
        return bs;
    }

    @NonNull
    private CommandResult formatUsbMassStorageDirect(@NonNull String usbDeviceName,
                                                     @NonNull String fsType,
                                                     @NonNull String label) {
        UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (um == null) return new CommandResult(false, 1, "UsbManager unavailable");
        UsbDevice dev = findDevice(usbDeviceName);
        if (dev == null) return new CommandResult(false, 1, "USB OTG Mass Storage device is no longer attached");
        if (!um.hasPermission(dev) && !requestPermissionBlocking(dev, 30)) {
            return new CommandResult(false, 1, "USB permission denied for " + dev.getDeviceName());
        }

        UsbInterface msIntf = null;
        UsbEndpoint epIn = null;
        UsbEndpoint epOut = null;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface intf = dev.getInterface(i);
            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE
                && (intf.getInterfaceSubclass() == 0x06 || intf.getInterfaceSubclass() == 0x00)
                && intf.getInterfaceProtocol() == 0x50) {
                msIntf = intf;
                for (int e = 0; e < intf.getEndpointCount(); e++) {
                    UsbEndpoint ep = intf.getEndpoint(e);
                    if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.getDirection() == UsbConstants.USB_DIR_IN) epIn = ep;
                        else epOut = ep;
                    }
                }
                if (epIn != null && epOut != null) break;
            }
        }
        if (msIntf == null || epIn == null || epOut == null) {
            return new CommandResult(false, 1, "USB device does not support Bulk-Only Mass Storage (0x08/0x06/0x50)");
        }

        UsbDeviceConnection conn = um.openDevice(dev);
        if (conn == null) return new CommandResult(false, 1, "Failed opening USB Mass Storage connection");
        try {
            if (!conn.claimInterface(msIntf, true)) {
                return new CommandResult(false, 1, "Failed claiming USB Mass Storage interface");
            }
            // Wake unit via TEST UNIT READY / REQUEST SENSE if needed
            scsiCommand(conn, epOut, epIn, new byte[]{0x00, 0, 0, 0, 0, 0}, null, 0, true);
            scsiCommand(conn, epOut, epIn, new byte[]{0x03, 0, 0, 0, 18, 0}, new byte[18], 18, true);

            byte[] capBuf = new byte[8];
            if (!scsiCommand(conn, epOut, epIn, new byte[]{0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0}, capBuf, 8, true)) {
                return new CommandResult(false, 1, "SCSI READ CAPACITY(10) failed — check media ready state");
            }
            ByteBuffer capBb = ByteBuffer.wrap(capBuf).order(ByteOrder.BIG_ENDIAN);
            long lastLba = capBb.getInt() & 0xFFFFFFFFL;
            int blockSize = capBb.getInt();
            if (blockSize != 512 || lastLba < 8192) {
                return new CommandResult(false, 1,
                    "Unsupported USB block geometry (blockSize=" + blockSize + ", blocks=" + (lastLba + 1) + ")");
            }

            long totalSectors = lastLba + 1L;
            long startLba = 2048L;
            long partSectors = totalSectors - startLba;
            int spc = partSectors > 67_108_864L ? 64 : (partSectors > 16_777_216L ? 32 : (partSectors > 1_048_576L ? 16 : 8));
            int reserved = 32;
            long clusters = Math.max(65526L, (partSectors - reserved) / spc);
            int spf = (int) Math.max(128L, ((clusters + 2L) * 4L + 511L) / 512L);

            // 1. Write MBR at LBA 0 (0x0C = FAT32 LBA; note we write clean FAT32 LBA geometry for universal Android+PC mountability)
            byte[] mbr = buildMbrSector(startLba, partSectors, (byte) 0x0C);
            if (!scsiWriteBlocks(conn, epOut, epIn, 0L, mbr, 1)) {
                return new CommandResult(false, 1, "Failed writing MBR sector (device may be write-protected)");
            }

            // 2. Write FAT32 Boot Sector + FSInfo + Backup Boot Sector
            byte[] vbr = buildFat32BootSector(partSectors, 512, spc, reserved, spf, startLba, label);
            byte[] fsInfo = new byte[512];
            ByteBuffer fsLe = ByteBuffer.wrap(fsInfo).order(ByteOrder.LITTLE_ENDIAN);
            fsLe.putInt(0, 0x41615252);
            fsLe.putInt(484, 0x61417272);
            fsLe.putInt(488, (int) (clusters - 1));
            fsLe.putInt(492, 3);
            fsInfo[510] = (byte) 0x55;
            fsInfo[511] = (byte) 0xAA;

            if (!scsiWriteBlocks(conn, epOut, epIn, startLba, vbr, 1)
                || !scsiWriteBlocks(conn, epOut, epIn, startLba + 1, fsInfo, 1)
                || !scsiWriteBlocks(conn, epOut, epIn, startLba + 6, vbr, 1)) {
                return new CommandResult(false, 1, "Failed writing FAT32 volume boot sectors");
            }

            // 3. Initialize FAT #1 and FAT #2 first sector + zero remaining FAT table sectors in chunks
            byte[] fatFirst = new byte[512];
            ByteBuffer fatLe = ByteBuffer.wrap(fatFirst).order(ByteOrder.LITTLE_ENDIAN);
            fatLe.putInt(0, 0x0FFFFFF8);
            fatLe.putInt(4, 0x0FFFFFFF);
            fatLe.putInt(8, 0x0FFFFFFF); // Root dir cluster 2 EOF

            long fat1Lba = startLba + reserved;
            long fat2Lba = fat1Lba + spf;
            if (!scsiWriteBlocks(conn, epOut, epIn, fat1Lba, fatFirst, 1)
                || !scsiWriteBlocks(conn, epOut, epIn, fat2Lba, fatFirst, 1)) {
                return new CommandResult(false, 1, "Failed initializing FAT allocation tables");
            }

            int zeroChunkBlocks = 64; // 32 KB per USB bulk write
            byte[] zeroBuf = new byte[zeroChunkBlocks * 512];
            int clearBlocks = Math.min(spf - 1, 2048); // Clear initial FAT window rapidly
            for (int off = 1; off <= clearBlocks; off += zeroChunkBlocks) {
                int cnt = Math.min(zeroChunkBlocks, (clearBlocks - off) + 1);
                byte[] slice = cnt == zeroChunkBlocks ? zeroBuf : new byte[cnt * 512];
                scsiWriteBlocks(conn, epOut, epIn, fat1Lba + off, slice, cnt);
                scsiWriteBlocks(conn, epOut, epIn, fat2Lba + off, slice, cnt);
            }

            // 4. Write clean Root Directory cluster (Cluster 2) with Volume Label entry
            long dataLba = fat2Lba + spf;
            byte[] rootCluster = new byte[spc * 512];
            byte[] lblEntry = sanitizeVolumeLabel(label).getBytes(StandardCharsets.US_ASCII);
            Arrays.fill(rootCluster, 0, 11, (byte) ' ');
            System.arraycopy(lblEntry, 0, rootCluster, 0, Math.min(11, lblEntry.length));
            rootCluster[11] = 0x08; // ATTR_VOLUME_ID
            if (!scsiWriteBlocks(conn, epOut, epIn, dataLba, rootCluster, spc)) {
                return new CommandResult(false, 1, "Failed writing root directory cluster");
            }

            // 5. Flush cache (SYNCHRONIZE CACHE 10)
            scsiCommand(conn, epOut, epIn, new byte[]{0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0}, null, 0, true);
            notifyListeners();
            long sizeMb = (totalSectors * 512L) / (1024L * 1024L);
            return new CommandResult(true, 0,
                "Formatted USB OTG drive (" + sizeMb + " MB) as clean MBR/FAT32 with label '" + label + "'.");
        } finally {
            try { conn.releaseInterface(msIntf); } catch (Throwable ignored) {}
            conn.close();
        }
    }

    @Nullable
    private String queryMassStorageSummary(@NonNull UsbManager um, @NonNull UsbDevice dev) {
        long[] cap = queryMassStorageCapacity(um, dev);
        if (cap == null) return null;
        long bytes = cap[0] * cap[1];
        return String.format(Locale.US, "%.2f GB (%d blocks × %d B)",
            bytes / (1024.0 * 1024.0 * 1024.0), cap[0], cap[1]);
    }

    @Nullable
    private long[] queryMassStorageCapacity(@NonNull UsbManager um, @NonNull UsbDevice dev) {
        UsbInterface msIntf = null;
        UsbEndpoint epIn = null;
        UsbEndpoint epOut = null;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface intf = dev.getInterface(i);
            if (intf.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE && intf.getInterfaceProtocol() == 0x50) {
                msIntf = intf;
                for (int e = 0; e < intf.getEndpointCount(); e++) {
                    UsbEndpoint ep = intf.getEndpoint(e);
                    if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.getDirection() == UsbConstants.USB_DIR_IN) epIn = ep;
                        else epOut = ep;
                    }
                }
                if (epIn != null && epOut != null) break;
            }
        }
        if (msIntf == null || epIn == null || epOut == null) return null;
        UsbDeviceConnection conn = um.openDevice(dev);
        if (conn == null) return null;
        try {
            if (!conn.claimInterface(msIntf, false)) return null;
            byte[] cap = new byte[8];
            if (!scsiCommand(conn, epOut, epIn, new byte[]{0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0}, cap, 8, true)) {
                return null;
            }
            ByteBuffer bb = ByteBuffer.wrap(cap).order(ByteOrder.BIG_ENDIAN);
            long blocks = (bb.getInt() & 0xFFFFFFFFL) + 1L;
            long bSize = bb.getInt() & 0xFFFFFFFFL;
            return new long[]{blocks, bSize};
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { conn.releaseInterface(msIntf); } catch (Throwable ignored) {}
            conn.close();
        }
    }

    private static boolean scsiWriteBlocks(@NonNull UsbDeviceConnection conn,
                                           @NonNull UsbEndpoint epOut,
                                           @NonNull UsbEndpoint epIn,
                                           long lba,
                                           @NonNull byte[] data,
                                           int blocks) {
        if (lba > 0xFFFFFFFFL) return false;
        byte[] cdb = new byte[10];
        cdb[0] = 0x2A; // WRITE(10)
        cdb[2] = (byte) ((lba >> 24) & 0xFF);
        cdb[3] = (byte) ((lba >> 16) & 0xFF);
        cdb[4] = (byte) ((lba >> 8) & 0xFF);
        cdb[5] = (byte) (lba & 0xFF);
        cdb[7] = (byte) ((blocks >> 8) & 0xFF);
        cdb[8] = (byte) (blocks & 0xFF);
        return scsiCommand(conn, epOut, epIn, cdb, data, blocks * 512, false);
    }

    private static boolean scsiCommand(@NonNull UsbDeviceConnection conn,
                                       @NonNull UsbEndpoint epOut,
                                       @NonNull UsbEndpoint epIn,
                                       @NonNull byte[] cdb,
                                       @Nullable byte[] data,
                                       int dataLen,
                                       boolean dirIn) {
        int tag = sBotTagGenerator.incrementAndGet();
        ByteBuffer cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN);
        cbw.putInt(USB_BOT_CBW_SIGNATURE);
        cbw.putInt(tag);
        cbw.putInt(dataLen);
        cbw.put((byte) (dirIn && dataLen > 0 ? 0x80 : 0x00));
        cbw.put((byte) 0); // LUN 0
        cbw.put((byte) Math.min(16, cdb.length));
        byte[] paddedCdb = new byte[16];
        System.arraycopy(cdb, 0, paddedCdb, 0, Math.min(16, cdb.length));
        cbw.put(paddedCdb);

        byte[] cbwArr = cbw.array();
        if (conn.bulkTransfer(epOut, cbwArr, cbwArr.length, 2500) < 31) return false;

        if (dataLen > 0 && data != null) {
            int n = dirIn
                ? conn.bulkTransfer(epIn, data, dataLen, 4000)
                : conn.bulkTransfer(epOut, data, dataLen, 6000);
            if (n < 0) return false;
        }

        byte[] csw = new byte[13];
        int cn = conn.bulkTransfer(epIn, csw, 13, 3000);
        if (cn < 13) return false;
        ByteBuffer cswBb = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN);
        int sig = cswBb.getInt();
        int rxTag = cswBb.getInt();
        cswBb.getInt(); // residue
        byte status = cswBb.get();
        return sig == USB_BOT_CSW_SIGNATURE && rxTag == tag && status == 0;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* USB Class, Vendor & Serial Driver Decoders (Unit-Testable)                                   */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public static String decodeUsbClassName(int usbClass) {
        switch (usbClass) {
            case UsbConstants.USB_CLASS_PER_INTERFACE: return "Per-Interface";
            case UsbConstants.USB_CLASS_AUDIO: return "Audio";
            case UsbConstants.USB_CLASS_COMM: return "CDC-Communications";
            case UsbConstants.USB_CLASS_HID: return "HID (Keyboard/Mouse/Controller)";
            case UsbConstants.USB_CLASS_PHYSICA: return "Physical";
            case UsbConstants.USB_CLASS_STILL_IMAGE: return "Still Image / PTP";
            case UsbConstants.USB_CLASS_PRINTER: return "Printer";
            case UsbConstants.USB_CLASS_MASS_STORAGE: return "Mass Storage";
            case UsbConstants.USB_CLASS_HUB: return "USB Hub";
            case UsbConstants.USB_CLASS_CDC_DATA: return "CDC-Data";
            case UsbConstants.USB_CLASS_CSCID: return "Smart Card (CCID)";
            case UsbConstants.USB_CLASS_CONTENT_SEC: return "Content Security";
            case UsbConstants.USB_CLASS_VIDEO: return "Video (UVC)";
            case UsbConstants.USB_CLASS_WIRELESS_CONTROLLER: return "Wireless Controller";
            case UsbConstants.USB_CLASS_MISC: return "Miscellaneous (IAD)";
            case UsbConstants.USB_CLASS_APP_SPEC: return "Application-Specific (DFU)";
            case UsbConstants.USB_CLASS_VENDOR_SPEC: return "Vendor-Specific";
            default: return String.format(Locale.US, "Class 0x%02X", usbClass & 0xFF);
        }
    }

    @NonNull
    public static String decodeEndpointType(int type) {
        switch (type) {
            case UsbConstants.USB_ENDPOINT_XFER_CONTROL: return "Control";
            case UsbConstants.USB_ENDPOINT_XFER_ISOC: return "Isochronous";
            case UsbConstants.USB_ENDPOINT_XFER_BULK: return "Bulk";
            case UsbConstants.USB_ENDPOINT_XFER_INT: return "Interrupt";
            default: return "Unknown(" + type + ")";
        }
    }

    @NonNull
    public static String lookupUsbVendorName(int vendorId) {
        switch (vendorId & 0xFFFF) {
            case 0x18D1: return "Google";
            case 0x04E8: return "Samsung";
            case 0x05AC: return "Apple";
            case 0x0403: return "FTDI";
            case 0x10C4: return "Silicon Labs (CP210x)";
            case 0x1A86: return "QinHeng (CH340/CH341)";
            case 0x067B: return "Prolific (PL2303)";
            case 0x2341:
            case 0x2A03: return "Arduino";
            case 0x303A: return "Espressif (ESP32)";
            case 0x2E8A: return "Raspberry Pi (RP2040/RP2350)";
            case 0x0483: return "STMicroelectronics";
            case 0x04D8: return "Microchip";
            case 0x16C0: return "Van Ooijen / Teensy";
            case 0x0781: return "SanDisk";
            case 0x0951: return "Kingston";
            case 0x0BDA: return "Realtek";
            case 0x046D: return "Logitech";
            case 0x054C: return "Sony";
            case 0x22B8: return "Motorola";
            case 0x2717: return "Xiaomi";
            case 0x2A70: return "OnePlus";
            default: return String.format(Locale.US, "VID 0x%04X", vendorId & 0xFFFF);
        }
    }

    @NonNull
    public static String detectSerialDriverProfile(int vendorId, int productId, @Nullable UsbDevice dev) {
        int vid = vendorId & 0xFFFF;
        if (vid == 0x0403) return "FTDI";
        if (vid == 0x10C4) return "CP210X";
        if (vid == 0x1A86) return "CH340";
        if (vid == 0x2341 || vid == 0x2A03 || vid == 0x303A || vid == 0x2E8A) return "CDC_ACM";
        if (dev != null) {
            if (dev.getDeviceClass() == UsbConstants.USB_CLASS_COMM) return "CDC_ACM";
            for (int i = 0; i < dev.getInterfaceCount(); i++) {
                int ic = dev.getInterface(i).getInterfaceClass();
                if (ic == UsbConstants.USB_CLASS_COMM || ic == UsbConstants.USB_CLASS_CDC_DATA) {
                    return "CDC_ACM";
                }
            }
        }
        return "GENERIC_BULK";
    }

    /** Builds the 7-byte USB CDC-ACM {@code SET_LINE_CODING} payload (little-endian baud + stop + parity + bits). */
    @NonNull
    public static byte[] buildCdcLineCoding(int baudRate, int stopBitsCode, int parityCode, int dataBits) {
        return new byte[]{
            (byte) (baudRate & 0xFF),
            (byte) ((baudRate >> 8) & 0xFF),
            (byte) ((baudRate >> 16) & 0xFF),
            (byte) ((baudRate >> 24) & 0xFF),
            (byte) (stopBitsCode & 0xFF),
            (byte) (parityCode & 0xFF),
            (byte) (dataBits & 0xFF)
        };
    }

    /* -------------------------------------------------------------------------------------------- */
    /* USB Device Lookup & Runtime Permission Broker                                                */
    /* -------------------------------------------------------------------------------------------- */

    @Nullable
    public UsbDevice findDevice(@Nullable String query) {
        UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (um == null) return null;
        Map<String, UsbDevice> map = um.getDeviceList();
        if (map == null || map.isEmpty()) return null;
        if (query == null || query.trim().isEmpty() || "first".equalsIgnoreCase(query) || "auto".equalsIgnoreCase(query)) {
            return map.values().iterator().next();
        }
        String q = query.trim();
        UsbDevice exact = map.get(q);
        if (exact != null) return exact;
        for (UsbDevice dev : map.values()) {
            String hex = String.format(Locale.US, "%04x:%04x", dev.getVendorId(), dev.getProductId());
            if (q.equalsIgnoreCase(hex) || String.valueOf(dev.getDeviceId()).equals(q)
                || dev.getDeviceName().endsWith(q)) {
                return dev;
            }
        }
        return null;
    }

    public boolean requestPermissionBlocking(@NonNull UsbDevice device, long timeoutSec) {
        UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (um == null) return false;
        if (um.hasPermission(device)) return true;

        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean granted = new AtomicBoolean(false);
        String action = ACTION_USB_PERMISSION + "." + System.nanoTime();

        BroadcastReceiver permReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent != null && action.equals(intent.getAction())) {
                    boolean ok = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        || um.hasPermission(device);
                    granted.set(ok);
                    latch.countDown();
                }
            }
        };

        try {
            ContextCompat.registerReceiver(mContext, permReceiver,
                new IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED);
            Intent permIntent = new Intent(action).setPackage(mContext.getPackageName());
            int flags = PendingIntent.FLAG_ONE_SHOT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(mContext, device.getDeviceId(), permIntent, flags);
            um.requestPermission(device, pi);
            latch.await(Math.max(5L, timeoutSec), TimeUnit.SECONDS);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "USB permission request error: " + t.getMessage());
        } finally {
            try { mContext.unregisterReceiver(permReceiver); } catch (Throwable ignored) {}
            notifyListeners();
        }
        return granted.get() || um.hasPermission(device);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Raw USB Descriptors, Control Transfer, Bulk Transfer                                         */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public CommandResult dumpRawDescriptors(@Nullable String deviceQuery) {
        UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (um == null) return new CommandResult(false, 1, "UsbManager unavailable");
        UsbDevice dev = findDevice(deviceQuery);
        if (dev == null) return new CommandResult(false, 1, "No matching USB OTG device attached");
        if (!um.hasPermission(dev) && !requestPermissionBlocking(dev, 30)) {
            return new CommandResult(false, 1, "USB permission denied for " + dev.getDeviceName());
        }
        UsbDeviceConnection conn = um.openDevice(dev);
        if (conn == null) return new CommandResult(false, 1, "Failed opening USB device " + dev.getDeviceName());
        try {
            byte[] raw = conn.getRawDescriptors();
            StringBuilder sb = new StringBuilder();
            sb.append("USB Device: ").append(dev.getDeviceName())
                .append(" (").append(String.format(Locale.US, "%04x:%04x", dev.getVendorId(), dev.getProductId()))
                .append(" · ").append(lookupUsbVendorName(dev.getVendorId())).append(")\n");
            sb.append("Native FD:  ").append(conn.getFileDescriptor()).append('\n');
            if (raw != null) {
                sb.append("Raw Descriptors (").append(raw.length).append(" bytes):\n");
                sb.append(formatHexDump(raw));
            }
            return new CommandResult(true, 0, sb.toString());
        } finally {
            conn.close();
        }
    }

    @NonNull
    public CommandResult performControlTransfer(@Nullable String deviceQuery,
                                                int requestType,
                                                int request,
                                                int value,
                                                int index,
                                                @Nullable byte[] txOrRxBuf,
                                                int length,
                                                int timeoutMs) {
        UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (um == null) return new CommandResult(false, 1, "UsbManager unavailable");
        UsbDevice dev = findDevice(deviceQuery);
        if (dev == null) return new CommandResult(false, 1, "No matching USB OTG device attached");
        if (!um.hasPermission(dev) && !requestPermissionBlocking(dev, 30)) {
            return new CommandResult(false, 1, "USB permission denied for " + dev.getDeviceName());
        }
        UsbDeviceConnection conn = um.openDevice(dev);
        if (conn == null) return new CommandResult(false, 1, "Failed opening USB device");
        try {
            boolean isIn = (requestType & UsbConstants.USB_DIR_IN) != 0;
            byte[] buf = isIn ? new byte[Math.max(0, length)] : txOrRxBuf;
            int actualLen = buf != null ? buf.length : 0;
            int n = conn.controlTransfer(requestType, request, value, index, buf, actualLen, Math.max(200, timeoutMs));
            if (n < 0) {
                return new CommandResult(false, 1, "controlTransfer failed (returned " + n + ")");
            }
            if (isIn && buf != null && n > 0) {
                byte[] slice = new byte[n];
                System.arraycopy(buf, 0, slice, 0, n);
                return new CommandResult(true, 0, "Read " + n + " bytes:\n" + formatHexDump(slice));
            }
            return new CommandResult(true, 0, "controlTransfer OK (" + n + " bytes transferred)");
        } finally {
            conn.close();
        }
    }

    @NonNull
    public CommandResult performBulkTransfer(@Nullable String deviceQuery,
                                             int endpointAddress,
                                             @Nullable byte[] outPayload,
                                             int inMaxLen,
                                             int timeoutMs) {
        UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (um == null) return new CommandResult(false, 1, "UsbManager unavailable");
        UsbDevice dev = findDevice(deviceQuery);
        if (dev == null) return new CommandResult(false, 1, "No matching USB OTG device attached");
        if (!um.hasPermission(dev) && !requestPermissionBlocking(dev, 30)) {
            return new CommandResult(false, 1, "USB permission denied for " + dev.getDeviceName());
        }

        UsbInterface targetIntf = null;
        UsbEndpoint targetEp = null;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface intf = dev.getInterface(i);
            for (int e = 0; e < intf.getEndpointCount(); e++) {
                UsbEndpoint ep = intf.getEndpoint(e);
                if ((ep.getAddress() & 0xFF) == (endpointAddress & 0xFF)) {
                    targetIntf = intf;
                    targetEp = ep;
                    break;
                }
            }
            if (targetEp != null) break;
        }
        if (targetIntf == null || targetEp == null) {
            return new CommandResult(false, 1, String.format(Locale.US, "Endpoint 0x%02x not found on device", endpointAddress & 0xFF));
        }

        UsbDeviceConnection conn = um.openDevice(dev);
        if (conn == null) return new CommandResult(false, 1, "Failed opening USB device");
        try {
            conn.claimInterface(targetIntf, true);
            if (targetEp.getDirection() == UsbConstants.USB_DIR_IN) {
                byte[] rx = new byte[Math.max(64, Math.min(65536, inMaxLen))];
                int n = conn.bulkTransfer(targetEp, rx, rx.length, Math.max(250, timeoutMs));
                if (n < 0) return new CommandResult(false, 1, "bulkTransfer IN timed out / failed (" + n + ")");
                byte[] slice = new byte[n];
                System.arraycopy(rx, 0, slice, 0, n);
                return new CommandResult(true, 0, "Read " + n + " bytes:\n" + formatHexDump(slice));
            } else {
                byte[] tx = outPayload != null ? outPayload : new byte[0];
                int n = conn.bulkTransfer(targetEp, tx, tx.length, Math.max(250, timeoutMs));
                if (n < 0) return new CommandResult(false, 1, "bulkTransfer OUT failed (" + n + ")");
                return new CommandResult(true, 0, "Sent " + n + " bytes to endpoint " + String.format(Locale.US, "0x%02x", endpointAddress & 0xFF));
            }
        } finally {
            try { conn.releaseInterface(targetIntf); } catch (Throwable ignored) {}
            conn.close();
        }
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Native Zero-Root USB-OTG Serial / UART-to-TCP Bridge                                         */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public synchronized CommandResult startSerialBridge(@Nullable String deviceQuery, int baudRate, int tcpPort) {
        int port = tcpPort > 0 ? tcpPort : DEFAULT_SERIAL_TCP_PORT;
        int baud = baudRate > 0 ? baudRate : 115200;

        SerialBridgeSession existing = mSerialBridges.remove(port);
        if (existing != null) existing.stop();

        UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
        if (um == null) return new CommandResult(false, 1, "UsbManager unavailable");
        UsbDevice dev = findDevice(deviceQuery);
        if (dev == null) {
            return new CommandResult(false, 1, "No USB OTG device attached. Plug in an OTG adapter/device first.");
        }
        if (!um.hasPermission(dev) && !requestPermissionBlocking(dev, 30)) {
            return new CommandResult(false, 1, "USB permission denied for " + dev.getDeviceName());
        }

        UsbInterface ctrlIntf = dev.getInterfaceCount() > 0 ? dev.getInterface(0) : null;
        UsbInterface dataIntf = null;
        UsbEndpoint epIn = null;
        UsbEndpoint epOut = null;
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface intf = dev.getInterface(i);
            UsbEndpoint candIn = null;
            UsbEndpoint candOut = null;
            for (int e = 0; e < intf.getEndpointCount(); e++) {
                UsbEndpoint ep = intf.getEndpoint(e);
                if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.getDirection() == UsbConstants.USB_DIR_IN && candIn == null) candIn = ep;
                    if (ep.getDirection() == UsbConstants.USB_DIR_OUT && candOut == null) candOut = ep;
                }
            }
            if (candIn != null && candOut != null) {
                dataIntf = intf;
                epIn = candIn;
                epOut = candOut;
                break;
            }
        }
        if (dataIntf == null || epIn == null || epOut == null) {
            return new CommandResult(false, 1, "Device " + dev.getDeviceName() + " has no Bulk IN/OUT UART endpoints");
        }

        UsbDeviceConnection conn = um.openDevice(dev);
        if (conn == null) return new CommandResult(false, 1, "Failed opening USB device " + dev.getDeviceName());

        String profile = detectSerialDriverProfile(dev.getVendorId(), dev.getProductId(), dev);
        try {
            if (ctrlIntf != null && ctrlIntf != dataIntf) conn.claimInterface(ctrlIntf, true);
            conn.claimInterface(dataIntf, true);
            configureUsbSerialChip(conn, profile, baud, ctrlIntf != null ? ctrlIntf.getId() : 0);

            ServerSocket server = new ServerSocket(port, 4, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
            SerialBridgeSession session = new SerialBridgeSession(port, baud, dev.getDeviceName(), profile);
            session.mServer = server;
            session.mConn = conn;
            session.mCtrlInterface = ctrlIntf;
            session.mDataInterface = dataIntf;
            mSerialBridges.put(port, session);

            final UsbEndpoint finalIn = epIn;
            final UsbEndpoint finalOut = epOut;
            Thread acceptThread = new Thread(() -> runSerialTcpAcceptLoop(session, conn, finalIn, finalOut),
                "StudioUsbSerial-" + port);
            acceptThread.setDaemon(true);
            acceptThread.start();

            notifyListeners();
            return new CommandResult(true, 0,
                "USB-Serial Bridge active on 127.0.0.1:" + port + " (" + profile + " @ " + baud + " baud -> " + dev.getDeviceName() + ")\n"
                    + "Connect from terminal: nc 127.0.0.1 " + port);
        } catch (Throwable t) {
            try { conn.close(); } catch (Throwable ignored) {}
            return new CommandResult(false, 1, "Failed starting USB-Serial bridge: " + t.getMessage());
        }
    }

    private static void configureUsbSerialChip(@NonNull UsbDeviceConnection conn,
                                               @NonNull String profile,
                                               int baud,
                                               int ifaceIndex) {
        switch (profile) {
            case "FTDI": {
                conn.controlTransfer(0x40, 0x00, 0, 0, null, 0, 500);
                conn.controlTransfer(0x40, 0x01, 0x0303, 0, null, 0, 500);
                conn.controlTransfer(0x40, 0x04, 0x0008, 0, null, 0, 500);
                int divisor = Math.max(1, 3_000_000 / Math.max(300, baud));
                conn.controlTransfer(0x40, 0x03, divisor & 0xFFFF, (divisor >> 16) & 0xFFFF, null, 0, 500);
                break;
            }
            case "CP210X": {
                conn.controlTransfer(0x41, 0x00, 0x0001, ifaceIndex, null, 0, 500);
                conn.controlTransfer(0x41, 0x07, 0x0303, ifaceIndex, null, 0, 500);
                byte[] rateLe = new byte[]{
                    (byte) (baud & 0xFF), (byte) ((baud >> 8) & 0xFF),
                    (byte) ((baud >> 16) & 0xFF), (byte) ((baud >> 24) & 0xFF)
                };
                conn.controlTransfer(0x41, 0x1E, 0, ifaceIndex, rateLe, 4, 500);
                conn.controlTransfer(0x41, 0x03, 0x0800, ifaceIndex, null, 0, 500);
                break;
            }
            case "CH340": {
                conn.controlTransfer(0x40, 0xA1, 0, 0, null, 0, 500);
                int factor = (int) (1532620800L / Math.max(300, baud));
                int divisor = 3;
                while (factor > 0xFFF0 && divisor > 0) {
                    factor >>= 3;
                    divisor--;
                }
                int val = ((0x10000 - factor) & 0xFF00) | divisor | 0x0080;
                conn.controlTransfer(0x40, 0x9A, 0x1312, val, null, 0, 500);
                conn.controlTransfer(0x40, 0xA4, ~0x60 & 0xFFFF, 0, null, 0, 500);
                break;
            }
            case "CDC_ACM":
            default: {
                byte[] coding = buildCdcLineCoding(baud, 0, 0, 8);
                conn.controlTransfer(0x21, 0x20, 0, ifaceIndex, coding, coding.length, 500);
                conn.controlTransfer(0x21, 0x22, 0x03, ifaceIndex, null, 0, 500);
                break;
            }
        }
    }

    private void runSerialTcpAcceptLoop(@NonNull SerialBridgeSession session,
                                        @NonNull UsbDeviceConnection conn,
                                        @NonNull UsbEndpoint epIn,
                                        @NonNull UsbEndpoint epOut) {
        boolean isFtdi = "FTDI".equals(session.driverProfile);
        while (session.isRunning()) {
            try {
                ServerSocket srv = session.mServer;
                if (srv == null || srv.isClosed()) break;
                final Socket client = srv.accept();
                client.setTcpNoDelay(true);
                final AtomicBoolean clientAlive = new AtomicBoolean(true);

                Thread usbToTcp = new Thread(() -> {
                    byte[] rx = new byte[Math.max(64, epIn.getMaxPacketSize())];
                    try {
                        OutputStream tcpOut = client.getOutputStream();
                        while (session.isRunning() && clientAlive.get() && !client.isClosed()) {
                            int n = conn.bulkTransfer(epIn, rx, rx.length, 250);
                            if (n > 0) {
                                int offset = (isFtdi && n >= 2) ? 2 : 0;
                                if (n > offset) {
                                    tcpOut.write(rx, offset, n - offset);
                                    tcpOut.flush();
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        clientAlive.set(false);
                        try { client.close(); } catch (Throwable ignored) {}
                    }
                }, "UsbSerial-RX");
                usbToTcp.setDaemon(true);
                usbToTcp.start();

                byte[] tx = new byte[Math.max(64, epOut.getMaxPacketSize())];
                try {
                    InputStream tcpIn = client.getInputStream();
                    int n;
                    while (session.isRunning() && clientAlive.get() && (n = tcpIn.read(tx)) != -1) {
                        if (n > 0) {
                            conn.bulkTransfer(epOut, tx, n, 1000);
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    clientAlive.set(false);
                    try { client.close(); } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {
                if (!session.isRunning()) break;
            }
        }
    }

    @NonNull
    public synchronized CommandResult stopSerialBridge(int port) {
        if (port <= 0) {
            int count = mSerialBridges.size();
            for (SerialBridgeSession s : mSerialBridges.values()) s.stop();
            mSerialBridges.clear();
            notifyListeners();
            return new CommandResult(true, 0, "Stopped " + count + " USB-Serial bridge(s)");
        }
        SerialBridgeSession s = mSerialBridges.remove(port);
        if (s == null) return new CommandResult(false, 1, "No active USB-Serial bridge on port " + port);
        s.stop();
        notifyListeners();
        return new CommandResult(true, 0, "Stopped USB-Serial bridge on 127.0.0.1:" + port);
    }

    private void stopSerialBridgesForDevice(@NonNull String devName) {
        boolean changed = false;
        for (Map.Entry<Integer, SerialBridgeSession> e : mSerialBridges.entrySet()) {
            if (devName.equals(e.getValue().deviceName)) {
                e.getValue().stop();
                mSerialBridges.remove(e.getKey());
                changed = true;
            }
        }
        if (changed) notifyListeners();
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Adaptive Wired ADB Bridge & Local/Loopback Execution                                         */
    /* -------------------------------------------------------------------------------------------- */

    public boolean isAdbBinaryInstalled() {
        return new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb").canExecute();
    }

    /**
     * Executes an adaptive wired command:
     * - When hosting a downstream USB ADB target ({@code HOSTING_OTG_ADB}): targets {@code adb -d ...}.
     * - When connected as peripheral to a Host Machine (or standalone): executes via {@code adb} if
     *   a transport is attached, otherwise falls back cleanly to local Termux / Shizuku execution for
     *   shell, logcat, and telemetry inspection so buttons always work!
     */
    @NonNull
    public CommandResult runAdaptiveWiredShell(@NonNull String shellCommand, long timeoutSec) {
        CollectionSummary s = getQuickSummary();
        if (s.hasOtgAdbPeer && isAdbBinaryInstalled()) {
            CommandResult r = runAdbCommand(Arrays.asList("-d", "shell", shellCommand), timeoutSec);
            return new CommandResult(r.ok, r.exitCode, "[Outbound Wired ADB -> OTG Target]\n" + r.output);
        }
        if (s.hasOtgAdbPeer && !isAdbBinaryInstalled()) {
            CommandResult probe = probeNativeUsbAdbPeer("first");
            return new CommandResult(probe.ok, probe.exitCode,
                "[Native USB ADB Handshake]\n" + probe.output
                    + "\n\nTip: Tap 'Install ADB Tools' to run interactive shell commands on the connected target.");
        }
        // Peripheral / Receiver or Standalone: execute locally inside Termux bash so user can inspect receiver state
        File bash = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "bash");
        String exe = bash.canExecute() ? bash.getAbsolutePath() : "/system/bin/sh";
        CommandResult local = runLocalProcess(Arrays.asList(exe, "-c", shellCommand), timeoutSec);
        String prefix = s.role == ConnectionRole.CONNECTED_TO_HOST_MACHINE
            ? "[Inbound Host Link · Local Receiver Shell]\n"
            : "[Local Device Shell]\n";
        return new CommandResult(local.ok, local.exitCode, prefix + local.output);
    }

    @NonNull
    public CommandResult captureWiredLogcatSnapshot(int lines) {
        CollectionSummary s = getQuickSummary();
        int count = Math.max(20, Math.min(500, lines));
        if (s.hasOtgAdbPeer && isAdbBinaryInstalled()) {
            CommandResult r = runAdbCommand(Arrays.asList("-d", "logcat", "-d", "-t", String.valueOf(count)), 10);
            return new CommandResult(r.ok, r.exitCode, "[OTG Target Logcat]\n" + r.output);
        }
        CommandResult local = runLocalProcess(Arrays.asList("/system/bin/logcat", "-d", "-t", String.valueOf(count)), 8);
        return new CommandResult(local.ok, local.exitCode, "[Local Receiver Logcat]\n" + local.output);
    }

    @NonNull
    public CommandResult inspectWiredAdbTransports() {
        StringBuilder sb = new StringBuilder();
        CollectionSummary s = getQuickSummary();
        sb.append("Active Role: ").append(s.role.badge).append('\n');
        if (s.hasOtgAdbPeer) {
            sb.append("Downstream OTG ADB Target: DETECTED (0xFF/0x42/0x01)\n");
            if (!isAdbBinaryInstalled()) {
                sb.append("Native Handshake: ").append(probeNativeUsbAdbPeer("first").output).append('\n');
            }
        }
        if (s.role == ConnectionRole.CONNECTED_TO_HOST_MACHINE) {
            sb.append("Upstream Host Connection:  ACTIVE (Gadget: ")
                .append(getSystemProp("sys.usb.state"))
                .append(" · adbd: ").append(getSystemProp("init.svc.adbd")).append(")\n");
        }
        if (isAdbBinaryInstalled()) {
            CommandResult r = runAdbCommand(Arrays.asList("devices", "-l"), 8);
            sb.append("\n── adb devices -l ──\n").append(r.output);
        } else {
            sb.append("\nNote: Termux 'adb' package (android-tools) is not installed yet; using native USB transport inspector.");
        }
        return new CommandResult(true, 0, sb.toString().trim());
    }

    @NonNull
    public CommandResult runAdbCommand(@NonNull List<String> adbArgs, long timeoutSec) {
        File adbBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb");
        if (!adbBin.canExecute()) {
            return new CommandResult(false, 127,
                "adb binary is not installed yet.\nTap 'Install ADB Tools' (runs: pkg install -y android-tools) to unlock full outbound adb commands.");
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(adbBin.getAbsolutePath());
        cmd.addAll(adbArgs);
        return runLocalProcess(cmd, timeoutSec);
    }

    @NonNull
    private CommandResult runLocalProcess(@NonNull List<String> cmd, long timeoutSec) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            Map<String, String> env = pb.environment();
            env.remove("LD_PRELOAD");
            env.put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            env.put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            env.put("ANDROID_ADB_SERVER_PORT", "5037");
            env.put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_LIB_PREFIX_DIR_PATH);
            env.put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":/system/bin:" + System.getenv("PATH"));
            pb.redirectErrorStream(true);

            Process proc = pb.start();
            try { proc.getOutputStream().close(); } catch (Throwable ignored) {}
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (bos.size() < 256 * 1024) bos.write(buf, 0, n);
                    }
                } catch (Throwable ignored) {}
            });
            reader.setDaemon(true);
            reader.start();

            boolean finished = waitForProcess(proc, Math.max(3L, timeoutSec));
            if (!finished) {
                try { proc.destroy(); } catch (Throwable ignored) {}
                return new CommandResult(false, 124, "Command timed out after " + timeoutSec + "s\n"
                    + new String(bos.toByteArray(), StandardCharsets.UTF_8));
            }
            reader.join(500);
            int code = proc.exitValue();
            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8).trim();
            return new CommandResult(code == 0, code, text.isEmpty() ? "(ok)" : text);
        } catch (Throwable t) {
            return new CommandResult(false, 1, "Execution error: " + t.getMessage());
        }
    }

    private static boolean waitForProcess(@NonNull Process proc, long timeoutSec) {
        long deadline = System.currentTimeMillis() + (timeoutSec * 1000L);
        while (System.currentTimeMillis() < deadline) {
            try {
                proc.exitValue();
                return true;
            } catch (IllegalThreadStateException running) {
                try { Thread.sleep(100L); } catch (InterruptedException e) { break; }
            }
        }
        return false;
    }

    /** Handles {@code USB_BRIDGE <subcommand> [args...]} from {@code usb-bridge} CLI. */
    @NonNull
    public CommandResult handleUsbBridgeCli(@NonNull List<String> args, @Nullable android.app.Activity fgActivity) {
        String sub = args.isEmpty() ? "status" : args.get(0).toLowerCase(Locale.ROOT);
        try {
            switch (sub) {
                case "status":
                    return new CommandResult(true, 0, getPortStatusJson().toString(2));
                case "role":
                case "source":
                    return new CommandResult(true, 0, fetchConnectedSourceReport(true));
                case "list":
                case "ls":
                    return new CommandResult(true, 0, listDevicesJson(true).toString(2));
                case "accessories":
                    return new CommandResult(true, 0, listAccessoriesJson().toString(2));
                case "storage":
                case "volumes":
                    return new CommandResult(true, 0, listRemovableStorageJson().toString(2));
                case "format": {
                    if (args.size() < 2) {
                        return new CommandResult(false, 1,
                            "Usage: usb-bridge format <volumeId|usbDevicePath> [FAT32|EXFAT] [LABEL]");
                    }
                    String fs = args.size() > 2 ? args.get(2) : "FAT32";
                    String lbl = args.size() > 3 ? args.get(3) : "STUDIO_USB";
                    return formatRemovableStorage(args.get(1), fs, lbl);
                }
                case "probe-adb":
                    return probeNativeUsbAdbPeer(args.size() > 1 ? args.get(1) : "first");
                case "info": {
                    UsbDevice d = findDevice(args.size() > 1 ? args.get(1) : "first");
                    if (d == null) return new CommandResult(false, 1, "No matching USB OTG device attached");
                    UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
                    return new CommandResult(true, 0, deviceToJson(um, d).toString(2));
                }
                case "grant":
                case "request": {
                    UsbDevice d = findDevice(args.size() > 1 ? args.get(1) : "first");
                    if (d == null) return new CommandResult(false, 1, "No matching USB OTG device attached");
                    boolean ok = requestPermissionBlocking(d, 45);
                    return new CommandResult(ok, ok ? 0 : 1,
                        ok ? ("Permission granted for " + d.getDeviceName()) : ("Permission denied for " + d.getDeviceName()));
                }
                case "descriptors":
                case "dump":
                    return dumpRawDescriptors(args.size() > 1 ? args.get(1) : "first");
                case "serial-start": {
                    String dev = args.size() > 1 ? args.get(1) : "first";
                    int baud = args.size() > 2 ? parseIntFlex(args.get(2), 115200) : 115200;
                    int port = args.size() > 3 ? parseIntFlex(args.get(3), DEFAULT_SERIAL_TCP_PORT) : DEFAULT_SERIAL_TCP_PORT;
                    return startSerialBridge(dev, baud, port);
                }
                case "serial-stop": {
                    int port = args.size() > 1 ? parseIntFlex(args.get(1), -1) : -1;
                    return stopSerialBridge(port);
                }
                case "control": {
                    if (args.size() < 6) {
                        return new CommandResult(false, 1,
                            "Usage: usb-bridge control <dev> <reqType> <req> <value> <index> [hexPayloadOrRxLen]");
                    }
                    int reqType = parseIntFlex(args.get(2), 0x80);
                    int req = parseIntFlex(args.get(3), 0x06);
                    int val = parseIntFlex(args.get(4), 0x0100);
                    int idx = parseIntFlex(args.get(5), 0);
                    boolean isIn = (reqType & UsbConstants.USB_DIR_IN) != 0;
                    byte[] tx = (!isIn && args.size() > 6) ? parseHexBytes(args.get(6)) : null;
                    int len = isIn ? (args.size() > 6 ? parseIntFlex(args.get(6), 64) : 64) : (tx != null ? tx.length : 0);
                    return performControlTransfer(args.get(1), reqType, req, val, idx, tx, len, 2000);
                }
                case "bulk-in": {
                    if (args.size() < 3) return new CommandResult(false, 1, "Usage: usb-bridge bulk-in <dev> <epHex> [maxBytes]");
                    int ep = parseIntFlex(args.get(2), 0x81);
                    int maxB = args.size() > 3 ? parseIntFlex(args.get(3), 512) : 512;
                    return performBulkTransfer(args.get(1), ep, null, maxB, 2000);
                }
                case "bulk-out": {
                    if (args.size() < 4) return new CommandResult(false, 1, "Usage: usb-bridge bulk-out <dev> <epHex> <hexBytes>");
                    int ep = parseIntFlex(args.get(2), 0x01);
                    byte[] tx = parseHexBytes(args.get(3));
                    return performBulkTransfer(args.get(1), ep, tx, tx.length, 2000);
                }
                case "ui":
                    if (fgActivity == null || fgActivity.isFinishing()) {
                        return new CommandResult(false, 1, "Foreground Termux Studio window required to open UI");
                    }
                    fgActivity.runOnUiThread(() -> StudioUsbAdbDialog.showUsbOtg(fgActivity));
                    return new CommandResult(true, 0, "Opened USB & OTG Suite");
                default:
                    return new CommandResult(false, 1, "Unknown usb-bridge subcommand '" + sub + "'. Run 'usb-bridge --help'.");
            }
        } catch (Throwable t) {
            return new CommandResult(false, 1, "usb-bridge error: " + t.getMessage());
        }
    }

    /** Sends UTF-8 text or hex bytes through an active local USB-Serial TCP bridge and reads immediate reply. */
    @NonNull
    public CommandResult sendToActiveSerialBridge(int port, @NonNull String payload, boolean asHex) {
        if (!mSerialBridges.containsKey(port)) {
            return new CommandResult(false, 1, "No active USB-Serial TCP bridge on port " + port);
        }
        try (java.net.Socket sock = new java.net.Socket("127.0.0.1", port)) {
            sock.setSoTimeout(700);
            byte[] tx = asHex ? parseHexBytes(payload) : (payload + "\r\n").getBytes(StandardCharsets.UTF_8);
            sock.getOutputStream().write(tx);
            sock.getOutputStream().flush();
            byte[] rx = new byte[2048];
            int n = 0;
            try {
                n = sock.getInputStream().read(rx);
            } catch (java.net.SocketTimeoutException ignored) {}
            if (n > 0) {
                return new CommandResult(true, 0,
                    "TX (" + tx.length + " B) -> RX (" + n + " B):\n"
                        + new String(rx, 0, n, StandardCharsets.UTF_8));
            }
            return new CommandResult(true, 0, "TX (" + tx.length + " B) sent to 127.0.0.1:" + port + " (no immediate RX reply)");
        } catch (Throwable t) {
            return new CommandResult(false, 1, "Serial send error: " + t.getMessage());
        }
    }

    /** Captures a wired target screenshot (when hosting OTG ADB) or local screenshot into Termux tmp dir. */
    @NonNull
    public CommandResult captureWiredScreenshotToFile() {
        File outFile = new File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH,
            "wired_adb_screen_" + System.currentTimeMillis() + ".png");
        try {
            File bash = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "bash");
            String shExe = bash.canExecute() ? bash.getAbsolutePath() : "/system/bin/sh";
            ConnectionRole role = detectConnectionRole();
            if (role == ConnectionRole.HOSTING_OTG_ADB && isAdbBinaryInstalled()) {
                CommandResult r = runLocalProcess(Arrays.asList(
                    shExe, "-c",
                    "\"" + TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/adb\" -d exec-out screencap -p > \""
                        + outFile.getAbsolutePath() + "\""), 15);
                if (outFile.isFile() && outFile.length() > 128) {
                    return new CommandResult(true, 0, outFile.getAbsolutePath());
                }
                return new CommandResult(false, 1, "Wired target screencap failed: " + r.output);
            }
            CommandResult r = runLocalProcess(Arrays.asList(
                shExe, "-c", "screencap -p \"" + outFile.getAbsolutePath() + "\""), 10);
            if (outFile.isFile() && outFile.length() > 128) {
                return new CommandResult(true, 0, outFile.getAbsolutePath());
            }
            return new CommandResult(false, 1,
                "Screencap requires a wired OTG ADB target or elevated shell. " + r.output);
        } catch (Throwable t) {
            return new CommandResult(false, 1, "Screenshot capture error: " + t.getMessage());
        }
    }

    /** Lists third-party packages on a wired ADB target (or local device when acting as receiver). */
    @NonNull
    public CommandResult listWiredThirdPartyPackages() {
        return runAdaptiveWiredShell("pm list packages -3 | sort", 15);
    }

    /** Sends a wired power/boot command (`reboot`, `recovery`, `bootloader`, `wake`). */
    @NonNull
    public CommandResult runWiredPowerAction(@NonNull String mode) {
        String clean = mode.trim().toLowerCase(Locale.ROOT);
        if ("wake".equals(clean)) {
            return runAdaptiveWiredShell("input keyevent KEYCODE_WAKEUP", 10);
        }
        if ("reboot".equals(clean)) {
            return runAdbCommand(Arrays.asList("-d", "reboot"), 15);
        }
        if ("recovery".equals(clean) || "bootloader".equals(clean) || "fastboot".equals(clean)) {
            return runAdbCommand(Arrays.asList("-d", "reboot", clean), 15);
        }
        return new CommandResult(false, 1, "Unknown power action: " + mode);
    }

    /** Handles {@code ADB_BRIDGE <subcommand> [args...]} from {@code adb-bridge} CLI. */
    @NonNull
    public CommandResult handleAdbBridgeCli(@NonNull List<String> args, @Nullable android.app.Activity fgActivity) {
        String sub = args.isEmpty() ? "status" : args.get(0);
        String lower = sub.toLowerCase(Locale.ROOT);
        try {
            if ("status".equals(lower)) {
                return inspectWiredAdbTransports();
            }
            if ("source".equals(lower) || "role".equals(lower)) {
                return new CommandResult(true, 0, fetchConnectedSourceReport(true));
            }
            if ("ui".equals(lower)) {
                if (fgActivity == null || fgActivity.isFinishing()) {
                    return new CommandResult(false, 1, "Foreground Termux Studio window required to open UI");
                }
                fgActivity.runOnUiThread(() -> StudioUsbAdbDialog.showUsbOtg(fgActivity));
                return new CommandResult(true, 0, "Opened USB & OTG Suite");
            }
            if ("wireless-settings".equals(lower)) {
                if (fgActivity == null || fgActivity.isFinishing()) {
                    return new CommandResult(false, 1, "Foreground Termux Studio window required");
                }
                fgActivity.runOnUiThread(() -> WirelessAdbEngine.openWirelessDebuggingSettings(fgActivity));
                return new CommandResult(true, 0, "Opening Wireless Debugging settings...");
            }
            if ("forward".equals(lower) && args.size() == 3 && !args.get(1).contains(":")) {
                return runAdbCommand(Arrays.asList("-d", "forward", "tcp:" + args.get(1), "tcp:" + args.get(2)), 10);
            }
            if ("reverse".equals(lower) && args.size() == 3 && !args.get(1).contains(":")) {
                return runAdbCommand(Arrays.asList("-d", "reverse", "tcp:" + args.get(1), "tcp:" + args.get(2)), 10);
            }
            if ("tcpip".equals(lower) && args.size() == 1) {
                return runAdbCommand(Arrays.asList("-d", "tcpip", "5555"), 10);
            }
            return runAdbCommand(args, 30);
        } catch (Throwable t) {
            return new CommandResult(false, 1, "adb-bridge error: " + t.getMessage());
        }
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Parsing & Formatting Helpers                                                                 */
    /* -------------------------------------------------------------------------------------------- */

    public static int parseIntFlex(@Nullable String raw, int fallback) {
        if (raw == null) return fallback;
        String s = raw.trim();
        if (s.isEmpty()) return fallback;
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) return Integer.parseInt(s.substring(2), 16);
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @NonNull
    public static byte[] parseHexBytes(@Nullable String hex) {
        if (hex == null) return new byte[0];
        String clean = hex.replaceAll("[^0-9A-Fa-f]", "");
        if ((clean.length() & 1) != 0) clean = "0" + clean;
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    @NonNull
    public static String formatHexDump(@NonNull byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        int cols = 16;
        int len = Math.min(bytes.length, 4096);
        for (int i = 0; i < len; i += cols) {
            sb.append(String.format(Locale.US, "%04X  ", i));
            StringBuilder ascii = new StringBuilder();
            for (int j = 0; j < cols; j++) {
                if (i + j < len) {
                    int b = bytes[i + j] & 0xFF;
                    sb.append(String.format(Locale.US, "%02X ", b));
                    ascii.append((b >= 32 && b < 127) ? (char) b : '.');
                } else {
                    sb.append("   ");
                }
            }
            sb.append(" |").append(ascii).append("|\n");
        }
        return sb.toString();
    }

    @Nullable
    private static String readFirstSysfsLine(@NonNull String... paths) {
        for (String p : paths) {
            File f = new File(p);
            if (!f.isFile() || !f.canRead()) continue;
            try (FileInputStream fis = new FileInputStream(f)) {
                byte[] buf = new byte[128];
                int n = fis.read(buf);
                if (n > 0) {
                    return new String(buf, 0, n, StandardCharsets.UTF_8).trim();
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }
}
