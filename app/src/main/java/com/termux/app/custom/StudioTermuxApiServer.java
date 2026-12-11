package com.termux.app.custom;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.DownloadManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.TimePickerDialog;
import android.app.WallpaperManager;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.ConsumerIrManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.usb.UsbDevice;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.service.notification.StatusBarNotification;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.telephony.CellInfo;
import android.telephony.CellInfoCdma;
import android.telephony.CellInfoGsm;
import android.telephony.CellInfoLte;
import android.telephony.CellInfoNr;
import android.telephony.CellInfoWcdma;
import android.telephony.TelephonyManager;
import android.text.InputType;
import android.util.Base64;
import android.util.Size;
import android.util.SizeF;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.fragment.app.FragmentActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import com.termux.R;
import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.command.ExecutionCommand.Runner;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Built-in native Termux:API server inside {@code com.termux}.
 * <p>
 * Listens on {@code 127.0.0.1:<ephemeral>} (port saved to {@code $PREFIX/tmp/.termux_api_port},
 * authenticated with {@code $PREFIX/tmp/.studio_bridge_token}) and handles requests from
 * {@code $PREFIX/libexec/termux-api} so every official {@code termux-*} CLI command works natively
 * without installing a separate Termux:API APK.
 */
public final class StudioTermuxApiServer {

    private static final String LOG_TAG = "StudioTermuxApiServer";
    static final String PORT_FILE_NAME = ".termux_api_port";
    private static final String DEFAULT_NOTIF_CHANNEL_ID = "termux_api_default";

    private final Context mContext;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    @Nullable private ServerSocket mServer;
    @Nullable private ExecutorService mWorkers;

    // Stateful singleton media/recording controllers across CLI invocations
    @Nullable private MediaPlayer mMediaPlayer;
    @Nullable private String mMediaTrack;
    @Nullable private MediaRecorder mMicRecorder;
    @Nullable private String mMicRecordFile;
    private final Object mMediaLock = new Object();

    public StudioTermuxApiServer(@NonNull Context context) {
        mContext = context.getApplicationContext();
    }

