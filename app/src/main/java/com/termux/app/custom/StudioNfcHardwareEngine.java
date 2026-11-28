package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.ConsumerIrManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.IsoDep;
import android.nfc.tech.MifareUltralight;
import android.nfc.tech.Ndef;
import android.nfc.tech.NdefFormatable;
import android.nfc.tech.NfcA;
import android.nfc.tech.NfcB;
import android.nfc.tech.NfcF;
import android.nfc.tech.NfcV;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.TermuxActivity;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * <b>On-Device NFC Tag Bridge &amp; Accessible Hardware Features Engine</b>.
 *
 * <p>Unlocks full native NFC tag reading, NDEF writing (Text, URI, Custom MIME, and executable
 * Termux Task tags), NDEF formatting/erasing, read-only locking, raw RF/APDU transceiving, and
 * UID-to-command task automation, alongside accessible device hardware controls (Torch + Android 13+
 * brightness + SOS beacon, live multi-sensor telemetry, precision haptics, IR blaster, and thermal/battery
 * diagnostics).</p>
 */
public final class StudioNfcHardwareEngine {

    private static final String LOG_TAG = "StudioNfcHardwareEngine";
    public static final String MIME_TERMUX_TASK = "application/vnd.termux.studio.task";
    private static final String PREFS_NAME = "termux_studio_nfc_hw_prefs";
    private static final String KEY_UID_TASKS_JSON = "nfc_uid_tasks_v1";
    private static final String KEY_ALLOW_TAG_EMBEDDED_TASKS = "nfc_allow_embedded_tasks";

    private static final String[] URI_PREFIX_MAP = new String[]{
        "", "http://www.", "https://www.", "http://", "https://", "tel:", "mailto:",
        "ftp://anonymous:anonymous@", "ftp://ftp.", "ftps://", "sftp://", "smb://", "nfs://",
        "ftp://", "dav://", "news:", "telnet://", "imap:", "rtsp://", "urn:", "pop:", "sip:",
        "sips:", "tftp:", "btspp://", "btl2cap://", "btgoep://", "tcpobex://", "irdaobex://",
        "file://", "urn:epc:id:", "urn:epc:tag:", "urn:epc:pat:", "urn:epc:raw:", "urn:epc:",
        "urn:nfc:"
    };

    public enum PendingOpKind {
        WRITE_NDEF,
        ERASE_NDEF,
        LOCK_READ_ONLY,
        RAW_TRANSCEIVE,
        DUMP_MEMORY
    }

    public static final class PendingTagAction {
        @NonNull public final PendingOpKind kind;
        @NonNull public final String description;
        @Nullable public final NdefMessage messageToWrite;
        @Nullable public final String rawHexPayload;
        @Nullable public final String preferredTech;

        public PendingTagAction(@NonNull PendingOpKind kind,
                                @NonNull String description,
                                @Nullable NdefMessage messageToWrite,
                                @Nullable String rawHexPayload) {
            this(kind, description, messageToWrite, rawHexPayload, null);
        }

        public PendingTagAction(@NonNull PendingOpKind kind,
                                @NonNull String description,
                                @Nullable NdefMessage messageToWrite,
                                @Nullable String rawHexPayload,
                                @Nullable String preferredTech) {
            this.kind = kind;
            this.description = description;
            this.messageToWrite = messageToWrite;
            this.rawHexPayload = rawHexPayload;
            this.preferredTech = preferredTech;
        }
    }

    public static final class NfcTaskRule {
        @NonNull public final String uidHex; // e.g. "04:A1:2B:9C" or "*"
        @NonNull public final String label;
        @NonNull public final String command;
        public final boolean autoExecute;

        public NfcTaskRule(@NonNull String uidHex,
                           @NonNull String label,
                           @NonNull String command,
                           boolean autoExecute) {
            this.uidHex = normalizeUidHex(uidHex);
            this.label = label;
            this.command = command;
            this.autoExecute = autoExecute;
        }

