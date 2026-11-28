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
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * <b>Native USB Port, OTG Host/Accessory, USB-Serial TCP Bridge &amp; ADB Functions Engine</b>.
 *
 * <p>Provides unified programmatic &amp; UI control over:</p>
 * <ul>
 *   <li>Live USB-C / OTG Port &amp; Gadget telemetry ({@code USB_STATE}, power role, data role,
 *       active functions {@code adb/mtp/ptp/rndis/midi/ncm/accessory}).</li>
 *   <li>Full {@link UsbManager} Host / OTG device &amp; {@link UsbAccessory} enumeration with
 *       vendor/class decoding, configuration/interface/endpoint trees, and raw descriptor hex dumps.</li>
 *   <li>Android 14+ compliant runtime USB permission broker ({@link UsbManager#requestPermission}).</li>
 *   <li>Raw {@code controlTransfer} &amp; {@code bulkTransfer} execution and {@code termux-usb}
 *       ({@code -l}, {@code -r}, {@code -e}) execution support.</li>
 *   <li>Built-in zero-root <b>USB-OTG Serial / UART-to-TCP Bridge</b> auto-initializing CDC-ACM,
 *       FTDI, Silicon Labs CP210x, QinHeng CH340/CH341, and generic Bulk UART interfaces.</li>
 *   <li>Full flexible <b>ADB Bridge</b> runner ({@code devices}, {@code pair}, {@code connect},
 *       {@code disconnect}, {@code tcpip}, {@code usb}, {@code forward}, {@code reverse},
 *       {@code shell}, {@code install}, {@code push}, {@code pull}, {@code logcat}, {@code reboot},
 *       and arbitrary {@code adb} commands).</li>
 * </ul>
 */
public final class StudioUsbOtgBridge {

    private static final String LOG_TAG = "StudioUsbOtgBridge";
    public static final String ACTION_USB_PERMISSION = "com.termux.studio.USB_PERMISSION";
    public static final int DEFAULT_SERIAL_TCP_PORT = 18880;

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

    private final BroadcastReceiver mUsbStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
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
            filter.addAction(WirelessAdbEngine.ACTION_WIRELESS_ADB_STATE_CHANGED);
            ContextCompat.registerReceiver(mContext, mUsbStateReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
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

    @NonNull
    public CollectionSummary getQuickSummary() {
        int devCount = 0;
        int accCount = 0;
        boolean usbConnected = false;
        boolean usbHost = false;
        boolean usbAdb = false;
        List<String> functions = new ArrayList<>();
        try {
            UsbManager um = (UsbManager) mContext.getSystemService(Context.USB_SERVICE);
            if (um != null) {
                Map<String, UsbDevice> map = um.getDeviceList();
                if (map != null) devCount = map.size();
                UsbAccessory[] acc = um.getAccessoryList();
                if (acc != null) accCount = acc.length;
            }
            Intent usb = mContext.registerReceiver(null, new IntentFilter("android.hardware.usb.action.USB_STATE"));
            if (usb != null) {
                usbConnected = usb.getBooleanExtra("connected", false);
                usbHost = usb.getBooleanExtra("host_connected", false);
                for (String fn : new String[]{"adb", "mtp", "ptp", "rndis", "midi", "ncm", "accessory", "mass_storage"}) {
                    if (usb.getBooleanExtra(fn, false)) functions.add(fn);
                }
            }
            int adbGlobal = Settings.Global.getInt(mContext.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
            usbAdb = adbGlobal == 1 && (usbConnected || functions.contains("adb"));
        } catch (Throwable ignored) {}
        return new CollectionSummary(devCount, accCount, mSerialBridges.size(),
            usbConnected, usbHost || devCount > 0, usbAdb, functions);
    }

    public static final class CollectionSummary {
        public final int otgDeviceCount;
        public final int accessoryCount;
        public final int activeSerialBridges;
        public final boolean usbCableConnected;
        public final boolean otgHostActive;
        public final boolean wiredAdbActive;
        @NonNull public final List<String> activeGadgetFunctions;

        CollectionSummary(int otgDeviceCount, int accessoryCount, int activeSerialBridges,
                          boolean usbCableConnected, boolean otgHostActive, boolean wiredAdbActive,
                          @NonNull List<String> activeGadgetFunctions) {
            this.otgDeviceCount = otgDeviceCount;
            this.accessoryCount = accessoryCount;
            this.activeSerialBridges = activeSerialBridges;
            this.usbCableConnected = usbCableConnected;
            this.otgHostActive = otgHostActive;
            this.wiredAdbActive = wiredAdbActive;
            this.activeGadgetFunctions = Collections.unmodifiableList(activeGadgetFunctions);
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
            out.put("usb_connected", s.usbCableConnected);
            out.put("otg_host_active", s.otgHostActive);
            out.put("wired_adb_active", s.wiredAdbActive);
            out.put("otg_device_count", s.otgDeviceCount);
            out.put("accessory_count", s.accessoryCount);
            out.put("active_serial_bridges", s.activeSerialBridges);
            out.put("usb_host_feature", mContext.getPackageManager().hasSystemFeature("android.hardware.usb.host"));
            out.put("gadget_functions", new JSONArray(s.activeGadgetFunctions));

            Intent batt = mContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int plugged = batt.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                out.put("usb_power_plugged", (plugged & BatteryManager.BATTERY_PLUGGED_USB) != 0);
            }
            out.put("wireless_adb_state", WirelessAdbEngine.getState().name());
            String typecRole = readFirstSysfsLine(
                "/sys/class/typec/port0/data_role",
                "/sys/class/dual_role_usb/otg_default/data_role");
            if (typecRole != null) out.put("typec_data_role", typecRole);

            out.put("devices", listDevicesJson(true));
            out.put("accessories", listAccessoriesJson());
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
            JSONArray ifaces = new JSONArray();
            for (int i = 0; i < dev.getInterfaceCount(); i++) {
                UsbInterface intf = dev.getInterface(i);
                if (intf.getInterfaceClass() == 0xFF
                    && intf.getInterfaceSubclass() == 0x42
                    && intf.getInterfaceProtocol() == 0x01) {
                    isAdbPeer = true;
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
            o.put("detected_serial_driver", detectSerialDriverProfile(vid, pid, dev));
        } catch (Throwable ignored) {}
        return o;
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
    /* Raw USB Descriptors, Control Transfer, Bulk Transfer & termux-usb Execution                  */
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

        // Locate Bulk IN and Bulk OUT endpoints across interfaces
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
                conn.controlTransfer(0x40, 0x00, 0, 0, null, 0, 500); // Reset
                conn.controlTransfer(0x40, 0x01, 0x0303, 0, null, 0, 500); // DTR + RTS
                conn.controlTransfer(0x40, 0x04, 0x0008, 0, null, 0, 500); // 8N1
                int divisor = Math.max(1, 3_000_000 / Math.max(300, baud));
                conn.controlTransfer(0x40, 0x03, divisor & 0xFFFF, (divisor >> 16) & 0xFFFF, null, 0, 500);
                break;
            }
            case "CP210X": {
                conn.controlTransfer(0x41, 0x00, 0x0001, ifaceIndex, null, 0, 500); // IFC_ENABLE
                conn.controlTransfer(0x41, 0x07, 0x0303, ifaceIndex, null, 0, 500); // MHS DTR+RTS
                byte[] rateLe = new byte[]{
                    (byte) (baud & 0xFF), (byte) ((baud >> 8) & 0xFF),
                    (byte) ((baud >> 16) & 0xFF), (byte) ((baud >> 24) & 0xFF)
                };
                conn.controlTransfer(0x41, 0x1E, 0, ifaceIndex, rateLe, 4, 500); // SET_BAUDRATE
                conn.controlTransfer(0x41, 0x03, 0x0800, ifaceIndex, null, 0, 500); // 8N1
                break;
            }
            case "CH340": {
                conn.controlTransfer(0x40, 0xA1, 0, 0, null, 0, 500); // Init
                int factor = (int) (1532620800L / Math.max(300, baud));
                int divisor = 3;
                while (factor > 0xFFF0 && divisor > 0) {
                    factor >>= 3;
                    divisor--;
                }
                int val = ((0x10000 - factor) & 0xFF00) | divisor | 0x0080;
                conn.controlTransfer(0x40, 0x9A, 0x1312, val, null, 0, 500);
                conn.controlTransfer(0x40, 0xA4, ~0x60 & 0xFFFF, 0, null, 0, 500); // DTR + RTS
                break;
            }
            case "CDC_ACM":
            default: {
                byte[] coding = buildCdcLineCoding(baud, 0, 0, 8);
                conn.controlTransfer(0x21, 0x20, 0, ifaceIndex, coding, coding.length, 500); // SET_LINE_CODING
                conn.controlTransfer(0x21, 0x22, 0x03, ifaceIndex, null, 0, 500); // SET_CONTROL_LINE_STATE (DTR|RTS)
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

                // USB -> TCP reader
                Thread usbToTcp = new Thread(() -> {
                    byte[] rx = new byte[Math.max(64, epIn.getMaxPacketSize())];
                    try {
                        OutputStream tcpOut = client.getOutputStream();
                        while (session.isRunning() && clientAlive.get() && !client.isClosed()) {
                            int n = conn.bulkTransfer(epIn, rx, rx.length, 250);
                            if (n > 0) {
                                int offset = (isFtdi && n >= 2) ? 2 : 0; // FTDI prepends 2 modem status bytes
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

                // TCP -> USB writer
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
    /* Flexible Native ADB Bridge Runner & CLI Command Dispatcher                                   */
    /* -------------------------------------------------------------------------------------------- */

    public boolean isAdbBinaryInstalled() {
        return new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb").canExecute();
    }

    @NonNull
    public CommandResult runAdbCommand(@NonNull List<String> adbArgs, long timeoutSec) {
        File adbBin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "adb");
        if (!adbBin.canExecute()) {
            return new CommandResult(false, 127,
                "adb binary is not installed yet.\nRun: pkg install -y android-tools\n(or tap 'Install ADB Tools' in the ADB Bridge panel).");
        }
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add(adbBin.getAbsolutePath());
            cmd.addAll(adbArgs);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            Map<String, String> env = pb.environment();
            env.remove("LD_PRELOAD");
            env.put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            env.put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            env.put("ANDROID_ADB_SERVER_PORT", "5037");
            env.put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_LIB_PREFIX_DIR_PATH);
            env.put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":" + System.getenv("PATH"));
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
                return new CommandResult(false, 124, "ADB command timed out after " + timeoutSec + "s\n"
                    + new String(bos.toByteArray(), StandardCharsets.UTF_8));
            }
            reader.join(500);
            int code = proc.exitValue();
            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8).trim();
            return new CommandResult(code == 0, code, text.isEmpty() ? "(ok)" : text);
        } catch (Throwable t) {
            return new CommandResult(false, 1, "ADB execution error: " + t.getMessage());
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
                case "list":
                case "ls":
                    return new CommandResult(true, 0, listDevicesJson(true).toString(2));
                case "accessories":
                    return new CommandResult(true, 0, listAccessoriesJson().toString(2));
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
                    fgActivity.runOnUiThread(() -> StudioUsbAdbDialog.show(fgActivity));
                    return new CommandResult(true, 0, "Opened USB Port, OTG & ADB Bridge UI");
                default:
                    return new CommandResult(false, 1, "Unknown usb-bridge subcommand '" + sub + "'. Run 'usb-bridge --help'.");
            }
        } catch (Throwable t) {
            return new CommandResult(false, 1, "usb-bridge error: " + t.getMessage());
        }
    }

    /** Handles {@code ADB_BRIDGE <subcommand> [args...]} from {@code adb-bridge} CLI. */
    @NonNull
    public CommandResult handleAdbBridgeCli(@NonNull List<String> args, @Nullable android.app.Activity fgActivity) {
        String sub = args.isEmpty() ? "status" : args.get(0);
        String lower = sub.toLowerCase(Locale.ROOT);
        try {
            if ("status".equals(lower)) {
                JSONObject st = new JSONObject();
                st.put("adb_binary_installed", isAdbBinaryInstalled());
                st.put("wireless_adb_state", WirelessAdbEngine.getState().name());
                st.put("wireless_adb_toggle", WirelessAdbEngine.isToggleEnabled(mContext));
                st.put("wired_adb_active", getQuickSummary().wiredAdbActive);
                if (isAdbBinaryInstalled()) {
                    CommandResult devRes = runAdbCommand(java.util.Arrays.asList("devices", "-l"), 8);
                    st.put("adb_devices", devRes.output);
                }
                return new CommandResult(true, 0, st.toString(2));
            }
            if ("ui".equals(lower)) {
                if (fgActivity == null || fgActivity.isFinishing()) {
                    return new CommandResult(false, 1, "Foreground Termux Studio window required to open UI");
                }
                fgActivity.runOnUiThread(() -> StudioUsbAdbDialog.show(fgActivity));
                return new CommandResult(true, 0, "Opened USB Port, OTG & ADB Bridge UI");
            }
            if ("wireless-settings".equals(lower)) {
                if (fgActivity == null || fgActivity.isFinishing()) {
                    return new CommandResult(false, 1, "Foreground Termux Studio window required");
                }
                fgActivity.runOnUiThread(() -> WirelessAdbEngine.openWirelessDebuggingSettings(fgActivity));
                return new CommandResult(true, 0, "Opening Wireless Debugging settings...");
            }
            if ("forward".equals(lower) && args.size() == 3 && !args.get(1).contains(":")) {
                return runAdbCommand(java.util.Arrays.asList("forward", "tcp:" + args.get(1), "tcp:" + args.get(2)), 10);
            }
            if ("reverse".equals(lower) && args.size() == 3 && !args.get(1).contains(":")) {
                return runAdbCommand(java.util.Arrays.asList("reverse", "tcp:" + args.get(1), "tcp:" + args.get(2)), 10);
            }
            if ("tcpip".equals(lower) && args.size() == 1) {
                return runAdbCommand(java.util.Arrays.asList("tcpip", "5555"), 10);
            }
            // Pass all standard or custom ADB commands directly to adb!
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