    public synchronized int start() throws IOException {
        if (mServer != null && !mServer.isClosed()) return mServer.getLocalPort();

        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
        mServer = server;
        mWorkers = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "StudioTermuxApi-worker");
            t.setDaemon(true);
            return t;
        });

        Thread accept = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    ExecutorService pool = mWorkers;
                    if (pool != null && !pool.isShutdown()) {
                        pool.execute(() -> handleClient(socket));
                    } else {
                        socket.close();
                    }
                } catch (IOException e) {
                    if (!server.isClosed()) Logger.logWarn(LOG_TAG, "accept failed: " + e.getMessage());
                }
            }
        }, "StudioTermuxApi-accept");
        accept.setDaemon(true);
        accept.start();
        Logger.logInfo(LOG_TAG, "Built-in Termux:API server listening on 127.0.0.1:" + server.getLocalPort());
        return server.getLocalPort();
    }

    public synchronized int getPort() {
        return mServer != null && !mServer.isClosed() ? mServer.getLocalPort() : -1;
    }

    public synchronized boolean isRunning() {
        return mServer != null && !mServer.isClosed();
    }

    public synchronized void stop() {
        if (mServer != null) {
            try { mServer.close(); } catch (IOException ignored) {}
            mServer = null;
        }
        if (mWorkers != null) {
            mWorkers.shutdownNow();
            mWorkers = null;
        }
        synchronized (mMediaLock) {
            releaseMediaPlayerLocked();
            stopMicRecorderLocked();
        }
    }

    private static final class ApiRequest {
        final String method;
        final Map<String, String> strings = new HashMap<>();
        final Map<String, Integer> ints = new HashMap<>();
        final Map<String, Long> longs = new HashMap<>();
        final Map<String, Float> floats = new HashMap<>();
        final Map<String, Boolean> bools = new HashMap<>();
        final Map<String, String[]> stringArrays = new HashMap<>();
        final Map<String, int[]> intArrays = new HashMap<>();
        final List<String> positional = new ArrayList<>();
        @Nullable String action;
        @Nullable String data;
        byte[] stdin = new byte[0];

        ApiRequest(@NonNull String method) {
            this.method = method;
        }

        @Nullable String getString(String key) { return strings.get(key); }
        @NonNull String getString(String key, String def) {
            String v = strings.get(key);
            return v != null ? v : def;
        }
        int getInt(String key, int def) {
            Integer v = ints.get(key);
            if (v != null) return v;
            String s = strings.get(key);
            if (s != null) { try { return Integer.parseInt(s.trim()); } catch (Throwable ignored) {} }
            return def;
        }
        long getLong(String key, long def) {
            Long v = longs.get(key);
            if (v != null) return v;
            Integer iv = ints.get(key);
            if (iv != null) return iv;
            String s = strings.get(key);
            if (s != null) { try { return Long.parseLong(s.trim()); } catch (Throwable ignored) {} }
            return def;
        }
        float getFloat(String key, float def) {
            Float v = floats.get(key);
            if (v != null) return v;
            String s = strings.get(key);
            if (s != null) { try { return Float.parseFloat(s.trim()); } catch (Throwable ignored) {} }
            return def;
        }
        boolean getBool(String key, boolean def) {
            Boolean v = bools.get(key);
            if (v != null) return v;
            String s = strings.get(key);
            if (s != null) return "true".equalsIgnoreCase(s.trim()) || "1".equals(s.trim());
            return def;
        }
        @NonNull String stdinText() {
            return new String(stdin, StandardCharsets.UTF_8);
        }
    }

    private static final class ApiResponse {
        byte[] stdout = new byte[0];
        byte[] stderr = new byte[0];
        int exitCode = 0;

        static ApiResponse ok(@NonNull String text) {
            ApiResponse r = new ApiResponse();
            r.stdout = text.getBytes(StandardCharsets.UTF_8);
            return r;
        }

        static ApiResponse okBytes(@NonNull byte[] bytes) {
            ApiResponse r = new ApiResponse();
            r.stdout = bytes;
            return r;
        }

        static ApiResponse okJson(@NonNull JSONObject obj) throws Exception {
            return ok(obj.toString(2) + "\n");
        }

        static ApiResponse okJson(@NonNull JSONArray arr) throws Exception {
            return ok(arr.toString(2) + "\n");
        }

        static ApiResponse err(@NonNull String message) {
            ApiResponse r = new ApiResponse();
            r.stderr = (message.endsWith("\n") ? message : message + "\n").getBytes(StandardCharsets.UTF_8);
            r.exitCode = 1;
            return r;
        }
    }

    private void handleClient(@NonNull Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(30_000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            String auth = StudioBridgeSupport.readLine(in, 4096);
            if (auth == null || !auth.startsWith("AUTH ") || !StudioBridgeSupport.tokenMatches(auth.substring(5))) {
                StudioBridgeSupport.writeLine(out, "ERR authentication failed");
                return;
            }

            String methodLine = StudioBridgeSupport.readLine(in, 4096);
            if (methodLine == null || !methodLine.startsWith("METHOD ")) {
                StudioBridgeSupport.writeLine(out, "ERR missing METHOD");
                return;
            }
            String method = methodLine.substring(7).trim();

            List<String> rawArgs = new ArrayList<>();
            byte[] stdinBytes = new byte[0];
            String line;
            while ((line = StudioBridgeSupport.readLine(in, 8 * 1024 * 1024)) != null) {
                if ("RUN".equals(line)) break;
                if (line.startsWith("ARG ")) {
                    rawArgs.add(StudioBridgeSupport.decodeBase64(line.substring(4).trim()));
                } else if (line.startsWith("STDIN_B64 ")) {
                    stdinBytes = Base64.decode(line.substring(10).trim(), Base64.DEFAULT);
                }
            }

            ApiRequest req = parseRequest(method, rawArgs, stdinBytes);
            socket.setSoTimeout(0);
            ApiResponse resp = dispatch(req);

            if (resp.stdout.length > 0) {
                StudioBridgeSupport.writeLine(out, "STDOUT_B64 " + Base64.encodeToString(resp.stdout, Base64.NO_WRAP));
            }
            if (resp.stderr.length > 0) {
                StudioBridgeSupport.writeLine(out, "STDERR_B64 " + Base64.encodeToString(resp.stderr, Base64.NO_WRAP));
            }
            StudioBridgeSupport.writeLine(out, "EXIT " + resp.exitCode);
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "API client error: " + t.getMessage());
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    @NonNull
    private static ApiRequest parseRequest(@NonNull String method, @NonNull List<String> args, @NonNull byte[] stdin) {
        ApiRequest req = new ApiRequest(method);
        req.stdin = stdin;
        int i = 0;
        while (i < args.size()) {
            String tok = args.get(i);
            if (("--es".equals(tok) || "-e".equals(tok)) && i + 2 < args.size()) {
                req.strings.put(args.get(i + 1), args.get(i + 2));
                i += 3;
            } else if ("--ei".equals(tok) && i + 2 < args.size()) {
                try { req.ints.put(args.get(i + 1), Integer.parseInt(args.get(i + 2))); } catch (Throwable ignored) {}
                req.strings.put(args.get(i + 1), args.get(i + 2));
                i += 3;
            } else if ("--el".equals(tok) && i + 2 < args.size()) {
                try { req.longs.put(args.get(i + 1), Long.parseLong(args.get(i + 2))); } catch (Throwable ignored) {}
                req.strings.put(args.get(i + 1), args.get(i + 2));
                i += 3;
            } else if ("--ef".equals(tok) && i + 2 < args.size()) {
                try { req.floats.put(args.get(i + 1), Float.parseFloat(args.get(i + 2))); } catch (Throwable ignored) {}
                req.strings.put(args.get(i + 1), args.get(i + 2));
                i += 3;
            } else if ("--ez".equals(tok) && i + 2 < args.size()) {
                boolean b = "true".equalsIgnoreCase(args.get(i + 2)) || "1".equals(args.get(i + 2));
                req.bools.put(args.get(i + 1), b);
                req.strings.put(args.get(i + 1), args.get(i + 2));
                i += 3;
            } else if ("--esa".equals(tok) && i + 2 < args.size()) {
                String val = args.get(i + 2);
                req.stringArrays.put(args.get(i + 1), val.split(","));
                req.strings.put(args.get(i + 1), val);
                i += 3;
            } else if ("--eia".equals(tok) && i + 2 < args.size()) {
                String[] parts = args.get(i + 2).split(",");
                int[] arr = new int[parts.length];
                for (int k = 0; k < parts.length; k++) {
                    try { arr[k] = Integer.parseInt(parts[k].trim()); } catch (Throwable ignored) {}
                }
                req.intArrays.put(args.get(i + 1), arr);
                i += 3;
            } else if ("-a".equals(tok) && i + 1 < args.size()) {
                req.action = args.get(i + 1);
                i += 2;
            } else if ("-d".equals(tok) && i + 1 < args.size()) {
                req.data = args.get(i + 1);
                i += 2;
            } else if (tok.startsWith("--") && i + 1 < args.size() && !args.get(i + 1).startsWith("-")) {
                req.strings.put(tok.substring(2), args.get(i + 1));
                i += 2;
            } else {
                req.positional.add(tok);
                i++;
            }
        }
        return req;
    }

    @NonNull
    private ApiResponse dispatch(@NonNull ApiRequest req) {
        try {
            switch (req.method) {
                case "Status":
                case "Ping":
                    return handleStatus();
                case "BatteryStatus":
                    return handleBatteryStatus();
                case "Clipboard":
                    return handleClipboard(req);
                case "Toast":
                    return handleToast(req);
                case "Vibrate":
                    return handleVibrate(req);
                case "Torch":
                    return handleTorch(req);
                case "Volume":
                    return handleVolume(req);
                case "Brightness":
                    return handleBrightness(req);
                case "AudioInfo":
                    return handleAudioInfo();
                case "WifiConnectionInfo":
                    return handleWifiConnectionInfo();
                case "WifiScanInfo":
                    return handleWifiScanInfo();
                case "WifiEnable":
                    return handleWifiEnable(req);
                case "Notification":
                    return handleNotification(req);
                case "NotificationRemove":
                    return handleNotificationRemove(req);
                case "NotificationList":
                    return handleNotificationList();
                case "NotificationChannel":
                    return handleNotificationChannel(req);
                case "Location":
                    return handleLocation(req);
                case "Sensor":
                    return handleSensor(req);
                case "CameraInfo":
                    return handleCameraInfo();
                case "CameraPhoto":
                    return handleCameraPhoto(req);
                case "TextToSpeech":
                    return handleTextToSpeech(req);
                case "TelephonyDeviceInfo":
                    return handleTelephonyDeviceInfo();
                case "TelephonyCellInfo":
                    return handleTelephonyCellInfo();
                case "TelephonyCall":
                    return handleTelephonyCall(req);
                case "ContactList":
                    return handleContactList();
                case "SmsList":
                case "SmsInbox":
                    return handleSmsList(req);
                case "CallLog":
                    return handleCallLog(req);
                case "MediaPlayer":
                    return handleMediaPlayer(req);
                case "MediaScanner":
                    return handleMediaScanner(req);
                case "MicRecorder":
                    return handleMicRecorder(req);
                case "Download":
                    return handleDownload(req);
                case "Wallpaper":
                    return handleWallpaper(req);
                case "Share":
                    return handleShare(req);
                case "InfraredFrequencies":
                    return handleInfraredFrequencies();
                case "InfraredTransmit":
                    return handleInfraredTransmit(req);
                case "Usb":
                    return handleUsb(req);
                case "Fingerprint":
                    return handleFingerprint();
                case "Dialog":
                    return handleDialog(req);
                case "SAF":
                    return handleSaf(req);
                case "Keystore":
                    return handleKeystore(req);
                case "JobScheduler":
                    return handleJobScheduler(req);
                case "SpeechToText":
                    return handleSpeechToText(req);
                case "StorageGet":
                    return handleStorageGet(req);
                default:
                    return ApiResponse.err("Unsupported Termux:API method: " + req.method);
            }
        } catch (SecurityException se) {
            return ApiResponse.err("Permission denied for " + req.method + ": " + se.getMessage()
                + " (grant via Settings -> Quickstart Permissions or Native Authority Dashboard)");
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "API method " + req.method + " failed: " + t.getMessage());
            return ApiResponse.err(req.method + " failed: " + t.getMessage());
        }
    }

    /* ------------------------------------------------------------------------ */
    /* Individual Native Termux:API Handlers                                    */
    /* ------------------------------------------------------------------------ */

    private ApiResponse handleStatus() throws Exception {
        JSONObject j = new JSONObject();
        j.put("status", "ok");
        j.put("engine", "Termux Studio Built-in Native Termux:API");
        j.put("package", mContext.getPackageName());
        j.put("sdk", Build.VERSION.SDK_INT);
        return ApiResponse.okJson(j);
    }

    private ApiResponse handleBatteryStatus() throws Exception {
        Intent battery = mContext.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery == null) return ApiResponse.err("Unable to read battery intent");

        int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int pct = scale > 0 ? Math.round((level * 100f) / scale) : level;
        int tempTenths = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        int healthCode = battery.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN);
        int pluggedCode = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int statusCode = battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);

        String health;
        switch (healthCode) {
            case BatteryManager.BATTERY_HEALTH_COLD: health = "COLD"; break;
            case BatteryManager.BATTERY_HEALTH_DEAD: health = "DEAD"; break;
            case BatteryManager.BATTERY_HEALTH_GOOD: health = "GOOD"; break;
            case BatteryManager.BATTERY_HEALTH_OVERHEAT: health = "OVERHEAT"; break;
            case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: health = "OVER_VOLTAGE"; break;
            case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE: health = "UNSPECIFIED_FAILURE"; break;
            default: health = "UNKNOWN"; break;
        }
        String plugged;
        switch (pluggedCode) {
            case 0: plugged = "UNPLUGGED"; break;
            case BatteryManager.BATTERY_PLUGGED_AC: plugged = "PLUGGED_AC"; break;
            case BatteryManager.BATTERY_PLUGGED_USB: plugged = "PLUGGED_USB"; break;
            case BatteryManager.BATTERY_PLUGGED_WIRELESS: plugged = "PLUGGED_WIRELESS"; break;
            default: plugged = "PLUGGED_" + pluggedCode; break;
        }
        String status;
        switch (statusCode) {
            case BatteryManager.BATTERY_STATUS_CHARGING: status = "CHARGING"; break;
            case BatteryManager.BATTERY_STATUS_DISCHARGING: status = "DISCHARGING"; break;
            case BatteryManager.BATTERY_STATUS_FULL: status = "FULL"; break;
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING: status = "NOT_CHARGING"; break;
            default: status = "UNKNOWN"; break;
        }

        BatteryManager bm = (BatteryManager) mContext.getSystemService(Context.BATTERY_SERVICE);
        int currentNow = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) : 0;

        JSONObject j = new JSONObject();
        j.put("health", health);
        j.put("percentage", pct);
        j.put("plugged", plugged);
        j.put("status", status);
        j.put("temperature", tempTenths / 10.0);
        j.put("current", currentNow);
        return ApiResponse.okJson(j);
    }

    private ApiResponse handleClipboard(@NonNull ApiRequest req) {
        boolean set = req.getBool("set", false);
        AtomicReference<String> result = new AtomicReference<>("");
        CountDownLatch latch = new CountDownLatch(1);
        mMainHandler.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) mContext.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    if (set) {
                        StudioClipboardManager.copyToClipboard(mContext, "Termux", req.stdinText(), false);
                    } else if (cm.hasPrimaryClip()) {
                        ClipData clip = cm.getPrimaryClip();
                        if (clip != null && clip.getItemCount() > 0) {
                            CharSequence cs = clip.getItemAt(0).coerceToText(mContext);
                            if (cs != null) result.set(cs.toString());
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(4, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return ApiResponse.ok(result.get());
    }

    private ApiResponse handleToast(@NonNull ApiRequest req) {
        String text = req.stdinText().trim();
        if (text.isEmpty() && !req.positional.isEmpty()) {
            text = String.join(" ", req.positional);
        }
        final String finalText = text;
        final int duration = req.getBool("short", false) ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG;
        final String gravityStr = req.getString("gravity", "bottom").toLowerCase(Locale.ROOT);

        mMainHandler.post(() -> {
            Toast toast = Toast.makeText(mContext, finalText, duration);
            if ("top".equals(gravityStr)) {
                toast.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, 140);
            } else if ("middle".equals(gravityStr)) {
                toast.setGravity(Gravity.CENTER, 0, 0);
            }
            toast.show();
        });
        return ApiResponse.ok("");
    }

    private ApiResponse handleVibrate(@NonNull ApiRequest req) {
        int durationMs = Math.max(1, Math.min(req.getInt("duration_ms", 1000), 30_000));
        boolean force = req.getBool("force", false);
        AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
        if (!force && am != null && am.getRingerMode() == AudioManager.RINGER_MODE_SILENT) {
            return ApiResponse.ok("");
        }
        Vibrator vibrator = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager vm = (VibratorManager) mContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            if (vm != null) vibrator = vm.getDefaultVibrator();
        } else {
            //noinspection deprecation
            vibrator = (Vibrator) mContext.getSystemService(Context.VIBRATOR_SERVICE);
        }
        if (vibrator != null && vibrator.hasVibrator()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .build();
                //noinspection deprecation
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE), attrs);
            } else {
                //noinspection deprecation
                vibrator.vibrate(durationMs);
            }
        }
        return ApiResponse.ok("");
    }

    private ApiResponse handleTorch(@NonNull ApiRequest req) throws Exception {
        boolean enabled = req.getBool("enabled", false);
        CameraManager cm = (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return ApiResponse.err("CameraManager unavailable");
        String torchId = null;
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics cc = cm.getCameraCharacteristics(id);
            Boolean hasFlash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
            if (Boolean.TRUE.equals(hasFlash)) {
                torchId = id;
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) break;
            }
        }
        if (torchId == null) return ApiResponse.err("No camera flash/torch found on device");
        cm.setTorchMode(torchId, enabled);
        return ApiResponse.ok("");
    }

    private ApiResponse handleVolume(@NonNull ApiRequest req) throws Exception {
        AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return ApiResponse.err("AudioManager unavailable");

        String streamName = req.getString("stream");
        if (streamName == null) {
            List<int[]> streams = new ArrayList<>(java.util.Arrays.asList(
                new int[]{AudioManager.STREAM_VOICE_CALL, 0},
                new int[]{AudioManager.STREAM_SYSTEM, 1},
                new int[]{AudioManager.STREAM_RING, 2},
                new int[]{AudioManager.STREAM_MUSIC, 3},
                new int[]{AudioManager.STREAM_ALARM, 4},
                new int[]{AudioManager.STREAM_NOTIFICATION, 5}
            ));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                streams.add(new int[]{AudioManager.STREAM_ACCESSIBILITY, 6});
            }
            String[] names = {"call", "system", "ring", "music", "alarm", "notification", "accessibility"};
            JSONArray arr = new JSONArray();
            for (int[] s : streams) {
                JSONObject o = new JSONObject();
                o.put("stream", names[s[1]]);
                o.put("volume", am.getStreamVolume(s[0]));
                o.put("max_volume", am.getStreamMaxVolume(s[0]));
                arr.put(o);
            }
            return ApiResponse.okJson(arr);
        }

        int stream = resolveAudioStream(streamName);
        if (stream == Integer.MIN_VALUE) return ApiResponse.err("Unknown audio stream: " + streamName);
        int vol = req.getInt("volume", am.getStreamVolume(stream));
        int max = am.getStreamMaxVolume(stream);
        vol = Math.max(0, Math.min(vol, max));
        am.setStreamVolume(stream, vol, 0);
        return ApiResponse.ok("");
    }

    private static int resolveAudioStream(@NonNull String name) {
        switch (name.toLowerCase(Locale.ROOT)) {
            case "call": case "voice_call": return AudioManager.STREAM_VOICE_CALL;
            case "system": return AudioManager.STREAM_SYSTEM;
            case "ring": return AudioManager.STREAM_RING;
            case "music": return AudioManager.STREAM_MUSIC;
            case "alarm": return AudioManager.STREAM_ALARM;
            case "notification": return AudioManager.STREAM_NOTIFICATION;
            case "accessibility":
                return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? AudioManager.STREAM_ACCESSIBILITY
                    : Integer.MIN_VALUE;
            default: return Integer.MIN_VALUE;
        }
    }

    private ApiResponse handleBrightness(@NonNull ApiRequest req) {
        boolean auto = req.getBool("auto", false);
        ContentResolver cr = mContext.getContentResolver();
        if (auto) {
            boolean ok = StudioSystemBridge.putSettingSelfHealing(mContext, "system",
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                String.valueOf(Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC));
            return ok ? ApiResponse.ok("") : ApiResponse.err("WRITE_SETTINGS permission required");
        }
        int brightness = Math.max(0, Math.min(req.getInt("brightness", 128), 255));
        StudioSystemBridge.putSettingSelfHealing(mContext, "system",
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            String.valueOf(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL));
        boolean ok = StudioSystemBridge.putSettingSelfHealing(mContext, "system",
            Settings.System.SCREEN_BRIGHTNESS, String.valueOf(brightness));
        if (!ok) {
            try {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, brightness);
                ok = true;
            } catch (Throwable ignored) {}
        }
        return ok ? ApiResponse.ok("") : ApiResponse.err("WRITE_SETTINGS permission required");
    }

    private ApiResponse handleAudioInfo() throws Exception {
        AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return ApiResponse.err("AudioManager unavailable");
        JSONObject j = new JSONObject();
        j.put("PROPERTY_OUTPUT_SAMPLE_RATE", am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE));
        j.put("PROPERTY_OUTPUT_FRAMES_PER_BUFFER", am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER));
        //noinspection deprecation
        j.put("BLUETOOTH_A2DP_IS_ON", am.isBluetoothA2dpOn());
        //noinspection deprecation
        j.put("WIREDHEADSET_IS_CONNECTED", am.isWiredHeadsetOn());
        j.put("SPEAKERPHONE_IS_ON", am.isSpeakerphoneOn());
        j.put("MICROPHONE_MUTED", am.isMicrophoneMute());
        j.put("MODE", am.getMode());
        return ApiResponse.okJson(j);
    }

    @SuppressLint("MissingPermission")
    private ApiResponse handleWifiConnectionInfo() throws Exception {
        WifiManager wm = (WifiManager) mContext.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return ApiResponse.err("WifiManager unavailable");
        //noinspection deprecation
        WifiInfo info = wm.getConnectionInfo();
        JSONObject j = new JSONObject();
        if (info == null) return ApiResponse.okJson(j);
        String ssid = info.getSSID();
        if (ssid != null && ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length() >= 2) {
            ssid = ssid.substring(1, ssid.length() - 1);
        }
        int ipInt = info.getIpAddress();
        String ip = String.format(Locale.ROOT, "%d.%d.%d.%d",
            (ipInt & 0xff), (ipInt >> 8 & 0xff), (ipInt >> 16 & 0xff), (ipInt >> 24 & 0xff));
        j.put("bssid", info.getBSSID());
        j.put("frequency_mhz", info.getFrequency());
        j.put("ip", ip);
        j.put("link_speed_mbps", info.getLinkSpeed());
        j.put("mac_address", info.getMacAddress());
        j.put("network_id", info.getNetworkId());
        j.put("rssi", info.getRssi());
        j.put("ssid", ssid);
        j.put("ssid_hidden", info.getHiddenSSID());
        j.put("supplicant_state", info.getSupplicantState() != null ? info.getSupplicantState().name() : "UNKNOWN");
        return ApiResponse.okJson(j);
    }

    @SuppressLint("MissingPermission")
    private ApiResponse handleWifiScanInfo() throws Exception {
        WifiManager wm = (WifiManager) mContext.getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return ApiResponse.err("WifiManager unavailable");
        List<ScanResult> results = wm.getScanResults();
        JSONArray arr = new JSONArray();
        if (results != null) {
            for (ScanResult sr : results) {
                JSONObject o = new JSONObject();
                o.put("bssid", sr.BSSID);
                o.put("frequency_mhz", sr.frequency);
                o.put("rssi", sr.level);
                //noinspection deprecation
                o.put("ssid", sr.SSID);
                o.put("timestamp", sr.timestamp);
                o.put("channel_bandwidth_mhz", sr.channelWidth);
                o.put("center_frequency_mhz", sr.centerFreq0);
                arr.put(o);
            }
        }
        return ApiResponse.okJson(arr);
    }

    private ApiResponse handleWifiEnable(@NonNull ApiRequest req) {
        boolean enabled = req.getBool("enabled", true);
        if (StudioSystemBridge.isShizukuAvailable()) {
            boolean ok = StudioSystemBridge.runShellCommandsViaShizuku(new String[]{
                "svc wifi " + (enabled ? "enable" : "disable")
            });
            if (ok) return ApiResponse.ok("");
        }
        WifiManager wm = (WifiManager) mContext.getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            //noinspection deprecation
            if (wm.setWifiEnabled(enabled)) return ApiResponse.ok("");
        }
        return ApiResponse.err("Android 10+ restricts direct Wi-Fi toggling; connect Shizuku to toggle via svc wifi.");
    }

    private ApiResponse handleNotification(@NonNull ApiRequest req) {
        NotificationManager nm = (NotificationManager) mContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return ApiResponse.err("NotificationManager unavailable");

        String channelId = req.getString("channel", DEFAULT_NOTIF_CHANNEL_ID);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm.getNotificationChannel(channelId) == null) {
                NotificationChannel ch = new NotificationChannel(channelId, "Termux API", NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
        }

        String idStr = req.getString("id", String.valueOf(System.currentTimeMillis() & 0x7FFFFFFF));
        int notifId = idStr.hashCode();
        String title = req.getString("title", "Termux");
        String content = req.getString("content", "");
        if (content.isEmpty()) content = req.stdinText().trim();

        NotificationCompat.Builder b = new NotificationCompat.Builder(mContext, channelId)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(new NotificationCompat.BigTextStyle().bigText(content))
            .setOngoing(req.getBool("ongoing", false))
            .setOnlyAlertOnce(req.getBool("alert-once", false))
            .setAutoCancel(!req.getBool("ongoing", false));

        String group = req.getString("group");
        if (group != null && !group.isEmpty()) b.setGroup(group);

        String actionCmd = req.getString("action");
        if (actionCmd != null && !actionCmd.isEmpty()) {
            Intent clickIntent = new Intent(mContext, TermuxService.class);
            clickIntent.setAction(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_SERVICE_EXECUTE);
            clickIntent.setData(Uri.fromFile(new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/bash")));
            clickIntent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_ARGUMENTS, new String[]{"-lc", actionCmd});
            clickIntent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_RUNNER, Runner.APP_SHELL.getName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            b.setContentIntent(PendingIntent.getService(mContext, notifId, clickIntent, flags));
        }

        nm.notify(idStr, notifId, b.build());
        return ApiResponse.ok("");
    }

    private ApiResponse handleNotificationRemove(@NonNull ApiRequest req) {
        NotificationManager nm = (NotificationManager) mContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return ApiResponse.err("NotificationManager unavailable");
        String idStr = req.getString("id");
        if (idStr == null && !req.positional.isEmpty()) idStr = req.positional.get(0);
        if (idStr == null || idStr.isEmpty()) return ApiResponse.err("Missing notification id");
        nm.cancel(idStr, idStr.hashCode());
        try { nm.cancel(Integer.parseInt(idStr)); } catch (Throwable ignored) {}
        return ApiResponse.ok("");
    }

    private ApiResponse handleNotificationList() throws Exception {
        NotificationManager nm = (NotificationManager) mContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return ApiResponse.err("NotificationManager unavailable");
        JSONArray arr = new JSONArray();
        StatusBarNotification[] active = nm.getActiveNotifications();
        if (active != null) {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            for (StatusBarNotification sbn : active) {
                JSONObject o = new JSONObject();
                o.put("id", sbn.getId());
                o.put("tag", sbn.getTag() != null ? sbn.getTag() : "");
                o.put("key", sbn.getKey());
                o.put("group", sbn.getNotification().getGroup() != null ? sbn.getNotification().getGroup() : "");
                o.put("packageName", sbn.getPackageName());
                CharSequence t = sbn.getNotification().extras.getCharSequence("android.title");
                CharSequence c = sbn.getNotification().extras.getCharSequence("android.text");
                o.put("title", t != null ? t.toString() : "");
                o.put("content", c != null ? c.toString() : "");
                o.put("when", fmt.format(new Date(sbn.getPostTime())));
                arr.put(o);
            }
        }
        return ApiResponse.okJson(arr);
    }

    private ApiResponse handleNotificationChannel(@NonNull ApiRequest req) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return ApiResponse.ok("");
        NotificationManager nm = (NotificationManager) mContext.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return ApiResponse.err("NotificationManager unavailable");
        String id = req.getString("id");
        if (id == null || id.isEmpty()) return ApiResponse.err("Missing channel id");
        if (req.getBool("delete", false)) {
            nm.deleteNotificationChannel(id);
            return ApiResponse.ok("Channel deleted\n");
        }
        String name = req.getString("name", id);
        NotificationChannel ch = new NotificationChannel(id, name, NotificationManager.IMPORTANCE_DEFAULT);
        nm.createNotificationChannel(ch);
        return ApiResponse.ok("Channel created\n");
    }

    @SuppressLint("MissingPermission")
    private ApiResponse handleLocation(@NonNull ApiRequest req) throws Exception {
        if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
            && ContextCompat.checkSelfPermission(mContext, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return ApiResponse.err("Location permission not granted");
        }
        LocationManager lm = (LocationManager) mContext.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return ApiResponse.err("LocationManager unavailable");

        String provider = req.getString("provider", LocationManager.GPS_PROVIDER);
        String requestType = req.getString("request", "once");

        Location loc = null;
        if ("last".equalsIgnoreCase(requestType)) {
            loc = lm.getLastKnownLocation(provider);
            if (loc == null) loc = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (loc == null) loc = lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER);
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lm.isProviderEnabled(provider)) {
                AtomicReference<Location> ref = new AtomicReference<>();
                CountDownLatch latch = new CountDownLatch(1);
                lm.getCurrentLocation(provider, null, mContext.getMainExecutor(), l -> {
                    ref.set(l);
                    latch.countDown();
                });
                try { latch.await(8, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                loc = ref.get();
            }
            if (loc == null) {
                loc = lm.getLastKnownLocation(provider);
                if (loc == null) loc = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                if (loc == null) loc = lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER);
            }
        }

        if (loc == null) {
            return ApiResponse.okJson(new JSONObject().put("error", "No location fix available yet"));
        }
        JSONObject j = new JSONObject();
        j.put("latitude", loc.getLatitude());
        j.put("longitude", loc.getLongitude());
        j.put("altitude", loc.getAltitude());
        j.put("accuracy", loc.getAccuracy());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            j.put("vertical_accuracy", loc.getVerticalAccuracyMeters());
        }
        j.put("bearing", loc.getBearing());
        j.put("speed", loc.getSpeed());
        j.put("elapsedMs", Math.max(0, System.currentTimeMillis() - loc.getTime()));
        j.put("provider", loc.getProvider());
        return ApiResponse.okJson(j);
    }

    private ApiResponse handleSensor(@NonNull ApiRequest req) throws Exception {
        SensorManager sm = (SensorManager) mContext.getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) return ApiResponse.err("SensorManager unavailable");

        boolean list = "list".equalsIgnoreCase(req.action)
            || req.getBool("list", false)
            || req.positional.contains("-l");
        if (list) {
            JSONArray names = new JSONArray();
            for (Sensor s : sm.getSensorList(Sensor.TYPE_ALL)) {
                names.put(s.getName());
            }
            return ApiResponse.okJson(new JSONObject().put("sensors", names));
        }

        if ("cleanup".equalsIgnoreCase(req.action)
            || req.getBool("cleanup", false)
            || req.positional.contains("-c")) {
            return ApiResponse.ok("");
        }

        boolean all = req.getBool("all", false);
        String filter = req.getString("sensors", req.getString("s", ""));
        List<Sensor> targets = new ArrayList<>();
        for (Sensor s : sm.getSensorList(Sensor.TYPE_ALL)) {
            if (all) {
                targets.add(s);
                continue;
            }
            if (filter.isEmpty() && s.getType() == Sensor.TYPE_ACCELEROMETER) {
                targets.add(s);
                break;
            }
            if (!filter.isEmpty()) {
                for (String part : filter.split(",")) {
                    if (s.getName().toLowerCase(Locale.ROOT).contains(part.trim().toLowerCase(Locale.ROOT))) {
                        targets.add(s);
                        break;
                    }
                }
            }
        }
        if (targets.isEmpty()) {
            return ApiResponse.err("No matching sensor found for: " + filter);
        }

        JSONObject result = new JSONObject();
        CountDownLatch latch = new CountDownLatch(targets.size());
        HandlerThread ht = new HandlerThread("StudioSensor");
        ht.start();
        Handler sensorHandler = new Handler(ht.getLooper());
        List<SensorEventListener> listeners = new ArrayList<>();

        for (Sensor sensor : targets) {
            SensorEventListener listener = new SensorEventListener() {
                private boolean done = false;
                @Override
                public void onSensorChanged(SensorEvent event) {
                    if (done) return;
                    done = true;
                    try {
                        JSONArray vals = new JSONArray();
                        for (float v : event.values) vals.put(v);
                        synchronized (result) {
                            result.put(sensor.getName(), new JSONObject().put("values", vals));
                        }
                    } catch (Throwable ignored) {}
                    sm.unregisterListener(this);
                    latch.countDown();
                }
                @Override
                public void onAccuracyChanged(Sensor s, int accuracy) {}
            };
            listeners.add(listener);
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, sensorHandler);
        }

        try { latch.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        for (SensorEventListener l : listeners) sm.unregisterListener(l);
        ht.quitSafely();
        return ApiResponse.okJson(result);
    }

    private ApiResponse handleCameraInfo() throws Exception {
        CameraManager cm = (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return ApiResponse.err("CameraManager unavailable");
        JSONArray arr = new JSONArray();
        for (String id : cm.getCameraIdList()) {
            CameraCharacteristics cc = cm.getCameraCharacteristics(id);
            JSONObject o = new JSONObject();
            o.put("id", id);
            Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
            o.put("facing", facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "back");

            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            JSONArray sizes = new JSONArray();
            if (map != null) {
                Size[] jpegs = map.getOutputSizes(ImageFormat.JPEG);
                if (jpegs != null) {
                    for (Size sz : jpegs) {
                        sizes.put(new JSONObject().put("width", sz.getWidth()).put("height", sz.getHeight()));
                    }
                }
            }
            o.put("jpeg_output_sizes", sizes);

            float[] focals = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            JSONArray focalArr = new JSONArray();
            if (focals != null) for (float f : focals) focalArr.put(f);
            o.put("focal_lengths", focalArr);

            SizeF phys = cc.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            if (phys != null) {
                o.put("physical_size", new JSONObject().put("width", phys.getWidth()).put("height", phys.getHeight()));
            }
            arr.put(o);
        }
        return ApiResponse.okJson(arr);
    }

    @SuppressLint("MissingPermission")
    private ApiResponse handleCameraPhoto(@NonNull ApiRequest req) throws Exception {
        if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return ApiResponse.err("CAMERA permission not granted");
        }
        String cameraId = req.getString("camera", "0");
        String filePath = req.getString("file");
        if (filePath == null && !req.positional.isEmpty()) filePath = req.positional.get(0);
        if (filePath == null || filePath.isEmpty()) return ApiResponse.err("Missing output file path");

        CameraManager cm = (CameraManager) mContext.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return ApiResponse.err("CameraManager unavailable");

        HandlerThread ht = new HandlerThread("StudioCam");
        ht.start();
        Handler h = new Handler(ht.getLooper());
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        final String outPath = filePath;

        ImageReader reader = ImageReader.newInstance(1280, 720, ImageFormat.JPEG, 2);
        reader.setOnImageAvailableListener(r -> {
            try (Image img = r.acquireLatestImage()) {
                if (img != null) {
                    ByteBuffer buf = img.getPlanes()[0].getBuffer();
                    byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    File out = new File(outPath);
                    if (out.getParentFile() != null) //noinspection ResultOfMethodCallIgnored
                        out.getParentFile().mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        fos.write(bytes);
                    }
                }
            } catch (Throwable t) {
                error.set(t.getMessage());
            } finally {
                latch.countDown();
            }
        }, h);

        AtomicReference<CameraDevice> opened = new AtomicReference<>();
        cm.openCamera(cameraId, new CameraDevice.StateCallback() {
            @Override
            public void onOpened(@NonNull CameraDevice camera) {
                opened.set(camera);
                try {
                    //noinspection deprecation
                    camera.createCaptureSession(Collections.singletonList(reader.getSurface()),
                        new CameraCaptureSession.StateCallback() {
                            @Override
                            public void onConfigured(@NonNull CameraCaptureSession session) {
                                try {
                                    CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                                    b.addTarget(reader.getSurface());
                                    session.capture(b.build(), null, h);
                                } catch (Throwable t) {
                                    error.set(t.getMessage());
                                    latch.countDown();
                                }
                            }
                            @Override
                            public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                                error.set("Camera capture session configuration failed");
                                latch.countDown();
                            }
                        }, h);
                } catch (Throwable t) {
                    error.set(t.getMessage());
                    latch.countDown();
                }
            }
            @Override
            public void onDisconnected(@NonNull CameraDevice camera) {
                camera.close();
                error.set("Camera disconnected");
                latch.countDown();
            }
            @Override
            public void onError(@NonNull CameraDevice camera, int err) {
                camera.close();
                error.set("Camera error code " + err);
                latch.countDown();
            }
        }, h);

        boolean ok = false;
        try { ok = latch.await(8, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        CameraDevice dev = opened.get();
        if (dev != null) try { dev.close(); } catch (Throwable ignored) {}
        reader.close();
        ht.quitSafely();

        if (!ok) return ApiResponse.err("Camera capture timed out");
        if (error.get() != null) return ApiResponse.err(error.get());
        return ApiResponse.ok("");
    }

    private ApiResponse handleTextToSpeech(@NonNull ApiRequest req) throws Exception {
        String engine = req.getString("engine", "");
        CountDownLatch initLatch = new CountDownLatch(1);
        AtomicReference<Integer> initStatus = new AtomicReference<>(-1);
        final TextToSpeech[] ttsHolder = new TextToSpeech[1];

        mMainHandler.post(() -> ttsHolder[0] = new TextToSpeech(mContext, status -> {
            initStatus.set(status);
            initLatch.countDown();
        }, "LIST_AVAILABLE".equals(engine) || engine.isEmpty() ? null : engine));

        try { initLatch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        TextToSpeech tts = ttsHolder[0];
        if (tts == null || initStatus.get() != TextToSpeech.SUCCESS) {
            if (tts != null) tts.shutdown();
            return ApiResponse.err("TextToSpeech initialization failed");
        }

        try {
            if ("LIST_AVAILABLE".equals(engine)) {
                JSONArray arr = new JSONArray();
                String def = tts.getDefaultEngine();
                for (TextToSpeech.EngineInfo info : tts.getEngines()) {
                    JSONObject o = new JSONObject();
                    o.put("name", info.name);
                    o.put("label", info.label);
                    o.put("default", info.name.equals(def));
                    arr.put(o);
                }
                return ApiResponse.okJson(arr);
            }

            String text = req.stdinText().trim();
            if (text.isEmpty() && !req.positional.isEmpty()) text = String.join(" ", req.positional);
            if (text.isEmpty()) return ApiResponse.ok("");

            String lang = req.getString("language");
            if (lang != null && !lang.isEmpty()) {
                String region = req.getString("region", "");
                String variant = req.getString("variant", "");
                tts.setLanguage(new Locale(lang, region, variant));
            }
            tts.setPitch(req.getFloat("pitch", 1.0f));
            tts.setSpeechRate(req.getFloat("rate", 1.0f));

            CountDownLatch done = new CountDownLatch(1);
            tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {}
                @Override public void onDone(String utteranceId) { done.countDown(); }
                @Override public void onError(String utteranceId) { done.countDown(); }
            });
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "termux_tts");
            try { done.await(30, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            return ApiResponse.ok("");
        } finally {
            tts.shutdown();
        }
    }

    @SuppressLint("MissingPermission")
    private ApiResponse handleTelephonyDeviceInfo() throws Exception {
        TelephonyManager tm = (TelephonyManager) mContext.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) return ApiResponse.err("TelephonyManager unavailable");
        JSONObject j = new JSONObject();
        j.put("data_enabled", Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? tm.isDataEnabled() : true);
        j.put("data_activity", tm.getDataActivity());
        j.put("data_state", tm.getDataState());
        j.put("phone_count", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ? tm.getActiveModemCount() : 1);
        j.put("phone_type", tm.getPhoneType());
        j.put("network_operator", tm.getNetworkOperator());
        j.put("network_operator_name", tm.getNetworkOperatorName());
        j.put("network_country_iso", tm.getNetworkCountryIso());
        j.put("network_roaming", tm.isNetworkRoaming());
        j.put("sim_country_iso", tm.getSimCountryIso());
        j.put("sim_operator", tm.getSimOperator());
        j.put("sim_operator_name", tm.getSimOperatorName());
        j.put("sim_state", tm.getSimState());
        try {
            j.put("device_software_version", tm.getDeviceSoftwareVersion());
            j.put("network_type", tm.getDataNetworkType());
        } catch (Throwable ignored) {}
        return ApiResponse.okJson(j);
    }

    @SuppressLint("MissingPermission")
    private ApiResponse handleTelephonyCellInfo() throws Exception {
        TelephonyManager tm = (TelephonyManager) mContext.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) return ApiResponse.err("TelephonyManager unavailable");
        List<CellInfo> infos = tm.getAllCellInfo();
        JSONArray arr = new JSONArray();
        if (infos != null) {
            for (CellInfo ci : infos) {
                JSONObject o = new JSONObject();
                o.put("registered", ci.isRegistered());
                if (ci instanceof CellInfoLte) {
                    CellInfoLte lte = (CellInfoLte) ci;
                    o.put("type", "lte");
                    o.put("asu", lte.getCellSignalStrength().getAsuLevel());
                    o.put("dbm", lte.getCellSignalStrength().getDbm());
                    o.put("level", lte.getCellSignalStrength().getLevel());
                    o.put("ci", lte.getCellIdentity().getCi());
                    o.put("pci", lte.getCellIdentity().getPci());
                    o.put("tac", lte.getCellIdentity().getTac());
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && ci instanceof CellInfoNr) {
                    CellInfoNr nr = (CellInfoNr) ci;
                    o.put("type", "nr");
                    o.put("asu", nr.getCellSignalStrength().getAsuLevel());
                    o.put("dbm", nr.getCellSignalStrength().getDbm());
                    o.put("level", nr.getCellSignalStrength().getLevel());
                } else if (ci instanceof CellInfoGsm) {
                    CellInfoGsm gsm = (CellInfoGsm) ci;
                    o.put("type", "gsm");
                    o.put("dbm", gsm.getCellSignalStrength().getDbm());
                    o.put("cid", gsm.getCellIdentity().getCid());
                    o.put("lac", gsm.getCellIdentity().getLac());
                } else if (ci instanceof CellInfoWcdma) {
                    CellInfoWcdma w = (CellInfoWcdma) ci;
                    o.put("type", "wcdma");
                    o.put("dbm", w.getCellSignalStrength().getDbm());
                    o.put("cid", w.getCellIdentity().getCid());
                    o.put("lac", w.getCellIdentity().getLac());
                } else if (ci instanceof CellInfoCdma) {
                    CellInfoCdma c = (CellInfoCdma) ci;
                    o.put("type", "cdma");
                    o.put("dbm", c.getCellSignalStrength().getDbm());
                }
                arr.put(o);
            }
        }
        return ApiResponse.okJson(arr);
    }

    private ApiResponse handleTelephonyCall(@NonNull ApiRequest req) {
        String number = req.getString("number");
        if (number == null || number.isEmpty()) return ApiResponse.err("Missing phone number");
        boolean canCall = ContextCompat.checkSelfPermission(mContext, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED;
        Intent intent = new Intent(canCall ? Intent.ACTION_CALL : Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        mContext.startActivity(intent);
        return ApiResponse.ok("");
    }

    private ApiResponse handleContactList() throws Exception {
        if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ApiResponse.err("READ_CONTACTS permission not granted");
        }
        JSONArray arr = new JSONArray();
        String[] proj = {ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER};
        try (Cursor c = mContext.getContentResolver().query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, proj, null, null,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC")) {
            if (c != null) {
                while (c.moveToNext()) {
                    arr.put(new JSONObject()
                        .put("name", c.getString(0))
                        .put("number", c.getString(1)));
                }
            }
        }
        return ApiResponse.okJson(arr);
    }

    private ApiResponse handleSmsList(@NonNull ApiRequest req) throws Exception {
        if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return ApiResponse.err("READ_SMS permission not granted");
        }
        int limit = req.getInt("limit", 10);
        int offset = req.getInt("offset", 0);
        JSONArray arr = new JSONArray();
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        try (Cursor c = mContext.getContentResolver().query(Uri.parse("content://sms"), null, null, null, "date DESC")) {
            if (c != null) {
                int idx = 0;
                while (c.moveToNext()) {
                    if (idx++ < offset) continue;
                    if (arr.length() >= limit) break;
                    JSONObject o = new JSONObject();
                    o.put("_id", c.getLong(c.getColumnIndexOrThrow("_id")));
                    o.put("threadid", c.getLong(c.getColumnIndexOrThrow("thread_id")));
                    o.put("number", c.getString(c.getColumnIndexOrThrow("address")));
                    o.put("body", c.getString(c.getColumnIndexOrThrow("body")));
                    o.put("read", c.getInt(c.getColumnIndexOrThrow("read")) != 0);
                    o.put("received", fmt.format(new Date(c.getLong(c.getColumnIndexOrThrow("date")))));
                    arr.put(o);
                }
            }
        }
        return ApiResponse.okJson(arr);
    }

    @SuppressLint("MissingPermission")
    private ApiResponse handleCallLog(@NonNull ApiRequest req) throws Exception {
        if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return ApiResponse.err("READ_CALL_LOG permission not granted");
        }
        int limit = req.getInt("limit", 10);
        int offset = req.getInt("offset", 0);
        JSONArray arr = new JSONArray();
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
        try (Cursor c = mContext.getContentResolver().query(CallLog.Calls.CONTENT_URI, null, null, null, CallLog.Calls.DATE + " DESC")) {
            if (c != null) {
                int idx = 0;
                while (c.moveToNext()) {
                    if (idx++ < offset) continue;
                    if (arr.length() >= limit) break;
                    JSONObject o = new JSONObject();
                    int nameIdx = c.getColumnIndex(CallLog.Calls.CACHED_NAME);
                    o.put("name", nameIdx >= 0 && c.getString(nameIdx) != null ? c.getString(nameIdx) : "UNKNOWN");
                    o.put("phone_number", c.getString(c.getColumnIndexOrThrow(CallLog.Calls.NUMBER)));
                    o.put("type", c.getInt(c.getColumnIndexOrThrow(CallLog.Calls.TYPE)));
                    o.put("date", fmt.format(new Date(c.getLong(c.getColumnIndexOrThrow(CallLog.Calls.DATE)))));
                    o.put("duration", c.getLong(c.getColumnIndexOrThrow(CallLog.Calls.DURATION)));
                    arr.put(o);
                }
            }
        }
        return ApiResponse.okJson(arr);
    }

    private ApiResponse handleMediaPlayer(@NonNull ApiRequest req) throws Exception {
        String cmd = req.getString("cmd", !req.positional.isEmpty() ? req.positional.get(0) : "info");
        synchronized (mMediaLock) {
            switch (cmd.toLowerCase(Locale.ROOT)) {
                case "play": {
                    String path = req.getString("file");
                    if (path == null && req.positional.size() > 1) path = req.positional.get(1);
                    if (path == null && mMediaPlayer != null) {
                        mMediaPlayer.start();
                        return ApiResponse.ok("Resumed playback\n");
                    }
                    if (path == null) return ApiResponse.err("Missing audio file path");
                    releaseMediaPlayerLocked();
                    MediaPlayer mp = new MediaPlayer();
                    mp.setDataSource(path);
                    mp.prepare();
                    mp.start();
                    mMediaPlayer = mp;
                    mMediaTrack = path;
                    return ApiResponse.ok("Now playing: " + new File(path).getName() + "\n");
                }
                case "pause":
                    if (mMediaPlayer != null && mMediaPlayer.isPlaying()) {
                        mMediaPlayer.pause();
                        return ApiResponse.ok("Paused\n");
                    }
                    return ApiResponse.ok("Not playing\n");
                case "stop":
                    releaseMediaPlayerLocked();
                    return ApiResponse.ok("Stopped\n");
                default: {
                    JSONObject j = new JSONObject();
                    j.put("playing", mMediaPlayer != null && mMediaPlayer.isPlaying());
                    j.put("track", mMediaTrack != null ? mMediaTrack : "");
                    if (mMediaPlayer != null) {
                        j.put("position_ms", mMediaPlayer.getCurrentPosition());
                        j.put("duration_ms", mMediaPlayer.getDuration());
                    }
                    return ApiResponse.okJson(j);
                }
            }
        }
    }

    private void releaseMediaPlayerLocked() {
        if (mMediaPlayer != null) {
            try { mMediaPlayer.stop(); } catch (Throwable ignored) {}
            try { mMediaPlayer.release(); } catch (Throwable ignored) {}
            mMediaPlayer = null;
            mMediaTrack = null;
        }
    }

    private ApiResponse handleMediaScanner(@NonNull ApiRequest req) {
        List<String> paths = new ArrayList<>();
        String[] arr = req.stringArrays.get("paths");
        if (arr != null) Collections.addAll(paths, arr);
        paths.addAll(req.positional);
        if (paths.isEmpty()) return ApiResponse.err("No file paths supplied to MediaScanner");
        CountDownLatch latch = new CountDownLatch(paths.size());
        MediaScannerConnection.scanFile(mContext, paths.toArray(new String[0]), null, (p, uri) -> latch.countDown());
        try { latch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        return ApiResponse.ok("Finished scanning " + paths.size() + " file(s)\n");
    }

    private ApiResponse handleMicRecorder(@NonNull ApiRequest req) throws Exception {
        String cmd = req.getString("cmd", !req.positional.isEmpty() ? req.positional.get(0) : "-i");
        synchronized (mMediaLock) {
            if ("quit".equalsIgnoreCase(cmd) || "-q".equals(cmd)) {
                String path = mMicRecordFile;
                stopMicRecorderLocked();
                return ApiResponse.ok("Recording stopped" + (path != null ? ": " + path : "") + "\n");
            }
            if ("info".equalsIgnoreCase(cmd) || "-i".equals(cmd)) {
                JSONObject j = new JSONObject();
                j.put("isRecording", mMicRecorder != null);
                j.put("outputFile", mMicRecordFile != null ? mMicRecordFile : "");
                return ApiResponse.okJson(j);
            }
            if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return ApiResponse.err("RECORD_AUDIO permission not granted");
            }
            String file = req.getString("file", new File(TermuxConstants.TERMUX_HOME_DIR_PATH,
                "TermuxAudioRecording_" + System.currentTimeMillis() + ".m4a").getAbsolutePath());
            stopMicRecorderLocked();
            MediaRecorder mr = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? new MediaRecorder(mContext) : new MediaRecorder();
            mr.setAudioSource(MediaRecorder.AudioSource.MIC);
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            mr.setAudioEncodingBitRate(req.getInt("bitrate", 128_000));
            mr.setAudioSamplingRate(req.getInt("srate", 44_100));
            mr.setAudioChannels(req.getInt("channels", 1));
            int limitSec = req.getInt("limit", 0);
            if (limitSec > 0) mr.setMaxDuration(limitSec * 1000);
            mr.setOutputFile(file);
            mr.prepare();
            mr.start();
            mMicRecorder = mr;
            mMicRecordFile = file;
            return ApiResponse.ok("Recording started: " + file + "\n");
        }
    }

    private void stopMicRecorderLocked() {
        if (mMicRecorder != null) {
            try { mMicRecorder.stop(); } catch (Throwable ignored) {}
            try { mMicRecorder.release(); } catch (Throwable ignored) {}
            mMicRecorder = null;
            mMicRecordFile = null;
        }
    }

    private ApiResponse handleDownload(@NonNull ApiRequest req) {
        String url = req.data;
        if (url == null) url = req.getString("url");
        if (url == null && !req.positional.isEmpty()) url = req.positional.get(req.positional.size() - 1);
        if (url == null || url.isEmpty()) return ApiResponse.err("Missing download URL");

        String path = req.getString("path");
        // DownloadManager cannot write into private app storage (/data/data/com.termux or /data/user/0/...).
        // Stream directly via HttpURLConnection when a private destination path is supplied.
        if (path != null && !path.isEmpty() && (path.startsWith("/data/") || path.startsWith(TermuxConstants.TERMUX_FILES_DIR_PATH))) {
            return downloadDirectlyToFile(url, new File(path));
        }

        DownloadManager dm = (DownloadManager) mContext.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) {
            if (path != null && !path.isEmpty()) return downloadDirectlyToFile(url, new File(path));
            return ApiResponse.err("DownloadManager unavailable");
        }
        Uri parsed = Uri.parse(url);
        DownloadManager.Request r = new DownloadManager.Request(parsed);
        String title = req.getString("title");
        if (title != null) r.setTitle(title);
        String desc = req.getString("description");
        if (desc != null) r.setDescription(desc);
        r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
        if (path != null && !path.isEmpty()) {
            File destFile = new File(path);
            File parent = destFile.getParentFile();
            if (parent != null && !parent.exists()) //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            r.setDestinationUri(Uri.fromFile(destFile));
        } else {
            String fileName = parsed.getLastPathSegment();
            if (fileName == null || fileName.trim().isEmpty() || "/".equals(fileName.trim())) {
                fileName = "download_" + System.currentTimeMillis() + ".bin";
            }
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
        }
        try {
            long id = dm.enqueue(r);
            return ApiResponse.ok("Download enqueued (id=" + id + ")\n");
        } catch (SecurityException se) {
            if (path != null && !path.isEmpty()) {
                return downloadDirectlyToFile(url, new File(path));
            }
            return ApiResponse.err("Download failed: " + se.getMessage());
        }
    }

    @NonNull
    private ApiResponse downloadDirectlyToFile(@NonNull String urlStr, @NonNull File dest) {
        java.net.HttpURLConnection conn = null;
        try {
            File parent = dest.getParentFile();
            if (parent != null && !parent.exists()) //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            conn = (java.net.HttpURLConnection) new java.net.URL(urlStr).openConnection();
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(60_000);
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                return ApiResponse.err("HTTP " + code + " downloading " + urlStr);
            }
            long total = 0;
            try (InputStream is = conn.getInputStream();
                 FileOutputStream fos = new FileOutputStream(dest)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = is.read(buf)) != -1) {
                    fos.write(buf, 0, n);
                    total += n;
                }
            }
            return ApiResponse.ok("Downloaded " + total + " bytes -> " + dest.getAbsolutePath() + "\n");
        } catch (Throwable t) {
            return ApiResponse.err("Download error: " + t.getMessage());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private ApiResponse handleWallpaper(@NonNull ApiRequest req) throws Exception {
        String file = req.getString("file");
        if (file == null || file.isEmpty()) return ApiResponse.err("Missing --es file <image>");
        Bitmap bmp = BitmapFactory.decodeFile(file);
        if (bmp == null) return ApiResponse.err("Failed to decode image: " + file);
        WallpaperManager wm = WallpaperManager.getInstance(mContext);
        boolean lock = req.getBool("lockscreen", false);
        wm.setBitmap(bmp, null, true, lock ? WallpaperManager.FLAG_LOCK : WallpaperManager.FLAG_SYSTEM);
        bmp.recycle();
        return ApiResponse.ok("Wallpaper updated\n");
    }

    private ApiResponse handleShare(@NonNull ApiRequest req) {
        String file = req.getString("file");
        if ((file == null || file.isEmpty()) && !req.positional.isEmpty()) {
            File candidate = new File(req.positional.get(req.positional.size() - 1));
            if (candidate.isFile()) file = candidate.getAbsolutePath();
        }
        String mime = req.getString("content-type", file != null ? guessMimeType(file) : "text/plain");
        String title = req.getString("title", "Share from Termux");
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType(mime);
        if (file != null && !file.isEmpty()) {
            File target = new File(file);
            if (!target.isFile()) return ApiResponse.err("File not found: " + file);
            Uri contentUri = resolveShareableContentUri(target);
            if (contentUri == null) return ApiResponse.err("Unable to create FileProvider URI for: " + file);
            send.putExtra(Intent.EXTRA_STREAM, contentUri);
            send.setClipData(ClipData.newRawUri(target.getName(), contentUri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } else {
            send.putExtra(Intent.EXTRA_TEXT, req.stdinText());
        }
        Intent chooser = Intent.createChooser(send, title);
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        mContext.startActivity(chooser);
        return ApiResponse.ok("");
    }

    @Nullable
    private Uri resolveShareableContentUri(@NonNull File source) {
        String authority = mContext.getPackageName() + ".fileprovider";
        try {
            return FileProvider.getUriForFile(mContext, authority, source);
        } catch (IllegalArgumentException outsideConfiguredRoots) {
            // Stage into app cacheDir/shared so FileProvider can grant read URI permissions on Samsung & Pixel.
            try {
                File sharedDir = new File(mContext.getCacheDir(), "shared");
                if (!sharedDir.exists()) //noinspection ResultOfMethodCallIgnored
                    sharedDir.mkdirs();
                File staged = new File(sharedDir, source.getName());
                try (java.io.FileInputStream fis = new java.io.FileInputStream(source);
                     FileOutputStream fos = new FileOutputStream(staged)) {
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    while ((n = fis.read(buf)) != -1) fos.write(buf, 0, n);
                }
                return FileProvider.getUriForFile(mContext, authority, staged);
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Failed staging file for share: " + t.getMessage());
                return null;
            }
        }
    }

    @NonNull
    private static String guessMimeType(@NonNull String path) {
        int dot = path.lastIndexOf('.');
        if (dot >= 0 && dot < path.length() - 1) {
            String ext = path.substring(dot + 1).toLowerCase(Locale.ROOT);
            String m = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (m != null) return m;
        }
        return "*/*";
    }

    private ApiResponse handleInfraredFrequencies() throws Exception {
        ConsumerIrManager ir = (ConsumerIrManager) mContext.getSystemService(Context.CONSUMER_IR_SERVICE);
        if (ir == null || !ir.hasIrEmitter()) {
            return ApiResponse.okJson(new JSONObject().put("error", "No infrared transmitter on this device"));
        }
        JSONArray arr = new JSONArray();
        for (ConsumerIrManager.CarrierFrequencyRange r : ir.getCarrierFrequencies()) {
            arr.put(new JSONObject().put("min", r.getMinFrequency()).put("max", r.getMaxFrequency()));
        }
        return ApiResponse.okJson(arr);
    }

    private ApiResponse handleInfraredTransmit(@NonNull ApiRequest req) {
        ConsumerIrManager ir = (ConsumerIrManager) mContext.getSystemService(Context.CONSUMER_IR_SERVICE);
        if (ir == null || !ir.hasIrEmitter()) return ApiResponse.err("No infrared transmitter on this device");
        int freq = req.getInt("frequency", 38_000);
        int[] pattern = req.intArrays.get("pattern");
        if (pattern == null || pattern.length == 0) return ApiResponse.err("Missing --eia pattern");
        ir.transmit(freq, pattern);
        return ApiResponse.ok("");
    }

    private ApiResponse handleUsb(@NonNull ApiRequest req) throws Exception {
        StudioUsbOtgBridge bridge = StudioUsbOtgBridge.getInstance(mContext);
        String devQuery = req.getString("device", "");
        boolean requestPerm = req.getBool("request", false) || "permission".equalsIgnoreCase(req.action);
        boolean verbose = req.getBool("verbose", false);
        boolean showStatus = "status".equalsIgnoreCase(req.action);
        for (String a : req.positional) {
            if ("-r".equals(a)) requestPerm = true;
            else if ("-v".equals(a) || "--verbose".equals(a)) verbose = true;
            else if ("--status".equals(a) || "status".equals(a)) showStatus = true;
            else if ("-l".equals(a) || "--list".equals(a)) { /* default list */ }
            else if (!a.startsWith("-") && devQuery.isEmpty() && !"Usb".equals(a)) devQuery = a;
        }
        if (showStatus) {
            return ApiResponse.okJson(bridge.getPortStatusJson());
        }
        if ("open".equalsIgnoreCase(req.action)) {
            StudioUsbOtgBridge.CommandResult dump = bridge.dumpRawDescriptors(devQuery.isEmpty() ? "first" : devQuery);
            return dump.ok ? ApiResponse.ok(dump.output + "\n") : ApiResponse.err(dump.output);
        }
        if (requestPerm) {
            UsbDevice dev = bridge.findDevice(devQuery.isEmpty() ? "first" : devQuery);
            if (dev == null) return ApiResponse.err("No USB OTG device found");
            boolean ok = bridge.requestPermissionBlocking(dev, 45);
            if ("permission".equalsIgnoreCase(req.action)) {
                return ApiResponse.ok(ok ? "yes\n" : "no\n");
            }
            return ok ? ApiResponse.ok("Permission granted for " + dev.getDeviceName() + "\n")
                : ApiResponse.err("Permission denied for " + dev.getDeviceName());
        }
        return ApiResponse.okJson(bridge.listDevicesJson(verbose));
    }

    private ApiResponse handleFingerprint() throws Exception {
        int authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG
            | BiometricManager.Authenticators.BIOMETRIC_WEAK;
        BiometricManager bm = BiometricManager.from(mContext);
        int status = bm.canAuthenticate(authenticators);
        if (status != BiometricManager.BIOMETRIC_SUCCESS) {
            JSONObject j = new JSONObject();
            JSONArray errs = new JSONArray();
            errs.put(status == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED
                ? "ERROR_NO_BIOMETRICS_ENROLLED" : "ERROR_BIOMETRIC_UNAVAILABLE");
            j.put("errors", errs);
            j.put("failed_attempts", 0);
            j.put("auth_result", "AUTH_RESULT_FAILURE");
            return ApiResponse.okJson(j);
        }

        Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
        if (!(fg instanceof FragmentActivity) || fg.isFinishing() || fg.isDestroyed()) {
            JSONObject j = new JSONObject();
            j.put("errors", new JSONArray().put("ERROR_FOREGROUND_REQUIRED"));
            j.put("failed_attempts", 0);
            j.put("auth_result", "AUTH_RESULT_UNKNOWN_ERROR");
            return ApiResponse.okJson(j);
        }

        final FragmentActivity act = (FragmentActivity) fg;
        final CountDownLatch latch = new CountDownLatch(1);
        final JSONArray errors = new JSONArray();
        final int[] failedAttempts = {0};
        final AtomicReference<String> authResult = new AtomicReference<>("AUTH_RESULT_UNKNOWN_ERROR");

        mMainHandler.post(() -> {
            try {
                if (act.isFinishing() || act.isDestroyed()) {
                    authResult.set("AUTH_RESULT_UNKNOWN_ERROR");
                    latch.countDown();
                    return;
                }
                BiometricPrompt prompt = new BiometricPrompt(act, ContextCompat.getMainExecutor(act),
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(@NonNull BiometricPrompt.AuthenticationResult result) {
                            authResult.set("AUTH_RESULT_SUCCESS");
                            latch.countDown();
                        }

                        @Override
                        public void onAuthenticationFailed() {
                            failedAttempts[0]++;
                        }

                        @Override
                        public void onAuthenticationError(int errorCode, @NonNull CharSequence errString) {
                            errors.put("ERROR_" + errorCode + ": " + errString);
                            authResult.set("AUTH_RESULT_FAILURE");
                            latch.countDown();
                        }
                    });
                BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Termux Biometric Verification")
                    .setSubtitle("Verify your identity to continue")
                    .setNegativeButtonText("Cancel")
                    .setAllowedAuthenticators(authenticators)
                    .build();
                prompt.authenticate(info);
            } catch (Throwable t) {
                errors.put("ERROR_EXCEPTION: " + t.getMessage());
                authResult.set("AUTH_RESULT_FAILURE");
                latch.countDown();
            }
        });

        boolean completed = latch.await(60, TimeUnit.SECONDS);
        if (!completed) {
            errors.put("ERROR_TIMEOUT");
            authResult.set("AUTH_RESULT_FAILURE");
        }
        JSONObject j = new JSONObject();
        j.put("errors", errors);
        j.put("failed_attempts", failedAttempts[0]);
        j.put("auth_result", authResult.get());
        return ApiResponse.okJson(j);
    }

    private ApiResponse handleDialog(@NonNull ApiRequest req) throws Exception {
        Activity fg = NativeSecretSafeMonitor.getInstance().getAttachedActivity();
        if (fg == null || fg.isFinishing() || fg.isDestroyed()) {
            JSONObject j = new JSONObject();
            j.put("code", -2);
            j.put("text", "");
            j.put("error", "Termux Studio must be in the foreground to display native dialogs");
            return ApiResponse.okJson(j);
        }

        final String widget = req.getString("input_method",
            !req.positional.isEmpty() ? req.positional.get(0) : "text").toLowerCase(Locale.ROOT);
        final String title = req.getString("input_title", req.getString("title", "Termux Dialog"));
        final String hint = req.getString("input_hint", req.getString("hint", ""));
        final boolean password = req.getBool("password", false);
        final boolean multiline = req.getBool("multiple_lines", false);
        final boolean numeric = req.getBool("numeric", false);
        final String valuesCsv = req.getString("list_values", req.getString("values", ""));

        final CountDownLatch latch = new CountDownLatch(1);
        final JSONObject result = new JSONObject();
        result.put("code", -2);
        result.put("text", "");

        mMainHandler.post(() -> {
            try {
                if (fg.isFinishing() || fg.isDestroyed()) {
                    latch.countDown();
                    return;
                }
                final float density = fg.getResources().getDisplayMetrics().density;
                final int pad = (int) (18 * density);

                switch (widget) {
                    case "confirm": {
                        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(fg)
                            .setTitle(title)
                            .setMessage(hint.isEmpty() ? "Confirm action?" : hint)
                            .setPositiveButton("Yes", (d, w) -> {
                                try { result.put("code", -1); result.put("text", "yes"); } catch (Throwable ignored) {}
                                latch.countDown();
                            })
                            .setNegativeButton("No", (d, w) -> {
                                try { result.put("code", -2); result.put("text", "no"); } catch (Throwable ignored) {}
                                latch.countDown();
                            })
                            .setOnCancelListener(d -> latch.countDown());
                        StudioDialogHelper.showThemedDialog(fg, b);
                        break;
                    }
                    case "radio":
                    case "spinner":
                    case "sheet": {
                        final String[] items = splitCsv(valuesCsv);
                        final int[] chosen = {0};
                        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(fg)
                            .setTitle(title)
                            .setSingleChoiceItems(items, 0, (d, which) -> chosen[0] = which)
                            .setPositiveButton("OK", (d, w) -> {
                                try {
                                    result.put("code", -1);
                                    if (items.length > 0) {
                                        result.put("index", chosen[0]);
                                        result.put("text", items[chosen[0]]);
                                    }
                                } catch (Throwable ignored) {}
                                latch.countDown();
                            })
                            .setNegativeButton("Cancel", (d, w) -> latch.countDown())
                            .setOnCancelListener(d -> latch.countDown());
                        StudioDialogHelper.showThemedDialog(fg, b);
                        break;
                    }
                    case "checkbox": {
                        final String[] items = splitCsv(valuesCsv);
                        final boolean[] checked = new boolean[items.length];
                        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(fg)
                            .setTitle(title)
                            .setMultiChoiceItems(items, checked, (d, which, isChecked) -> checked[which] = isChecked)
                            .setPositiveButton("OK", (d, w) -> {
                                try {
                                    result.put("code", -1);
                                    JSONArray vals = new JSONArray();
                                    StringBuilder joined = new StringBuilder();
                                    for (int i = 0; i < items.length; i++) {
                                        if (checked[i]) {
                                            vals.put(new JSONObject().put("index", i).put("text", items[i]));
                                            if (joined.length() > 0) joined.append(", ");
                                            joined.append(items[i]);
                                        }
                                    }
                                    result.put("values", vals);
                                    result.put("text", joined.toString());
                                } catch (Throwable ignored) {}
                                latch.countDown();
                            })
                            .setNegativeButton("Cancel", (d, w) -> latch.countDown())
                            .setOnCancelListener(d -> latch.countDown());
                        StudioDialogHelper.showThemedDialog(fg, b);
                        break;
                    }
                    case "counter": {
                        int[] range = req.intArrays.get("input_range");
                        int min = (range != null && range.length >= 1) ? range[0] : 0;
                        int max = (range != null && range.length >= 2) ? range[1] : 100;
                        int start = (range != null && range.length >= 3) ? range[2] : min;
                        if (max < min) max = min;
                        start = Math.max(min, Math.min(max, start));
                        NumberPicker picker = new NumberPicker(fg);
                        picker.setMinValue(min);
                        picker.setMaxValue(max);
                        picker.setValue(start);
                        LinearLayout box = new LinearLayout(fg);
                        box.setGravity(Gravity.CENTER);
                        box.setPadding(pad, pad / 2, pad, pad / 2);
                        box.addView(picker);
                        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(fg)
                            .setTitle(title)
                            .setView(box)
                            .setPositiveButton("OK", (d, w) -> {
                                try { result.put("code", -1); result.put("text", String.valueOf(picker.getValue())); } catch (Throwable ignored) {}
                                latch.countDown();
                            })
                            .setNegativeButton("Cancel", (d, w) -> latch.countDown())
                            .setOnCancelListener(d -> latch.countDown());
                        StudioDialogHelper.showThemedDialog(fg, b);
                        break;
                    }
                    case "date": {
                        java.util.Calendar cal = java.util.Calendar.getInstance();
                        DatePickerDialog dp = new DatePickerDialog(fg, (view, y, m, day) -> {
                            try {
                                result.put("code", -1);
                                result.put("text", String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, day));
                            } catch (Throwable ignored) {}
                            latch.countDown();
                        }, cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH), cal.get(java.util.Calendar.DAY_OF_MONTH));
                        dp.setOnCancelListener(d -> latch.countDown());
                        dp.setTitle(title);
                        dp.show();
                        break;
                    }
                    case "time": {
                        java.util.Calendar cal = java.util.Calendar.getInstance();
                        TimePickerDialog tp = new TimePickerDialog(fg, (view, h, min) -> {
                            try {
                                result.put("code", -1);
                                result.put("text", String.format(Locale.US, "%02d:%02d", h, min));
                            } catch (Throwable ignored) {}
                            latch.countDown();
                        }, cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), true);
                        tp.setOnCancelListener(d -> latch.countDown());
                        tp.setTitle(title);
                        tp.show();
                        break;
                    }
                    default: { // "text"
                        EditText input = new EditText(fg);
                        input.setHint(hint);
                        int type = numeric
                            ? (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED)
                            : InputType.TYPE_CLASS_TEXT;
                        if (password) {
                            type |= numeric ? InputType.TYPE_NUMBER_VARIATION_PASSWORD : InputType.TYPE_TEXT_VARIATION_PASSWORD;
                        } else if (multiline) {
                            type |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
                            input.setMinLines(3);
                        }
                        input.setInputType(type);
                        LinearLayout box = new LinearLayout(fg);
                        box.setOrientation(LinearLayout.VERTICAL);
                        box.setPadding(pad, pad / 2, pad, pad / 2);
                        box.addView(input);
                        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(fg)
                            .setTitle(title)
                            .setView(box)
                            .setPositiveButton("OK", (d, w) -> {
                                try { result.put("code", -1); result.put("text", input.getText().toString()); } catch (Throwable ignored) {}
                                latch.countDown();
                            })
                            .setNegativeButton("Cancel", (d, w) -> latch.countDown())
                            .setOnCancelListener(d -> latch.countDown());
                        StudioDialogHelper.showThemedDialog(fg, b);
                        break;
                    }
                }
            } catch (Throwable t) {
                try { result.put("error", t.getMessage()); } catch (Throwable ignored) {}
                latch.countDown();
            }
        });

        latch.await(120, TimeUnit.SECONDS);
        return ApiResponse.okJson(result);
    }

    @NonNull
    private static String[] splitCsv(@NonNull String csv) {
        if (csv.trim().isEmpty()) return new String[0];
        String[] raw = csv.split(",");
        String[] out = new String[raw.length];
        for (int i = 0; i < raw.length; i++) out[i] = raw[i].trim();
        return out;
    }

    private ApiResponse handleSpeechToText(@NonNull ApiRequest req) throws Exception {
        if (ContextCompat.checkSelfPermission(mContext, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return ApiResponse.err("RECORD_AUDIO permission not granted");
        }
        if (!SpeechRecognizer.isRecognitionAvailable(mContext)) {
            return ApiResponse.err("No Android speech recognition service available on this device");
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> transcript = new AtomicReference<>("");
        final AtomicReference<String> errorRef = new AtomicReference<>();
        final SpeechRecognizer[] holder = new SpeechRecognizer[1];

        mMainHandler.post(() -> {
            try {
                SpeechRecognizer sr = SpeechRecognizer.createSpeechRecognizer(mContext);
                holder[0] = sr;
                sr.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle params) {}
                    @Override public void onBeginningOfSpeech() {}
                    @Override public void onRmsChanged(float rmsdB) {}
                    @Override public void onBufferReceived(byte[] buffer) {}
                    @Override public void onEndOfSpeech() {}
                    @Override public void onPartialResults(Bundle partialResults) {}
                    @Override public void onEvent(int eventType, Bundle params) {}
                    @Override public void onError(int error) {
                        errorRef.set("Speech recognition error code " + error);
                        latch.countDown();
                    }
                    @Override public void onResults(Bundle results) {
                        ArrayList<String> matches = results != null
                            ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) : null;
                        if (matches != null && !matches.isEmpty()) {
                            transcript.set(matches.get(0));
                        }
                        latch.countDown();
                    }
                });
                Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                String lang = req.getString("language");
                if (lang != null && !lang.isEmpty()) i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
                sr.startListening(i);
            } catch (Throwable t) {
                errorRef.set(t.getMessage());
                latch.countDown();
            }
        });

        boolean ok = latch.await(20, TimeUnit.SECONDS);
        mMainHandler.post(() -> {
            if (holder[0] != null) {
                try { holder[0].cancel(); } catch (Throwable ignored) {}
                try { holder[0].destroy(); } catch (Throwable ignored) {}
            }
        });

        if (!ok) return ApiResponse.err("Speech recognition timed out");
        if (errorRef.get() != null) return ApiResponse.err(errorRef.get());
        String text = transcript.get();
        return ApiResponse.ok(text.isEmpty() ? "" : (text + "\n"));
    }

    private ApiResponse handleStorageGet(@NonNull ApiRequest req) throws Exception {
        String outPath = req.getString("file");
        if ((outPath == null || outPath.isEmpty()) && !req.positional.isEmpty()) {
            outPath = req.positional.get(req.positional.size() - 1);
        }
        if (outPath == null || outPath.isEmpty()) {
            return ApiResponse.err("Usage: termux-storage-get <output-file>");
        }
        Uri picked = StudioSafPickerActivity.pickDocumentBlocking(mContext, 120);
        if (picked == null) {
            return ApiResponse.err("Document selection cancelled or timed out");
        }
        File outFile = new File(outPath);
        File parent = outFile.getParentFile();
        if (parent != null && !parent.exists()) //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        long copied = 0;
        try (InputStream is = mContext.getContentResolver().openInputStream(picked);
             FileOutputStream fos = new FileOutputStream(outFile)) {
            if (is == null) return ApiResponse.err("Unable to open selected document");
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = is.read(buf)) != -1) {
                fos.write(buf, 0, n);
                copied += n;
            }
        }
        return ApiResponse.ok("Saved " + copied + " bytes to " + outFile.getAbsolutePath() + "\n");
    }

    private ApiResponse handleSaf(@NonNull ApiRequest req) throws Exception {
        String safMethod = req.getString("safmethod", "");
        ContentResolver cr = mContext.getContentResolver();
        switch (safMethod) {
            case "getManagedDocumentTrees": {
                JSONArray arr = new JSONArray();
                for (UriPermission p : cr.getPersistedUriPermissions()) {
                    JSONObject o = new JSONObject();
                    o.put("uri", p.getUri().toString());
                    o.put("read", p.isReadPermission());
                    o.put("write", p.isWritePermission());
                    arr.put(o);
                }
                return ApiResponse.okJson(arr);
            }
            case "listDirectory": {
                String treeStr = req.getString("treeuri");
                if (treeStr == null) return ApiResponse.err("Missing treeuri");
                Uri tree = Uri.parse(treeStr);
                String docId = DocumentsContract.getTreeDocumentId(tree);
                Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
                JSONArray arr = new JSONArray();
                String[] proj = {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                };
                try (Cursor c = cr.query(childrenUri, proj, null, null, null)) {
                    if (c != null) {
                        while (c.moveToNext()) {
                            JSONObject o = new JSONObject();
                            o.put("uri", DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0)).toString());
                            o.put("name", c.getString(1));
                            o.put("type", c.getString(2));
                            o.put("length", c.getLong(3));
                            arr.put(o);
                        }
                    }
                }
                return ApiResponse.okJson(arr);
            }
            case "readDocument": {
                String uriStr = req.getString("uri");
                if (uriStr == null) return ApiResponse.err("Missing uri");
                try (InputStream is = cr.openInputStream(Uri.parse(uriStr));
                     ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                    if (is == null) return ApiResponse.err("Cannot open document");
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
                    return ApiResponse.okBytes(baos.toByteArray());
                }
            }
            case "writeDocument": {
                String uriStr = req.getString("uri");
                if (uriStr == null) return ApiResponse.err("Missing uri");
                try (OutputStream os = cr.openOutputStream(Uri.parse(uriStr), "wt")) {
                    if (os == null) return ApiResponse.err("Cannot open document for writing");
                    os.write(req.stdin);
                }
                return ApiResponse.ok("");
            }
            case "removeDocument": {
                String uriStr = req.getString("uri");
                if (uriStr == null) return ApiResponse.err("Missing uri");
                boolean ok = DocumentsContract.deleteDocument(cr, Uri.parse(uriStr));
                return ApiResponse.ok(ok ? "0\n" : "1\n");
            }
            default:
                return ApiResponse.err("Unsupported SAF method: " + safMethod + " (or use saf-bridge)");
        }
    }

    private ApiResponse handleKeystore(@NonNull ApiRequest req) throws Exception {
        String command = req.getString("command", !req.positional.isEmpty() ? req.positional.get(0) : "list");
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        switch (command) {
            case "list": {
                JSONArray arr = new JSONArray();
                Enumeration<String> aliases = ks.aliases();
                while (aliases.hasMoreElements()) {
                    arr.put(new JSONObject().put("alias", aliases.nextElement()));
                }
                return ApiResponse.okJson(arr);
            }
            case "delete": {
                String alias = req.getString("alias");
                if (alias == null) return ApiResponse.err("Missing alias");
                ks.deleteEntry(alias);
                return ApiResponse.ok("");
            }
            case "generate": {
                String alias = req.getString("alias");
                if (alias == null) return ApiResponse.err("Missing alias");
                KeyPairGenerator kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
                kpg.initialize(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build());
                kpg.generateKeyPair();
                return ApiResponse.ok("");
            }
            case "sign": {
                String alias = req.getString("alias");
                String alg = req.getString("algorithm", "SHA256withECDSA");
                if (alias == null) return ApiResponse.err("Missing alias");
                KeyStore.Entry entry = ks.getEntry(alias, null);
                if (!(entry instanceof KeyStore.PrivateKeyEntry)) return ApiResponse.err("Key not found: " + alias);
                Signature s = Signature.getInstance(alg);
                s.initSign(((KeyStore.PrivateKeyEntry) entry).getPrivateKey());
                s.update(req.stdin);
                return ApiResponse.okBytes(s.sign());
            }
            default:
                return ApiResponse.err("Unsupported Keystore command: " + command);
        }
    }

    private ApiResponse handleJobScheduler(@NonNull ApiRequest req) throws Exception {
        JobScheduler js = (JobScheduler) mContext.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return ApiResponse.err("JobScheduler unavailable");

        if (req.getBool("pending", false)) {
            JSONArray arr = new JSONArray();
            for (JobInfo info : js.getAllPendingJobs()) {
                JSONObject o = new JSONObject();
                o.put("id", info.getId());
                o.put("periodic_ms", info.getIntervalMillis());
                o.put("script", info.getExtras().getString(StudioApiJobService.EXTRA_SCRIPT_PATH, ""));
                arr.put(o);
            }
            return ApiResponse.okJson(arr);
        }
        if (req.getBool("cancel_all", false)) {
            js.cancelAll();
            return ApiResponse.ok("Cancelled all pending jobs\n");
        }
        if (req.getBool("cancel", false)) {
            int id = req.getInt("job_id", -1);
            if (id < 0) return ApiResponse.err("Missing job_id");
            js.cancel(id);
            return ApiResponse.ok("Cancelled job " + id + "\n");
        }

        String script = req.getString("script");
        if (script == null || script.isEmpty()) return ApiResponse.err("Missing --es script <path>");
        int jobId = req.getInt("job_id", Math.abs(script.hashCode() % 100_000));
        long periodMs = req.getLong("period_ms", 0L);

        PersistableBundle extras = new PersistableBundle();
        extras.putString(StudioApiJobService.EXTRA_SCRIPT_PATH, script);

        JobInfo.Builder b = new JobInfo.Builder(jobId, new ComponentName(mContext, StudioApiJobService.class))
            .setExtras(extras)
            .setPersisted(req.getBool("persisted", false))
            .setRequiresCharging(req.getBool("charging", false));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b.setRequiresBatteryNotLow(req.getBool("battery_not_low", false));
        }
        if (periodMs > 0) {
            b.setPeriodic(Math.max(periodMs, JobInfo.getMinPeriodMillis()));
        }
        String net = req.getString("network", "any").toLowerCase(Locale.ROOT);
        switch (net) {
            case "none": b.setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE); break;
            case "unmetered": b.setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED); break;
            default: b.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY); break;
        }
        int res = js.schedule(b.build());
        return res == JobScheduler.RESULT_SUCCESS
            ? ApiResponse.ok("Scheduled job " + jobId + " for " + script + "\n")
            : ApiResponse.err("Failed to schedule job " + jobId);
    }
}