        @NonNull
        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("uid", uidHex);
                o.put("label", label);
                o.put("command", command);
                o.put("auto_execute", autoExecute);
            } catch (Throwable ignored) {}
            return o;
        }

        @Nullable
        public static NfcTaskRule fromJson(@Nullable JSONObject o) {
            if (o == null) return null;
            String uid = o.optString("uid", "").trim();
            String cmd = o.optString("command", "").trim();
            if (uid.isEmpty() || cmd.isEmpty()) return null;
            String lbl = o.optString("label", uid).trim();
            boolean auto = o.optBoolean("auto_execute", true);
            return new NfcTaskRule(uid, lbl.isEmpty() ? uid : lbl, cmd, auto);
        }
    }

    public interface Listener {
        void onNfcOrHardwareUpdated(@Nullable String eventMessage);
    }

    private static volatile StudioNfcHardwareEngine sInstance;

    private final Context mContext;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService mNfcExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor();
    private final CopyOnWriteArrayList<Listener> mListeners = new CopyOnWriteArrayList<>();
    private final Map<Integer, float[]> mLiveSensorValues = new ConcurrentHashMap<>();

    @Nullable private volatile WeakReference<Tag> mLastTagRef;
    @Nullable private volatile JSONObject mLastTagJson;
    @Nullable private volatile NdefMessage mLastNdefMessage;
    @Nullable private volatile PendingTagAction mPendingAction;
    @Nullable private volatile String mLastActionResult;
    @Nullable private volatile String mLastTransceiveOutput;
    @Nullable private volatile String mLastMemoryDumpOutput;
    private volatile boolean mReaderModeActive = false;
    private static final String KEY_TAG_HISTORY_JSON = "nfc_tag_history_v1";
    public static final String MIME_WIFI_WSC = "application/vnd.wfa.wsc";
    public static final String MIME_VCARD = "text/vcard";

    // Torch state
    @Nullable private volatile String mTorchCameraId;
    private volatile boolean mTorchEnabled = false;
    private volatile int mMaxTorchStrength = 1;
    private volatile int mCurrentTorchPercent = 100;
    private final AtomicBoolean mTorchPatternRunning = new AtomicBoolean(false);
    private boolean mTorchCallbackRegistered = false;
    private boolean mLiveSensorsRegistered = false;

    private final SensorEventListener mSensorListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (event != null && event.sensor != null && event.values != null) {
                mLiveSensorValues.put(event.sensor.getType(), event.values.clone());
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {}
    };

    private StudioNfcHardwareEngine(@NonNull Context context) {
        mContext = context.getApplicationContext();
        initTorchSupport();
    }

    @NonNull
    public static StudioNfcHardwareEngine getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (StudioNfcHardwareEngine.class) {
                if (sInstance == null) {
                    sInstance = new StudioNfcHardwareEngine(context);
                }
            }
        }
        return sInstance;
    }

    public void addListener(@NonNull Listener listener) {
        mListeners.addIfAbsent(listener);
    }

    public void removeListener(@NonNull Listener listener) {
        mListeners.remove(listener);
    }

    private void notifyListeners(@Nullable String event) {
        mMainHandler.post(() -> {
            for (Listener l : mListeners) {
                try { l.onNfcOrHardwareUpdated(event); } catch (Throwable ignored) {}
            }
        });
    }

    /* -------------------------------------------------------------------------------------------- */
    /* NFC Adapter, Foreground Reader Mode & Tag Discovery                                          */
    /* -------------------------------------------------------------------------------------------- */

    public boolean hasNfcHardware() {
        return mContext.getPackageManager().hasSystemFeature(PackageManager.FEATURE_NFC)
            && NfcAdapter.getDefaultAdapter(mContext) != null;
    }

    public boolean isNfcEnabled() {
        NfcAdapter adapter = NfcAdapter.getDefaultAdapter(mContext);
        return adapter != null && adapter.isEnabled();
    }

    public boolean isReaderModeActive() {
        return mReaderModeActive;
    }

    @Nullable
    public JSONObject getLastTagJson() {
        return mLastTagJson;
    }

    @Nullable
    public PendingTagAction getPendingAction() {
        return mPendingAction;
    }

    @Nullable
    public String getLastActionResult() {
        return mLastActionResult;
    }

    @Nullable
    public String getLastTransceiveOutput() {
        return mLastTransceiveOutput;
    }

    @Nullable
    public String getLastMemoryDumpOutput() {
        return mLastMemoryDumpOutput;
    }

    public void clearLastTransceiveOutput() {
        mLastTransceiveOutput = null;
    }

    public void clearPendingAction() {
        mPendingAction = null;
        notifyListeners("Cleared armed NFC tag action");
    }

    public void enableForegroundReader(@NonNull Activity activity) {
        try {
            NfcAdapter adapter = NfcAdapter.getDefaultAdapter(activity);
            if (adapter == null || !adapter.isEnabled()) {
                mReaderModeActive = false;
                return;
            }
            int flags = NfcAdapter.FLAG_READER_NFC_A
                | NfcAdapter.FLAG_READER_NFC_B
                | NfcAdapter.FLAG_READER_NFC_F
                | NfcAdapter.FLAG_READER_NFC_V
                | NfcAdapter.FLAG_READER_NFC_BARCODE;
            Bundle opts = new Bundle();
            opts.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 350);
            adapter.enableReaderMode(activity, tag -> handleTagDiscovered(activity, tag), flags, opts);
            mReaderModeActive = true;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "enableForegroundReader error: " + t.getMessage());
        }
    }

    public void disableForegroundReader(@NonNull Activity activity) {
        try {
            NfcAdapter adapter = NfcAdapter.getDefaultAdapter(activity);
            if (adapter != null) {
                adapter.disableReaderMode(activity);
            }
        } catch (Throwable ignored) {
        } finally {
            mReaderModeActive = false;
        }
    }

    public boolean handleNfcIntent(@NonNull Activity activity, @Nullable Intent intent) {
        if (intent == null || intent.getAction() == null) return false;
        String action = intent.getAction();
        if (!NfcAdapter.ACTION_NDEF_DISCOVERED.equals(action)
            && !NfcAdapter.ACTION_TECH_DISCOVERED.equals(action)
            && !NfcAdapter.ACTION_TAG_DISCOVERED.equals(action)) {
            return false;
        }
        Tag tag = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ? intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag.class)
            : intent.getParcelableExtra(NfcAdapter.EXTRA_TAG);
        if (tag != null) {
            new Thread(() -> handleTagDiscovered(activity, tag), "StudioNfcIntent").start();
            return true;
        }
        Parcelable[] rawMsgs = intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES);
        if (rawMsgs != null && rawMsgs.length > 0 && rawMsgs[0] instanceof NdefMessage) {
            JSONObject obj = decodeNdefMessageToJson((NdefMessage) rawMsgs[0]);
            mLastTagJson = obj;
            notifyListeners("NFC NDEF message received");
            return true;
        }
        return false;
    }

    public void handleTagDiscovered(@Nullable Activity activity, @NonNull Tag tag) {
        mLastTagRef = new WeakReference<>(tag);
        triggerHapticPreset("click");

        PendingTagAction pending = mPendingAction;
        if (pending != null) {
            mPendingAction = null;
            StudioUsbOtgBridge.CommandResult opRes = executeActionOnTag(tag, pending);
            mLastActionResult = opRes.output;
            mLastTagJson = inspectTagToJson(tag);
            notifyListeners(opRes.output);
            return;
        }

        JSONObject snapshot = inspectTagToJson(tag);
        mLastTagJson = snapshot;
        recordTagHistory(snapshot);
        String uidHex = snapshot.optString("uid", "");
        String primaryText = snapshot.optString("primary_text", "");
        mLastActionResult = "Read NFC Tag " + uidHex
            + (primaryText.isEmpty() ? "" : (" · " + primaryText));

        // Run ~/.termux/hooks/on-nfc-tag.sh if present
        runUserNfcHookScriptAsync(snapshot);

        // Check UID task bindings & embedded Termux Task records
        dispatchMatchedNfcTasks(activity, snapshot);
        notifyListeners(mLastActionResult);
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Tag Inspection & NDEF Record Builders / Decoders (Unit-Testable)                             */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public static String formatUidHex(@Nullable byte[] id) {
        if (id == null || id.length == 0) return "";
        StringBuilder sb = new StringBuilder(id.length * 3);
        for (int i = 0; i < id.length; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format(Locale.US, "%02X", id[i] & 0xFF));
        }
        return sb.toString();
    }

    @NonNull
    public static String normalizeUidHex(@NonNull String raw) {
        String trimmed = raw.trim();
        if ("*".equals(trimmed)) return "*";
        String clean = trimmed.replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.ROOT);
        if (clean.isEmpty()) return trimmed.toUpperCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < clean.length(); i += 2) {
            if (sb.length() > 0) sb.append(':');
            sb.append(clean, i, i + 2);
        }
        if ((clean.length() & 1) == 1) {
            if (sb.length() > 0) sb.append(':');
            sb.append('0').append(clean.charAt(clean.length() - 1));
        }
        return sb.toString();
    }

    /** Builds a standard NFC Forum Well-Known Text record (`T`) without requiring Android runtime mocks. */
    @NonNull
    public static byte[] buildWellKnownTextPayload(@NonNull String lang, @NonNull String text) {
        byte[] langBytes = lang.getBytes(StandardCharsets.US_ASCII);
        int langLen = Math.min(63, langBytes.length);
        byte[] textBytes = text.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[1 + langLen + textBytes.length];
        out[0] = (byte) langLen;
        System.arraycopy(langBytes, 0, out, 1, langLen);
        System.arraycopy(textBytes, 0, out, 1 + langLen, textBytes.length);
        return out;
    }

    /** Decodes an NFC Forum Well-Known Text (`T`) payload into UTF-8/UTF-16 text. */
    @NonNull
    public static String decodeWellKnownTextPayload(@NonNull byte[] payload) {
        if (payload.length == 0) return "";
        int status = payload[0] & 0xFF;
        boolean isUtf16 = (status & 0x80) != 0;
        int langLen = status & 0x3F;
        if (1 + langLen > payload.length) return new String(payload, StandardCharsets.UTF_8);
        return new String(payload, 1 + langLen, payload.length - 1 - langLen,
            isUtf16 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8);
    }

    /** Decodes an NFC Forum Well-Known URI (`U`) payload using the standard prefix table. */
    @NonNull
    public static String decodeWellKnownUriPayload(@NonNull byte[] payload) {
        if (payload.length == 0) return "";
        int code = payload[0] & 0xFF;
        String prefix = (code >= 0 && code < URI_PREFIX_MAP.length) ? URI_PREFIX_MAP[code] : "";
        String rest = new String(payload, 1, payload.length - 1, StandardCharsets.UTF_8);
        return prefix + rest;
    }

    /** Encodes a Termux Task JSON payload stored inside an {@link #MIME_TERMUX_TASK} NDEF record. */
    @NonNull
    public static String encodeTaskPayloadJson(@NonNull String label, @NonNull String command) {
        String safeLabel = label.trim().isEmpty() ? "NFC Task" : label.trim();
        return "{\"v\":1,\"label\":\"" + escapeJson(safeLabel)
            + "\",\"command\":\"" + escapeJson(command) + "\"}";
    }

    @NonNull
    private static String escapeJson(@NonNull String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
                    break;
            }
        }
        return sb.toString();
    }

    @NonNull
    public JSONObject inspectTagToJson(@NonNull Tag tag) {
        JSONObject out = new JSONObject();
        try {
            String uid = formatUidHex(tag.getId());
            out.put("uid", uid);
            out.put("timestamp_ms", System.currentTimeMillis());

            JSONArray techs = new JSONArray();
            for (String t : tag.getTechList()) {
                int dot = t.lastIndexOf('.');
                techs.put(dot >= 0 ? t.substring(dot + 1) : t);
            }
            out.put("techs", techs);

            NfcA nfca = NfcA.get(tag);
            if (nfca != null) {
                out.put("nfca_sak", String.format(Locale.US, "0x%02X", nfca.getSak() & 0xFFFF));
                out.put("nfca_atqa", formatUidHex(nfca.getAtqa()));
            }
            IsoDep iso = IsoDep.get(tag);
            if (iso != null) {
                byte[] hb = iso.getHistoricalBytes();
                if (hb != null && hb.length > 0) out.put("isodep_historical", formatUidHex(hb));
            }
            NfcV nfcv = NfcV.get(tag);
            if (nfcv != null) {
                out.put("nfcv_dsfid", String.format(Locale.US, "0x%02X", nfcv.getDsfId() & 0xFF));
            }

            Ndef ndef = Ndef.get(tag);
            if (ndef != null) {
                out.put("ndef_supported", true);
                out.put("ndef_type", ndef.getType());
                out.put("ndef_max_bytes", ndef.getMaxSize());
                out.put("ndef_writable", ndef.isWritable());
                out.put("ndef_can_make_readonly", ndef.canMakeReadOnly());

                NdefMessage msg = ndef.getCachedNdefMessage();
                try {
                    ndef.connect();
                    NdefMessage liveMsg = ndef.getNdefMessage();
                    if (liveMsg != null) msg = liveMsg;
                } catch (Throwable ignored) {
                } finally {
                    try { ndef.close(); } catch (Throwable ignored) {}
                }

                if (msg != null) {
                    mLastNdefMessage = msg;
                    JSONObject decoded = decodeNdefMessageToJson(msg);
                    out.put("records", decoded.optJSONArray("records"));
                    out.put("primary_text", decoded.optString("primary_text", ""));
                    if (decoded.has("embedded_task_command")) {
                        out.put("embedded_task_label", decoded.optString("embedded_task_label", "NFC Task"));
                        out.put("embedded_task_command", decoded.optString("embedded_task_command", ""));
                    }
                } else {
                    out.put("records", new JSONArray());
                }
            } else {
                out.put("ndef_supported", NdefFormatable.get(tag) != null);
                out.put("ndef_formatable", NdefFormatable.get(tag) != null);
                out.put("records", new JSONArray());
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "inspectTagToJson error: " + t.getMessage());
        }
        return out;
    }

    @NonNull
    public static JSONObject decodeNdefMessageToJson(@NonNull NdefMessage msg) {
        JSONObject out = new JSONObject();
        JSONArray arr = new JSONArray();
        String primary = "";
        try {
            for (NdefRecord rec : msg.getRecords()) {
                JSONObject ro = new JSONObject();
                short tnf = rec.getTnf();
                byte[] type = rec.getType();
                byte[] payload = rec.getPayload() != null ? rec.getPayload() : new byte[0];
                String typeStr = type != null ? new String(type, StandardCharsets.US_ASCII) : "";
                ro.put("tnf", tnf);
                ro.put("type", typeStr);
                ro.put("size_bytes", payload.length);

                String decodedVal = "";
                if (tnf == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(type, NdefRecord.RTD_TEXT)) {
                    decodedVal = decodeWellKnownTextPayload(payload);
                    ro.put("kind", "TEXT");
                    ro.put("value", decodedVal);
                } else if (tnf == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(type, NdefRecord.RTD_URI)) {
                    decodedVal = decodeWellKnownUriPayload(payload);
                    ro.put("kind", "URI");
                    ro.put("value", decodedVal);
                } else if (tnf == NdefRecord.TNF_MIME_MEDIA) {
                    String text = new String(payload, StandardCharsets.UTF_8);
                    ro.put("kind", "MIME");
                    ro.put("value", text);
                    decodedVal = text;
                    if (MIME_TERMUX_TASK.equalsIgnoreCase(typeStr)) {
                        ro.put("kind", "TERMUX_TASK");
                        try {
                            JSONObject tj = new JSONObject(text);
                            out.put("embedded_task_label", tj.optString("label", "NFC Task"));
                            out.put("embedded_task_command", tj.optString("command", ""));
                            decodedVal = "Task: " + tj.optString("label") + " -> " + tj.optString("command");
                        } catch (Throwable ignored) {}
                    }
                } else if (tnf == NdefRecord.TNF_ABSOLUTE_URI) {
                    decodedVal = typeStr;
                    ro.put("kind", "ABSOLUTE_URI");
                    ro.put("value", decodedVal);
                } else if (tnf == NdefRecord.TNF_EMPTY) {
                    ro.put("kind", "EMPTY");
                    ro.put("value", "(Empty NDEF tag)");
                } else {
                    ro.put("kind", "RAW");
                    ro.put("value", formatUidHex(payload));
                }
                if (primary.isEmpty() && !decodedVal.isEmpty()) primary = decodedVal;
                arr.put(ro);
            }
            out.put("records", arr);
            out.put("primary_text", primary);
        } catch (Throwable ignored) {}
        return out;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Tag Write, Format/Erase, Lock Read-Only & Raw RF/APDU Transceive                             */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteTextWrite(@NonNull String text) {
        NdefRecord rec = NdefRecord.createTextRecord("en", text);
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.WRITE_NDEF,
            "Write Text NDEF (" + text.length() + " chars)",
            new NdefMessage(new NdefRecord[]{rec}),
            null));
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteUriWrite(@NonNull String uri) {
        String clean = uri.trim();
        if (!clean.contains("://") && !clean.startsWith("tel:") && !clean.startsWith("mailto:")) {
            clean = "https://" + clean;
        }
        NdefRecord rec = NdefRecord.createUri(clean);
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.WRITE_NDEF,
            "Write URI NDEF (" + clean + ")",
            new NdefMessage(new NdefRecord[]{rec}),
            null));
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteMimeWrite(@NonNull String mimeType, @NonNull String content) {
        NdefRecord rec = NdefRecord.createMime(mimeType.trim(), content.getBytes(StandardCharsets.UTF_8));
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.WRITE_NDEF,
            "Write MIME NDEF (" + mimeType + ")",
            new NdefMessage(new NdefRecord[]{rec}),
            null));
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteTaskTagWrite(@NonNull String label, @NonNull String command) {
        String json = encodeTaskPayloadJson(label, command);
        NdefRecord taskRec = NdefRecord.createMime(MIME_TERMUX_TASK, json.getBytes(StandardCharsets.UTF_8));
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.WRITE_NDEF,
            "Write Termux Task Tag ('" + label + "')",
            new NdefMessage(new NdefRecord[]{taskRec}),
            null));
    }

    /**
     * Builds a standard Wi-Fi Alliance WSC ({@code application/vnd.wfa.wsc}) binary credential
     * payload so tapping the written NFC tag prompts Android devices to join the Wi-Fi network.
     */
    @NonNull
    public static byte[] buildWifiWscPayload(@NonNull String ssid, @NonNull String password, boolean openNetwork) {
        byte[] ssidBytes = ssid.getBytes(StandardCharsets.UTF_8);
        byte[] passBytes = openNetwork ? new byte[0] : password.getBytes(StandardCharsets.UTF_8);
        int authType = openNetwork ? 0x0001 : 0x0020; // OPEN vs WPA2-Personal
        int encType = openNetwork ? 0x0001 : 0x0008;  // NONE vs AES

        int innerLen = (4 + 1) // Network Index (0x1026)
            + (4 + ssidBytes.length) // SSID (0x1045)
            + (4 + 2) // Auth Type (0x1003)
            + (4 + 2) // Enc Type (0x100F)
            + (4 + passBytes.length) // Network Key (0x1027)
            + (4 + 6); // Wildcard MAC (0x1020)

        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(4 + innerLen).order(java.nio.ByteOrder.BIG_ENDIAN);
        // Credential Container (0x100E)
        buf.putShort((short) 0x100E).putShort((short) innerLen);
        // Network Index = 1
        buf.putShort((short) 0x1026).putShort((short) 1).put((byte) 1);
        // SSID
        buf.putShort((short) 0x1045).putShort((short) ssidBytes.length).put(ssidBytes);
        // Auth Type
        buf.putShort((short) 0x1003).putShort((short) 2).putShort((short) authType);
        // Encryption Type
        buf.putShort((short) 0x100F).putShort((short) 2).putShort((short) encType);
        // Network Key
        buf.putShort((short) 0x1027).putShort((short) passBytes.length).put(passBytes);
        // MAC Address FF:FF:FF:FF:FF:FF
        buf.putShort((short) 0x1020).putShort((short) 6)
            .put(new byte[]{(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF});
        return buf.array();
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteWifiTagWrite(@NonNull String ssid,
                                                                       @NonNull String password,
                                                                       boolean openNetwork) {
        byte[] payload = buildWifiWscPayload(ssid.trim(), password, openNetwork);
        NdefRecord rec = NdefRecord.createMime(MIME_WIFI_WSC, payload);
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.WRITE_NDEF,
            "Write Wi-Fi Tag ('" + ssid.trim() + "')",
            new NdefMessage(new NdefRecord[]{rec}),
            null));
    }

    @NonNull
    public static String buildVcardPayload(@NonNull String fullName, @NonNull String phone, @NonNull String email) {
        StringBuilder sb = new StringBuilder();
        sb.append("BEGIN:VCARD\nVERSION:3.0\n");
        sb.append("FN:").append(fullName.trim()).append('\n');
        if (!phone.trim().isEmpty()) sb.append("TEL:").append(phone.trim()).append('\n');
        if (!email.trim().isEmpty()) sb.append("EMAIL:").append(email.trim()).append('\n');
        sb.append("END:VCARD");
        return sb.toString();
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteVcardWrite(@NonNull String fullName,
                                                                     @NonNull String phone,
                                                                     @NonNull String email) {
        String vc = buildVcardPayload(fullName, phone, email);
        NdefRecord rec = NdefRecord.createMime(MIME_VCARD, vc.getBytes(StandardCharsets.UTF_8));
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.WRITE_NDEF,
            "Write Contact vCard ('" + fullName.trim() + "')",
            new NdefMessage(new NdefRecord[]{rec}),
            null));
    }

    public boolean hasCachedNdefToClone() {
        return mLastNdefMessage != null;
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteCloneLastTag() {
        NdefMessage cached = mLastNdefMessage;
        if (cached == null) {
            return new StudioUsbOtgBridge.CommandResult(false, 1,
                "Scan a source NFC tag with NDEF records first, then tap Clone.");
        }
        mPendingAction = new PendingTagAction(
            PendingOpKind.WRITE_NDEF,
            "Clone NDEF (" + cached.toByteArray().length + " B) onto next tag",
            cached,
            null);
        String msg = "Armed: Tap a blank/writable target NFC tag to clone (" + cached.toByteArray().length + " B).";
        mLastActionResult = msg;
        notifyListeners(msg);
        return new StudioUsbOtgBridge.CommandResult(true, 0, msg);
    }

    private void recordTagHistory(@NonNull JSONObject tagJson) {
        try {
            JSONArray existing = new JSONArray(prefs().getString(KEY_TAG_HISTORY_JSON, "[]"));
            JSONArray next = new JSONArray();
            JSONObject entry = new JSONObject();
            entry.put("uid", tagJson.optString("uid", ""));
            entry.put("primary_text", tagJson.optString("primary_text", ""));
            entry.put("ndef_type", tagJson.optString("ndef_type", ""));
            entry.put("timestamp_ms", System.currentTimeMillis());
            next.put(entry);
            for (int i = 0; i < existing.length() && next.length() < 20; i++) {
                next.put(existing.optJSONObject(i));
            }
            prefs().edit().putString(KEY_TAG_HISTORY_JSON, next.toString()).apply();
        } catch (Throwable ignored) {}
    }

    @NonNull
    public JSONArray getTagHistoryJson() {
        try {
            return new JSONArray(prefs().getString(KEY_TAG_HISTORY_JSON, "[]"));
        } catch (Throwable ignored) {
            return new JSONArray();
        }
    }

    public void clearTagHistory() {
        prefs().edit().remove(KEY_TAG_HISTORY_JSON).apply();
        notifyListeners("Cleared NFC scan history");
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult setMediaVolumePercent(int percent) {
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return new StudioUsbOtgBridge.CommandResult(false, 1, "AudioManager unavailable");
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int target = Math.max(0, Math.min(max, Math.round((Math.max(0, Math.min(100, percent)) / 100f) * max)));
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            return new StudioUsbOtgBridge.CommandResult(true, 0, "Media volume set to " + target + "/" + max);
        } catch (Throwable t) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "Audio volume error: " + t.getMessage());
        }
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult setRingerMode(int mode) {
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return new StudioUsbOtgBridge.CommandResult(false, 1, "AudioManager unavailable");
            am.setRingerMode(mode);
            String label = mode == AudioManager.RINGER_MODE_SILENT ? "Silent"
                : (mode == AudioManager.RINGER_MODE_VIBRATE ? "Vibrate" : "Normal");
            return new StudioUsbOtgBridge.CommandResult(true, 0, "Ringer mode: " + label);
        } catch (Throwable t) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "Ringer mode requires Do Not Disturb access or failed: " + t.getMessage());
        }
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteEraseTag() {
        NdefRecord empty = new NdefRecord(NdefRecord.TNF_EMPTY, new byte[0], new byte[0], new byte[0]);
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.ERASE_NDEF,
            "Erase / Format Blank NDEF",
            new NdefMessage(new NdefRecord[]{empty}),
            null));
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteLockReadOnly() {
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.LOCK_READ_ONLY,
            "Lock NFC Tag Permanently Read-Only",
            null,
            null));
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteRawHexWrite(@NonNull String mimeType,
                                                                      @NonNull String hexPayload) {
        byte[] raw = StudioUsbOtgBridge.parseHexBytes(hexPayload);
        if (raw.length == 0) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "Enter valid hex bytes (e.g. DE AD BE EF)");
        }
        String cleanMime = mimeType.trim().isEmpty() ? "application/octet-stream" : mimeType.trim();
        NdefRecord rec = NdefRecord.createMime(cleanMime, raw);
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.WRITE_NDEF,
            "Write Raw Hex NDEF (" + raw.length + " B · " + cleanMime + ")",
            new NdefMessage(new NdefRecord[]{rec}),
            null));
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteRawTransceive(@NonNull String hexCommand) {
        return queueOrExecuteRawTransceive(hexCommand, null);
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteRawTransceive(@NonNull String hexCommand,
                                                                        @Nullable String preferredTech) {
        String cleanHex = hexCommand.trim();
        if (StudioUsbOtgBridge.parseHexBytes(cleanHex).length == 0) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "Invalid hex bytes (use e.g. 00 A4 04 00 00)");
        }
        String techTag = (preferredTech == null || preferredTech.trim().isEmpty() || "AUTO".equalsIgnoreCase(preferredTech.trim()))
            ? null : preferredTech.trim();
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.RAW_TRANSCEIVE,
            "Transceive " + (techTag != null ? techTag : "RF/APDU") + " (" + cleanHex + ")",
            null,
            cleanHex,
            techTag));
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult queueOrExecuteDumpMemoryPages() {
        return queueOrExecuteAction(new PendingTagAction(
            PendingOpKind.DUMP_MEMORY,
            "Dump Tag Memory Pages (NTAG / Ultralight / NfcV)",
            null,
            null));
    }

    @NonNull
    private StudioUsbOtgBridge.CommandResult queueOrExecuteAction(@NonNull PendingTagAction action) {
        Tag live = mLastTagRef != null ? mLastTagRef.get() : null;
        if (live != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                // Never run blocking NFC Binder/RF I/O on the UI thread: execute asynchronously
                // on our dedicated NFC worker and fall back to arming if the tag moved away.
                String pendingMsg = "Executing on tag: " + action.description + "…";
                mLastActionResult = pendingMsg;
                mNfcExecutor.execute(() -> {
                    StudioUsbOtgBridge.CommandResult immediate = executeActionOnTag(live, action);
                    if (immediate.ok) {
                        mLastActionResult = immediate.output;
                        mLastTagJson = inspectTagToJson(live);
                        notifyListeners(immediate.output);
                    } else {
                        mPendingAction = action;
                        String armed = "Armed: " + action.description + " — tap tag against the back of the device.";
                        mLastActionResult = armed;
                        notifyListeners(armed);
                    }
                });
                return new StudioUsbOtgBridge.CommandResult(true, 0, pendingMsg);
            }
            StudioUsbOtgBridge.CommandResult immediate = executeActionOnTag(live, action);
            if (immediate.ok) {
                mLastActionResult = immediate.output;
                mLastTagJson = inspectTagToJson(live);
                notifyListeners(immediate.output);
                return immediate;
            }
        }
        mPendingAction = action;
        String msg = "Armed: " + action.description + " — hold an NFC tag against the back of the device.";
        mLastActionResult = msg;
        notifyListeners(msg);
        return new StudioUsbOtgBridge.CommandResult(true, 0, msg);
    }

    /** Formats a raw byte reply as both hex and printable ASCII for the interactive RF console. */
    @NonNull
    public static String formatBytesWithAscii(@Nullable byte[] data) {
        if (data == null || data.length == 0) return "(0 B)";
        String hex = formatUidHex(data);
        StringBuilder ascii = new StringBuilder(data.length);
        for (byte b : data) {
            int v = b & 0xFF;
            ascii.append((v >= 0x20 && v <= 0x7E) ? (char) v : '.');
        }
        return hex + "\nASCII: " + ascii;
    }

    /** Formats raw tag memory bytes into clean page-by-page hex + ASCII rows. */
    @NonNull
    public static String formatMemoryPagesDump(@NonNull byte[] rawMemory, int bytesPerPage) {
        int step = Math.max(1, bytesPerPage);
        StringBuilder sb = new StringBuilder();
        int totalPages = (rawMemory.length + step - 1) / step;
        for (int p = 0; p < totalPages; p++) {
            int start = p * step;
            int end = Math.min(rawMemory.length, start + step);
            sb.append(String.format(Locale.US, "P%03d: ", p));
            StringBuilder ascii = new StringBuilder();
            for (int i = start; i < end; i++) {
                int v = rawMemory[i] & 0xFF;
                sb.append(String.format(Locale.US, "%02X ", v));
                ascii.append((v >= 0x20 && v <= 0x7E) ? (char) v : '.');
            }
            for (int pad = end - start; pad < step; pad++) sb.append("   ");
            sb.append(" | ").append(ascii).append('\n');
        }
        return sb.toString().trim();
    }

    @NonNull
    private StudioUsbOtgBridge.CommandResult executeActionOnTag(@NonNull Tag tag, @NonNull PendingTagAction action) {
        try {
            switch (action.kind) {
                case WRITE_NDEF:
                case ERASE_NDEF: {
                    NdefMessage msg = action.messageToWrite;
                    if (msg == null) return new StudioUsbOtgBridge.CommandResult(false, 1, "Missing NDEF payload");
                    Ndef ndef = Ndef.get(tag);
                    if (ndef != null) {
                        ndef.connect();
                        try {
                            if (!ndef.isWritable()) {
                                return new StudioUsbOtgBridge.CommandResult(false, 1, "Tag is locked read-only");
                            }
                            int size = msg.toByteArray().length;
                            if (size > ndef.getMaxSize()) {
                                return new StudioUsbOtgBridge.CommandResult(false, 1,
                                    "Payload (" + size + " B) exceeds tag capacity (" + ndef.getMaxSize() + " B)");
                            }
                            ndef.writeNdefMessage(msg);
                            triggerHapticPreset("double");
                            return new StudioUsbOtgBridge.CommandResult(true, 0,
                                "Success: " + action.description + " on tag " + formatUidHex(tag.getId()) + " (" + size + " B)");
                        } finally {
                            try { ndef.close(); } catch (Throwable ignored) {}
                        }
                    }
                    NdefFormatable fmt = NdefFormatable.get(tag);
                    if (fmt != null) {
                        fmt.connect();
                        try {
                            fmt.format(msg);
                            triggerHapticPreset("double");
                            return new StudioUsbOtgBridge.CommandResult(true, 0,
                                "Formatted & wrote NDEF to tag " + formatUidHex(tag.getId()));
                        } finally {
                            try { fmt.close(); } catch (Throwable ignored) {}
                        }
                    }
                    return new StudioUsbOtgBridge.CommandResult(false, 1, "Tag does not support NDEF");
                }
                case LOCK_READ_ONLY: {
                    Ndef ndef = Ndef.get(tag);
                    if (ndef == null) return new StudioUsbOtgBridge.CommandResult(false, 1, "Tag has no NDEF container");
                    ndef.connect();
                    try {
                        if (!ndef.canMakeReadOnly()) {
                            return new StudioUsbOtgBridge.CommandResult(false, 1, "Tag hardware cannot be made permanently read-only");
                        }
                        boolean ok = ndef.makeReadOnly();
                        return new StudioUsbOtgBridge.CommandResult(ok, ok ? 0 : 1,
                            ok ? ("Locked tag " + formatUidHex(tag.getId()) + " read-only") : "makeReadOnly() failed");
                    } finally {
                        try { ndef.close(); } catch (Throwable ignored) {}
                    }
                }
                case RAW_TRANSCEIVE: {
                    byte[] tx = StudioUsbOtgBridge.parseHexBytes(action.rawHexPayload);
                    if (tx.length == 0) return new StudioUsbOtgBridge.CommandResult(false, 1, "Invalid hex bytes");
                    String[] usedTech = new String[1];
                    byte[] rx = transceiveRaw(tag, tx, action.preferredTech, usedTech);
                    triggerHapticPreset("tick");
                    String formatted = "TX (" + usedTech[0] + ", " + tx.length + " B): " + formatUidHex(tx)
                        + "\nRX (" + rx.length + " B): " + formatBytesWithAscii(rx);
                    mLastTransceiveOutput = formatted;
                    return new StudioUsbOtgBridge.CommandResult(true, 0, formatted);
                }
                case DUMP_MEMORY: {
                    String dump = dumpTagMemoryPages(tag);
                    mLastMemoryDumpOutput = dump;
                    triggerHapticPreset("double");
                    return new StudioUsbOtgBridge.CommandResult(true, 0, dump);
                }
                default:
                    return new StudioUsbOtgBridge.CommandResult(false, 1, "Unsupported NFC action");
            }
        } catch (Throwable t) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "NFC tag I/O error (keep tag steady): " + t.getMessage());
        }
    }

    @NonNull
    private static String dumpTagMemoryPages(@NonNull Tag tag) throws Exception {
        String uid = formatUidHex(tag.getId());
        MifareUltralight mu = MifareUltralight.get(tag);
        if (mu != null) {
            mu.connect();
            try {
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                // Read up to 48 pages (192 bytes: covers Ultralight, NTAG213, and starts of NTAG215/216)
                for (int page = 0; page < 48; page += 4) {
                    try {
                        byte[] chunk = mu.readPages(page);
                        if (chunk == null || chunk.length == 0) break;
                        baos.write(chunk);
                    } catch (Throwable e) {
                        if (page == 0) throw e;
                        break;
                    }
                }
                byte[] mem = baos.toByteArray();
                return "Memory Dump · " + uid + " (" + (mem.length / 4) + " pages · " + mem.length + " B)\n"
                    + formatMemoryPagesDump(mem, 4);
            } finally {
                try { mu.close(); } catch (Throwable ignored) {}
            }
        }
        NfcV nfcv = NfcV.get(tag);
        if (nfcv != null) {
            nfcv.connect();
            try {
                byte[] id = tag.getId();
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                for (int block = 0; block < 32; block++) {
                    byte[] cmd = new byte[2 + id.length + 1];
                    cmd[0] = 0x22; // addressed, high data rate
                    cmd[1] = 0x20; // READ_SINGLE_BLOCK
                    System.arraycopy(id, 0, cmd, 2, id.length);
                    cmd[2 + id.length] = (byte) block;
                    try {
                        byte[] resp = nfcv.transceive(cmd);
                        if (resp == null || resp.length <= 1 || resp[0] != 0x00) break;
                        baos.write(resp, 1, resp.length - 1);
                    } catch (Throwable e) {
                        if (block == 0) throw e;
                        break;
                    }
                }
                byte[] mem = baos.toByteArray();
                return "NfcV Block Dump · " + uid + " (" + mem.length + " B)\n"
                    + formatMemoryPagesDump(mem, 4);
            } finally {
                try { nfcv.close(); } catch (Throwable ignored) {}
            }
        }
        Ndef ndef = Ndef.get(tag);
        if (ndef != null) {
            ndef.connect();
            try {
                NdefMessage msg = ndef.getNdefMessage();
                byte[] raw = msg != null ? msg.toByteArray() : new byte[0];
                return "NDEF Raw Bytes · " + uid + " (" + raw.length + " / " + ndef.getMaxSize() + " B)\n"
                    + formatMemoryPagesDump(raw, 8);
            } finally {
                try { ndef.close(); } catch (Throwable ignored) {}
            }
        }
        throw new IllegalStateException("Tag does not expose readable Ultralight, NfcV, or NDEF memory");
    }

    @NonNull
    private static byte[] transceiveRaw(@NonNull Tag tag,
                                        @NonNull byte[] tx,
                                        @Nullable String preferredTech,
                                        @NonNull String[] usedTechOut) throws Exception {
        String pref = preferredTech == null ? "" : preferredTech.trim().toLowerCase(Locale.ROOT);
        if ("isodep".equals(pref)) {
            IsoDep iso = IsoDep.get(tag);
            if (iso == null) throw new IllegalStateException("Tag does not support IsoDep");
            usedTechOut[0] = "IsoDep";
            iso.connect();
            try { iso.setTimeout(2500); return iso.transceive(tx); } finally { try { iso.close(); } catch (Throwable ignored) {} }
        }
        if ("nfca".equals(pref)) {
            NfcA nfca = NfcA.get(tag);
            if (nfca == null) throw new IllegalStateException("Tag does not support NfcA");
            usedTechOut[0] = "NfcA";
            nfca.connect();
            try { return nfca.transceive(tx); } finally { try { nfca.close(); } catch (Throwable ignored) {} }
        }
        if ("mifareultralight".equals(pref) || "ultralight".equals(pref)) {
            MifareUltralight mu = MifareUltralight.get(tag);
            if (mu == null) throw new IllegalStateException("Tag does not support MifareUltralight");
            usedTechOut[0] = "MifareUltralight";
            mu.connect();
            try { return mu.transceive(tx); } finally { try { mu.close(); } catch (Throwable ignored) {} }
        }
        if ("nfcv".equals(pref)) {
            NfcV nfcv = NfcV.get(tag);
            if (nfcv == null) throw new IllegalStateException("Tag does not support NfcV");
            usedTechOut[0] = "NfcV";
            nfcv.connect();
            try { return nfcv.transceive(tx); } finally { try { nfcv.close(); } catch (Throwable ignored) {} }
        }
        if ("nfcf".equals(pref)) {
            NfcF nfcf = NfcF.get(tag);
            if (nfcf == null) throw new IllegalStateException("Tag does not support NfcF");
            usedTechOut[0] = "NfcF";
            nfcf.connect();
            try { return nfcf.transceive(tx); } finally { try { nfcf.close(); } catch (Throwable ignored) {} }
        }
        if ("nfcb".equals(pref)) {
            NfcB nfcb = NfcB.get(tag);
            if (nfcb == null) throw new IllegalStateException("Tag does not support NfcB");
            usedTechOut[0] = "NfcB";
            nfcb.connect();
            try { return nfcb.transceive(tx); } finally { try { nfcb.close(); } catch (Throwable ignored) {} }
        }
        IsoDep iso = IsoDep.get(tag);
        if (iso != null) {
            usedTechOut[0] = "IsoDep";
            iso.connect();
            try {
                iso.setTimeout(2500);
                return iso.transceive(tx);
            } finally {
                try { iso.close(); } catch (Throwable ignored) {}
            }
        }
        NfcA nfca = NfcA.get(tag);
        if (nfca != null) {
            usedTechOut[0] = "NfcA";
            nfca.connect();
            try {
                return nfca.transceive(tx);
            } finally {
                try { nfca.close(); } catch (Throwable ignored) {}
            }
        }
        MifareUltralight mu = MifareUltralight.get(tag);
        if (mu != null) {
            usedTechOut[0] = "MifareUltralight";
            mu.connect();
            try {
                return mu.transceive(tx);
            } finally {
                try { mu.close(); } catch (Throwable ignored) {}
            }
        }
        NfcV nfcv = NfcV.get(tag);
        if (nfcv != null) {
            usedTechOut[0] = "NfcV";
            nfcv.connect();
            try {
                return nfcv.transceive(tx);
            } finally {
                try { nfcv.close(); } catch (Throwable ignored) {}
            }
        }
        NfcF nfcf = NfcF.get(tag);
        if (nfcf != null) {
            usedTechOut[0] = "NfcF";
            nfcf.connect();
            try {
                return nfcf.transceive(tx);
            } finally {
                try { nfcf.close(); } catch (Throwable ignored) {}
            }
        }
        NfcB nfcb = NfcB.get(tag);
        if (nfcb != null) {
            usedTechOut[0] = "NfcB";
            nfcb.connect();
            try {
                return nfcb.transceive(tx);
            } finally {
                try { nfcb.close(); } catch (Throwable ignored) {}
            }
        }
        throw new IllegalStateException("No raw transceive tech available on tag");
    }

    /* -------------------------------------------------------------------------------------------- */
    /* NFC UID -> Termux Task Automation Rules & Hook Dispatcher                                    */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    private SharedPreferences prefs() {
        return mContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean isEmbeddedTaskAutoRunEnabled() {
        return prefs().getBoolean(KEY_ALLOW_TAG_EMBEDDED_TASKS, true);
    }

    public void setEmbeddedTaskAutoRunEnabled(boolean enabled) {
        prefs().edit().putBoolean(KEY_ALLOW_TAG_EMBEDDED_TASKS, enabled).apply();
    }

    @NonNull
    public List<NfcTaskRule> listTaskRules() {
        List<NfcTaskRule> list = new ArrayList<>();
        String raw = prefs().getString(KEY_UID_TASKS_JSON, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                NfcTaskRule r = NfcTaskRule.fromJson(arr.optJSONObject(i));
                if (r != null) list.add(r);
            }
        } catch (Throwable ignored) {}
        return list;
    }

    public void upsertTaskRule(@NonNull NfcTaskRule rule) {
        List<NfcTaskRule> existing = listTaskRules();
        List<NfcTaskRule> updated = new ArrayList<>();
        boolean replaced = false;
        for (NfcTaskRule r : existing) {
            if (r.uidHex.equalsIgnoreCase(rule.uidHex)) {
                updated.add(rule);
                replaced = true;
            } else {
                updated.add(r);
            }
        }
        if (!replaced) updated.add(rule);
        saveTaskRules(updated);
        notifyListeners("Saved NFC task rule for " + rule.uidHex);
    }

    public boolean removeTaskRule(@NonNull String uidHex) {
        String norm = normalizeUidHex(uidHex);
        List<NfcTaskRule> existing = listTaskRules();
        List<NfcTaskRule> kept = new ArrayList<>();
        boolean removed = false;
        for (NfcTaskRule r : existing) {
            if (r.uidHex.equalsIgnoreCase(norm)) removed = true;
            else kept.add(r);
        }
        if (removed) {
            saveTaskRules(kept);
            notifyListeners("Removed NFC task rule " + norm);
        }
        return removed;
    }

    private void saveTaskRules(@NonNull List<NfcTaskRule> rules) {
        JSONArray arr = new JSONArray();
        for (NfcTaskRule r : rules) arr.put(r.toJson());
        prefs().edit().putString(KEY_UID_TASKS_JSON, arr.toString()).apply();
    }

    private void dispatchMatchedNfcTasks(@Nullable Activity activity, @NonNull JSONObject tagJson) {
        String uid = tagJson.optString("uid", "");
        NfcTaskRule matched = null;
        for (NfcTaskRule r : listTaskRules()) {
            if (r.uidHex.equalsIgnoreCase(uid) || "*".equals(r.uidHex)) {
                matched = r;
                if (!"*".equals(r.uidHex)) break;
            }
        }
        String cmdToRun = null;
        String label = null;
        boolean autoExec = false;

        if (matched != null) {
            cmdToRun = matched.command;
            label = matched.label;
            autoExec = matched.autoExecute;
        } else if (tagJson.has("embedded_task_command")) {
            String embedded = tagJson.optString("embedded_task_command", "").trim();
            if (!embedded.isEmpty()) {
                cmdToRun = embedded;
                label = tagJson.optString("embedded_task_label", "Embedded NFC Task");
                autoExec = isEmbeddedTaskAutoRunEnabled();
            }
        }

        if (cmdToRun == null || cmdToRun.isEmpty()) return;
        final String finalCmd = cmdToRun;
        final String finalLabel = label != null ? label : "NFC Task";
        final boolean finalAuto = autoExec;

        mMainHandler.post(() -> {
            if (finalAuto) {
                executeCommandInTerminal(activity, finalCmd, finalLabel);
            } else if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                StudioDialogHelper.showThemedDialog(activity,
                    StudioDialogHelper.newThemedBuilder(activity)
                        .setTitle("Run NFC Task · " + finalLabel)
                        .setMessage("Tag " + uid + " triggered command:\n\n" + finalCmd)
                        .setPositiveButton("Run in Terminal", (d, w) -> executeCommandInTerminal(activity, finalCmd, finalLabel))
                        .setNegativeButton("Ignore", null));
            }
        });
    }

    public void executeCommandInTerminal(@Nullable Activity activity, @NonNull String cmd, @NonNull String label) {
        Activity target = activity;
        if (!(target instanceof TermuxActivity)) {
            Activity mon = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
            if (mon instanceof TermuxActivity) target = mon;
        }
        if (target instanceof TermuxActivity) {
            TerminalSession s = ((TermuxActivity) target).getCurrentSession();
            if (s != null && s.isRunning()) {
                s.write(cmd + "\r");
                android.widget.Toast.makeText(mContext, "NFC Task running: " + label, android.widget.Toast.LENGTH_SHORT).show();
                return;
            }
        }
        StudioPrefsManager.sPendingTerminalCommand = cmd;
        android.widget.Toast.makeText(mContext, "Queued NFC Task: " + label, android.widget.Toast.LENGTH_SHORT).show();
    }

    private void runUserNfcHookScriptAsync(@NonNull JSONObject tagJson) {
        File hook = new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".termux/hooks/on-nfc-tag.sh");
        if (!hook.isFile() || !hook.canExecute()) return;
        new Thread(() -> {
            try {
                File bash = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "bash");
                ProcessBuilder pb = new ProcessBuilder(
                    bash.canExecute() ? bash.getAbsolutePath() : "/system/bin/sh",
                    hook.getAbsolutePath(),
                    tagJson.optString("uid", ""));
                Map<String, String> env = pb.environment();
                env.remove("LD_PRELOAD");
                env.put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
                env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
                env.put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":/system/bin");
                env.put("TERMUX_NFC_UID", tagJson.optString("uid", ""));
                env.put("TERMUX_NFC_TEXT", tagJson.optString("primary_text", ""));
                env.put("TERMUX_NFC_JSON", tagJson.toString());
                pb.start();
            } catch (Throwable ignored) {}
        }, "StudioNfcHook").start();
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Accessible Hardware Features: Torch + Strength + SOS, Live Sensors, Haptics, IR, Telemetry   */
    /* -------------------------------------------------------------------------------------------- */

    private synchronized void initTorchSupport() {
        try {
            CameraManager cm = (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Boolean hasFlash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer lens = cc.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash)) {
                    mTorchCameraId = id;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Integer maxLvl = cc.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
                        if (maxLvl != null && maxLvl > 1) mMaxTorchStrength = maxLvl;
                    }
                    if (lens != null && lens == CameraCharacteristics.LENS_FACING_BACK) break;
                }
            }
            if (mTorchCameraId != null && !mTorchCallbackRegistered) {
                cm.registerTorchCallback(new CameraManager.TorchCallback() {
                    @Override
                    public void onTorchModeChanged(@NonNull String cameraId, boolean enabled) {
                        if (cameraId.equals(mTorchCameraId)) {
                            mTorchEnabled = enabled;
                            notifyListeners(null);
                        }
                    }
                }, mMainHandler);
                mTorchCallbackRegistered = true;
            }
        } catch (Throwable ignored) {}
    }

    public boolean hasTorchHardware() {
        if (mTorchCameraId == null) initTorchSupport();
        return mTorchCameraId != null;
    }

    public boolean isTorchEnabled() {
        return mTorchEnabled;
    }

    public int getMaxTorchStrength() {
        return mMaxTorchStrength;
    }

    public int getCurrentTorchPercent() {
        return mCurrentTorchPercent;
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult setTorchState(boolean enable, int strengthPercent) {
        mTorchPatternRunning.set(false);
        if (mTorchCameraId == null) initTorchSupport();
        String camId = mTorchCameraId;
        if (camId == null) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "No camera flash/torch unit available on this device");
        }
        try {
            CameraManager cm = (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) return new StudioUsbOtgBridge.CommandResult(false, 1, "CameraManager unavailable");
            int pct = Math.max(1, Math.min(100, strengthPercent));
            mCurrentTorchPercent = pct;
            if (!enable) {
                cm.setTorchMode(camId, false);
                mTorchEnabled = false;
                return new StudioUsbOtgBridge.CommandResult(true, 0, "Torch OFF");
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && mMaxTorchStrength > 1) {
                int level = Math.max(1, Math.round((pct / 100f) * mMaxTorchStrength));
                cm.turnOnTorchWithStrengthLevel(camId, level);
                mTorchEnabled = true;
                return new StudioUsbOtgBridge.CommandResult(true, 0,
                    "Torch ON (level " + level + "/" + mMaxTorchStrength + " · " + pct + "%)");
            } else {
                cm.setTorchMode(camId, true);
                mTorchEnabled = true;
                return new StudioUsbOtgBridge.CommandResult(true, 0, "Torch ON");
            }
        } catch (Throwable t) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "Torch error: " + t.getMessage());
        }
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult triggerTorchSosBeacon() {
        if (!hasTorchHardware()) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "No flash/torch hardware available");
        }
        if (!mTorchPatternRunning.compareAndSet(false, true)) {
            mTorchPatternRunning.set(false);
            setTorchState(false, 100);
            return new StudioUsbOtgBridge.CommandResult(true, 0, "Stopped Torch SOS beacon");
        }
        new Thread(() -> {
            int[] durations = {140, 120, 140, 120, 140, 260, 380, 140, 380, 140, 380, 260, 140, 120, 140, 120, 140};
            try {
                CameraManager cm = (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);
                String id = mTorchCameraId;
                if (cm == null || id == null) return;
                for (int i = 0; i < durations.length && mTorchPatternRunning.get(); i++) {
                    boolean on = (i % 2 == 0);
                    cm.setTorchMode(id, on);
                    Thread.sleep(durations[i]);
                }
                cm.setTorchMode(id, false);
            } catch (Throwable ignored) {
            } finally {
                mTorchPatternRunning.set(false);
                mTorchEnabled = false;
                notifyListeners("Finished Torch SOS sequence");
            }
        }, "StudioTorchSOS").start();
        return new StudioUsbOtgBridge.CommandResult(true, 0, "Running Torch SOS Morse beacon (... --- ...)");
    }

    /* --- Haptics --- */

    @NonNull
    public StudioUsbOtgBridge.CommandResult triggerHapticPreset(@NonNull String preset) {
        Vibrator vib = getVibrator();
        if (vib == null || !vib.hasVibrator()) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "No vibrator/haptic motor on device");
        }
        try {
            String p = preset.trim().toLowerCase(Locale.ROOT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                switch (p) {
                    case "tick":
                        vib.vibrate(VibrationEffect.createOneShot(18, 90));
                        break;
                    case "double":
                        vib.vibrate(VibrationEffect.createWaveform(new long[]{0, 28, 65, 38}, new int[]{0, 180, 0, 255}, -1));
                        break;
                    case "heavy":
                        vib.vibrate(VibrationEffect.createOneShot(95, 255));
                        break;
                    case "sos":
                        vib.vibrate(VibrationEffect.createWaveform(
                            new long[]{0, 90, 80, 90, 80, 90, 180, 240, 100, 240, 100, 240, 180, 90, 80, 90, 80, 90}, -1));
                        break;
                    case "click":
                    default:
                        vib.vibrate(VibrationEffect.createOneShot(32, 175));
                        break;
                }
            } else {
                vib.vibrate(35);
            }
            return new StudioUsbOtgBridge.CommandResult(true, 0, "Triggered haptic pattern: " + p);
        } catch (Throwable t) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "Haptics error: " + t.getMessage());
        }
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult triggerCustomVibration(long durationMs, int amplitude) {
        Vibrator vib = getVibrator();
        if (vib == null || !vib.hasVibrator()) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "No vibrator/haptic motor on device");
        }
        long dur = Math.max(10L, Math.min(5000L, durationMs));
        int amp = Math.max(1, Math.min(255, amplitude));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(dur, amp));
            } else {
                vib.vibrate(dur);
            }
            return new StudioUsbOtgBridge.CommandResult(true, 0, "Vibrated " + dur + " ms @ amplitude " + amp);
        } catch (Throwable t) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "Vibrate error: " + t.getMessage());
        }
    }

    @Nullable
    private Vibrator getVibrator() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager vm = (VibratorManager) mContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            return vm != null ? vm.getDefaultVibrator() : null;
        }
        return (Vibrator) mContext.getSystemService(Context.VIBRATOR_SERVICE);
    }

    /* --- Infrared Blaster --- */

    public boolean hasIrEmitter() {
        try {
            ConsumerIrManager ir = (ConsumerIrManager) mContext.getSystemService(Context.CONSUMER_IR_SERVICE);
            return ir != null && ir.hasIrEmitter();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult transmitInfrared(int carrierHz, @NonNull String patternCsv) {
        try {
            ConsumerIrManager ir = (ConsumerIrManager) mContext.getSystemService(Context.CONSUMER_IR_SERVICE);
            if (ir == null || !ir.hasIrEmitter()) {
                return new StudioUsbOtgBridge.CommandResult(false, 1, "This device does not have an IR Blaster emitter");
            }
            String[] parts = patternCsv.split("[,\\s]+");
            List<Integer> pulses = new ArrayList<>();
            for (String p : parts) {
                if (p.trim().isEmpty()) continue;
                int v = Integer.parseInt(p.trim());
                if (v > 0) pulses.add(v);
            }
            if (pulses.isEmpty()) {
                return new StudioUsbOtgBridge.CommandResult(false, 1, "Provide microsecond pulse durations (e.g. 9000,4500,560,560)");
            }
            int[] arr = new int[pulses.size()];
            for (int i = 0; i < pulses.size(); i++) arr[i] = pulses.get(i);
            int hz = carrierHz > 0 ? carrierHz : 38000;
            ir.transmit(hz, arr);
            return new StudioUsbOtgBridge.CommandResult(true, 0,
                "Transmitted IR frame @ " + hz + " Hz (" + arr.length + " pulses)");
        } catch (Throwable t) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "IR transmit error: " + t.getMessage());
        }
    }

    /* --- Live Sensor Stream & Snapshot --- */

    public synchronized void startLiveSensorStreaming() {
        if (mLiveSensorsRegistered) return;
        try {
            SensorManager sm = (SensorManager) mContext.getSystemService(Context.SENSOR_SERVICE);
            if (sm == null) return;
            int[] watched = new int[]{
                Sensor.TYPE_ACCELEROMETER,
                Sensor.TYPE_GYROSCOPE,
                Sensor.TYPE_MAGNETIC_FIELD,
                Sensor.TYPE_LIGHT,
                Sensor.TYPE_PRESSURE,
                Sensor.TYPE_PROXIMITY,
                Sensor.TYPE_STEP_COUNTER,
                Sensor.TYPE_AMBIENT_TEMPERATURE,
                Sensor.TYPE_RELATIVE_HUMIDITY
            };
            for (int type : watched) {
                Sensor s = sm.getDefaultSensor(type);
                if (s != null) {
                    sm.registerListener(mSensorListener, s, SensorManager.SENSOR_DELAY_UI);
                }
            }
            mLiveSensorsRegistered = true;
        } catch (Throwable ignored) {}
    }

    public synchronized void stopLiveSensorStreaming() {
        if (!mLiveSensorsRegistered) return;
        try {
            SensorManager sm = (SensorManager) mContext.getSystemService(Context.SENSOR_SERVICE);
            if (sm != null) sm.unregisterListener(mSensorListener);
        } catch (Throwable ignored) {
        } finally {
            mLiveSensorsRegistered = false;
        }
    }

    @NonNull
    public Map<String, String> getFormattedLiveSensorReadings() {
        Map<String, String> out = new LinkedHashMap<>();
        putVec3(out, "Accelerometer", Sensor.TYPE_ACCELEROMETER, "m/s²");
        putVec3(out, "Gyroscope", Sensor.TYPE_GYROSCOPE, "rad/s");
        putVec3(out, "Magnetometer", Sensor.TYPE_MAGNETIC_FIELD, "µT");
        putScalar(out, "Ambient Light", Sensor.TYPE_LIGHT, "lx");
        putScalar(out, "Barometer", Sensor.TYPE_PRESSURE, "hPa");
        putScalar(out, "Proximity", Sensor.TYPE_PROXIMITY, "cm");
        putScalar(out, "Step Counter", Sensor.TYPE_STEP_COUNTER, "steps");
        putScalar(out, "Ambient Temp", Sensor.TYPE_AMBIENT_TEMPERATURE, "°C");
        return out;
    }

    private static boolean isPlausibleSensorValue(float val) {
        return Float.isFinite(val) && Math.abs(val) < 1_000_000f;
    }

    private void putVec3(@NonNull Map<String, String> map, @NonNull String label, int type, @NonNull String unit) {
        float[] v = mLiveSensorValues.get(type);
        if (v != null && v.length >= 3
            && isPlausibleSensorValue(v[0]) && isPlausibleSensorValue(v[1]) && isPlausibleSensorValue(v[2])) {
            map.put(label, String.format(Locale.US, "X %.2f · Y %.2f · Z %.2f %s", v[0], v[1], v[2], unit));
        }
    }

    private void putScalar(@NonNull Map<String, String> map, @NonNull String label, int type, @NonNull String unit) {
        float[] v = mLiveSensorValues.get(type);
        if (v != null && v.length >= 1 && isPlausibleSensorValue(v[0])) {
            map.put(label, String.format(Locale.US, "%.2f %s", v[0], unit));
        }
    }

    @NonNull
    public JSONObject sampleSensorsJsonBlocking(long waitMs) {
        boolean wasRunning = mLiveSensorsRegistered;
        startLiveSensorStreaming();
        try {
            Thread.sleep(Math.max(120L, Math.min(1500L, waitMs)));
        } catch (InterruptedException ignored) {}
        JSONObject out = new JSONObject();
        try {
            SensorManager sm = (SensorManager) mContext.getSystemService(Context.SENSOR_SERVICE);
            out.put("total_hardware_sensors", sm != null ? sm.getSensorList(Sensor.TYPE_ALL).size() : 0);
            JSONObject readings = new JSONObject();
            for (Map.Entry<String, String> e : getFormattedLiveSensorReadings().entrySet()) {
                readings.put(e.getKey(), e.getValue());
            }
            out.put("readings", readings);
        } catch (Throwable ignored) {}
        if (!wasRunning) stopLiveSensorStreaming();
        return out;
    }

    @NonNull
    public JSONObject getFullHardwareStatusJson() {
        JSONObject out = new JSONObject();
        try {
            out.put("device", Build.MANUFACTURER + " " + Build.MODEL + " (SDK " + Build.VERSION.SDK_INT + ")");
            out.put("nfc", new JSONObject()
                .put("supported", hasNfcHardware())
                .put("enabled", isNfcEnabled())
                .put("reader_mode_active", mReaderModeActive)
                .put("task_rule_count", listTaskRules().size())
                .put("last_tag", mLastTagJson != null ? mLastTagJson : JSONObject.NULL));

            out.put("torch", new JSONObject()
                .put("supported", hasTorchHardware())
                .put("enabled", mTorchEnabled)
                .put("max_strength_level", mMaxTorchStrength)
                .put("strength_percent", mCurrentTorchPercent));

            out.put("ir_emitter", hasIrEmitter());
            Vibrator vib = getVibrator();
            out.put("vibrator", vib != null && vib.hasVibrator());

            Intent batt = mContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int lvl = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int tempTenths = batt.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                int mv = batt.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
                out.put("battery", new JSONObject()
                    .put("percent", scale > 0 ? (lvl * 100 / scale) : lvl)
                    .put("temp_c", tempTenths / 10.0)
                    .put("voltage_v", mv / 1000.0));
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                PowerManager pm = (PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
                if (pm != null) out.put("thermal_status", decodeThermalStatus(pm.getCurrentThermalStatus()));
            }

            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                out.put("audio_ringer_mode", am.getRingerMode());
                out.put("media_volume", am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    @NonNull
    public static String decodeThermalStatus(int status) {
        switch (status) {
            case PowerManager.THERMAL_STATUS_NONE: return "Nominal (Cool)";
            case PowerManager.THERMAL_STATUS_LIGHT: return "Light Warmth";
            case PowerManager.THERMAL_STATUS_MODERATE: return "Moderate";
            case PowerManager.THERMAL_STATUS_SEVERE: return "Severe Throttling";
            case PowerManager.THERMAL_STATUS_CRITICAL: return "Critical";
            case PowerManager.THERMAL_STATUS_EMERGENCY: return "Emergency";
            default: return "Status " + status;
        }
    }

    /* -------------------------------------------------------------------------------------------- */
    /* CLI Bridge Dispatchers (`nfc-bridge` & `hw-bridge`)                                          */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public StudioUsbOtgBridge.CommandResult handleNfcBridgeCli(@NonNull List<String> args, @Nullable Activity fgActivity) {
        String sub = args.isEmpty() ? "status" : args.get(0).toLowerCase(Locale.ROOT);
        try {
            switch (sub) {
                case "status": {
                    JSONObject o = new JSONObject()
                        .put("nfc_supported", hasNfcHardware())
                        .put("nfc_enabled", isNfcEnabled())
                        .put("reader_mode_active", mReaderModeActive)
                        .put("pending_action", mPendingAction != null ? mPendingAction.description : "")
                        .put("task_rules", listTaskRules().size())
                        .put("last_tag", mLastTagJson != null ? mLastTagJson : JSONObject.NULL);
                    return new StudioUsbOtgBridge.CommandResult(true, 0, o.toString(2));
                }
                case "read":
                case "last": {
                    if (mLastTagJson != null) {
                        return new StudioUsbOtgBridge.CommandResult(true, 0, mLastTagJson.toString(2));
                    }
                    // Wait up to 12 seconds if a foreground reader is open
                    CountDownLatch latch = new CountDownLatch(1);
                    Listener temp = ev -> {
                        if (mLastTagJson != null) latch.countDown();
                    };
                    addListener(temp);
                    try {
                        latch.await(12, TimeUnit.SECONDS);
                    } finally {
                        removeListener(temp);
                    }
                    if (mLastTagJson != null) {
                        return new StudioUsbOtgBridge.CommandResult(true, 0, mLastTagJson.toString(2));
                    }
                    return new StudioUsbOtgBridge.CommandResult(false, 1,
                        "No NFC tag scanned yet. Hold an NFC tag to the device back while Termux Studio is visible.");
                }
                case "write-text": {
                    if (args.size() < 2) return new StudioUsbOtgBridge.CommandResult(false, 1, "Usage: nfc-bridge write-text <text>");
                    String text = joinFrom(args, 1);
                    return queueOrExecuteTextWrite(text);
                }
                case "write-uri": {
                    if (args.size() < 2) return new StudioUsbOtgBridge.CommandResult(false, 1, "Usage: nfc-bridge write-uri <url>");
                    return queueOrExecuteUriWrite(args.get(1));
                }
                case "write-mime": {
                    if (args.size() < 3) return new StudioUsbOtgBridge.CommandResult(false, 1, "Usage: nfc-bridge write-mime <mime> <data>");
                    return queueOrExecuteMimeWrite(args.get(1), joinFrom(args, 2));
                }
                case "write-task": {
                    if (args.size() < 3) return new StudioUsbOtgBridge.CommandResult(false, 1, "Usage: nfc-bridge write-task <label> <command>");
                    return queueOrExecuteTaskTagWrite(args.get(1), joinFrom(args, 2));
                }
                case "erase":
                case "format":
                    return queueOrExecuteEraseTag();
                case "lock":
                    return queueOrExecuteLockReadOnly();
                case "transceive":
                case "apdu": {
                    if (args.size() < 2) return new StudioUsbOtgBridge.CommandResult(false, 1, "Usage: nfc-bridge transceive <hexBytes>");
                    return queueOrExecuteRawTransceive(joinFrom(args, 1));
                }
                case "tasks": {
                    JSONArray arr = new JSONArray();
                    for (NfcTaskRule r : listTaskRules()) arr.put(r.toJson());
                    return new StudioUsbOtgBridge.CommandResult(true, 0, arr.toString(2));
                }
                case "bind-task": {
                    if (args.size() < 4) {
                        return new StudioUsbOtgBridge.CommandResult(false, 1,
                            "Usage: nfc-bridge bind-task <uidHex|*> <label> <command>");
                    }
                    NfcTaskRule r = new NfcTaskRule(args.get(1), args.get(2), joinFrom(args, 3), true);
                    upsertTaskRule(r);
                    return new StudioUsbOtgBridge.CommandResult(true, 0, "Bound NFC UID " + r.uidHex + " -> " + r.command);
                }
                case "unbind-task": {
                    if (args.size() < 2) return new StudioUsbOtgBridge.CommandResult(false, 1, "Usage: nfc-bridge unbind-task <uidHex>");
                    boolean ok = removeTaskRule(args.get(1));
                    return new StudioUsbOtgBridge.CommandResult(ok, ok ? 0 : 1, ok ? "Removed task rule" : "No matching UID rule");
                }
                case "cancel":
                    clearPendingAction();
                    return new StudioUsbOtgBridge.CommandResult(true, 0, "Cleared pending NFC tag operation");
                case "ui":
                    if (fgActivity == null || fgActivity.isFinishing()) {
                        return new StudioUsbOtgBridge.CommandResult(false, 1, "Foreground Termux Studio window required");
                    }
                    fgActivity.runOnUiThread(() -> StudioHardwareSuiteDialog.show(fgActivity));
                    return new StudioUsbOtgBridge.CommandResult(true, 0, "Opened NFC & Hardware Suite");
                default:
                    return new StudioUsbOtgBridge.CommandResult(false, 1, "Unknown nfc-bridge subcommand '" + sub + "'");
            }
        } catch (Throwable t) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "nfc-bridge error: " + t.getMessage());
        }
    }

    @NonNull
    public StudioUsbOtgBridge.CommandResult handleHardwareBridgeCli(@NonNull List<String> args, @Nullable Activity fgActivity) {
        String sub = args.isEmpty() ? "status" : args.get(0).toLowerCase(Locale.ROOT);
        try {
            switch (sub) {
                case "status":
                    return new StudioUsbOtgBridge.CommandResult(true, 0, getFullHardwareStatusJson().toString(2));
                case "sensors":
                    return new StudioUsbOtgBridge.CommandResult(true, 0, sampleSensorsJsonBlocking(280).toString(2));
                case "torch": {
                    String mode = args.size() > 1 ? args.get(1).toLowerCase(Locale.ROOT) : "toggle";
                    int pct = args.size() > 2 ? StudioUsbOtgBridge.parseIntFlex(args.get(2), 100) : mCurrentTorchPercent;
                    if ("sos".equals(mode)) return triggerTorchSosBeacon();
                    boolean on = "on".equals(mode) || ("toggle".equals(mode) && !mTorchEnabled);
                    return setTorchState(on, pct);
                }
                case "vibrate":
                case "haptic": {
                    if (args.size() > 1 && args.get(1).matches("^[a-zA-Z]+$")) {
                        return triggerHapticPreset(args.get(1));
                    }
                    long ms = args.size() > 1 ? StudioUsbOtgBridge.parseIntFlex(args.get(1), 60) : 60;
                    int amp = args.size() > 2 ? StudioUsbOtgBridge.parseIntFlex(args.get(2), 200) : 200;
                    return triggerCustomVibration(ms, amp);
                }
                case "ir": {
                    if (args.size() < 3) {
                        return new StudioUsbOtgBridge.CommandResult(false, 1, "Usage: hw-bridge ir <carrierHz> <pulseMicrosCsv>");
                    }
                    int hz = StudioUsbOtgBridge.parseIntFlex(args.get(1), 38000);
                    return transmitInfrared(hz, joinFrom(args, 2));
                }
                case "ui":
                    if (fgActivity == null || fgActivity.isFinishing()) {
                        return new StudioUsbOtgBridge.CommandResult(false, 1, "Foreground Termux Studio window required");
                    }
                    fgActivity.runOnUiThread(() -> StudioHardwareSuiteDialog.show(fgActivity));
                    return new StudioUsbOtgBridge.CommandResult(true, 0, "Opened NFC & Hardware Suite");
                default:
                    return new StudioUsbOtgBridge.CommandResult(false, 1, "Unknown hw-bridge subcommand '" + sub + "'");
            }
        } catch (Throwable t) {
            return new StudioUsbOtgBridge.CommandResult(false, 1, "hw-bridge error: " + t.getMessage());
        }
    }

    @NonNull
    private static String joinFrom(@NonNull List<String> list, int start) {
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < list.size(); i++) {
            if (i > start) sb.append(' ');
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}
