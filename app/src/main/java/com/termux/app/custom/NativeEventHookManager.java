package com.termux.app.custom;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.content.IntentCompat;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Runs user scripts from {@code ~/.termux/hooks/} when the device state changes:
 * <ul>
 *   <li>{@code on-wifi-change.sh connected|disconnected} (Wi-Fi {@link ConnectivityManager.NetworkCallback})</li>
 *   <li>{@code on-usb-attach.sh attached} ({@link UsbManager#ACTION_USB_DEVICE_ATTACHED})</li>
 *   <li>{@code on-power-change.sh connected|disconnected} ({@link Intent#ACTION_POWER_CONNECTED} / DISCONNECTED)</li>
 * </ul>
 * Scripts run asynchronously through {@code $PREFIX/bin/sh} and are killed after 15 seconds. The master
 * switch is {@code studio_event_hooks_enabled}. Sample scripts are created once and never overwritten.
 * <p>
 * The receiver is registered with {@link ContextCompat#RECEIVER_NOT_EXPORTED} (Android 14+ compliant).
 */
public final class NativeEventHookManager {

    private static final String LOG_TAG = "NativeEventHookManager";

    public static final String HOOK_WIFI = "on-wifi-change.sh";
    public static final String HOOK_USB = "on-usb-attach.sh";
    public static final String HOOK_POWER = "on-power-change.sh";

    private static final String SH_PATH = TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/bin/sh";
    private static final int TIMEOUT_SECONDS = 15;
    private static final long WATCHDOG_MS = (TIMEOUT_SECONDS + 5) * 1000L;
    private static final long INITIAL_CALLBACK_GRACE_MS = 1500L;
    private static final long DEBOUNCE_MS = 1000L;
    private static final long MAX_LOG_BYTES = 256 * 1024;

    private final Context mContext;
    private final Map<String, Long> mLastRun = new HashMap<>();
    @Nullable private ExecutorService mExecutor;
    @Nullable private ConnectivityManager.NetworkCallback mWifiCallback;
    private boolean mRegistered;
    private long mRegisteredAtElapsed;

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            switch (intent.getAction()) {
                case UsbManager.ACTION_USB_DEVICE_ATTACHED:
                case UsbManager.ACTION_USB_DEVICE_DETACHED: {
                    boolean attached = UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction());
                    Map<String, String> env = new HashMap<>();
                    UsbDevice device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice.class);
                    if (device != null) {
                        env.put("HOOK_USB_DEVICE", String.valueOf(device.getDeviceName()));
                        env.put("HOOK_USB_VENDOR_ID", String.valueOf(device.getVendorId()));
                        env.put("HOOK_USB_PRODUCT_ID", String.valueOf(device.getProductId()));
                    }
                    runHook(HOOK_USB, attached ? "attached" : "detached", env);
                    break;
                }
                case Intent.ACTION_POWER_CONNECTED:
                    runHook(HOOK_POWER, "connected", null);
                    break;
                case Intent.ACTION_POWER_DISCONNECTED:
                    runHook(HOOK_POWER, "disconnected", null);
                    break;
                default:
                    break;
            }
        }
    };

    public NativeEventHookManager(@NonNull Context context) {
        mContext = context.getApplicationContext();
    }

    @NonNull
    public static File getHooksDir() {
        return new File(TermuxConstants.TERMUX_HOME_DIR_PATH, ".termux/hooks");
    }

    /** Create the hooks directory + sample scripts and start listening. Idempotent. */
    public synchronized void register() {
        if (mRegistered) return;
        mRegistered = true;
        mRegisteredAtElapsed = SystemClock.elapsedRealtime();
        mExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "NativeEventHookManager-run");
            t.setDaemon(true);
            return t;
        });

        mExecutor.execute(this::installSampleHooks);

        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
            filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
            ContextCompat.registerReceiver(mContext, mReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to register the hook receiver: " + t.getMessage());
        }

        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                mWifiCallback = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(@NonNull Network network) {
                        // registerNetworkCallback immediately replays the current network: ignore that.
                        if (SystemClock.elapsedRealtime() - mRegisteredAtElapsed < INITIAL_CALLBACK_GRACE_MS) return;
                        runHook(HOOK_WIFI, "connected", null);
                    }

                    @Override
                    public void onLost(@NonNull Network network) {
                        runHook(HOOK_WIFI, "disconnected", null);
                    }
                };
                cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), mWifiCallback);
            }
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to register the Wi-Fi callback: " + t.getMessage());
        }
    }

    public synchronized void unregister() {
        if (!mRegistered) return;
        mRegistered = false;
        try {
            mContext.unregisterReceiver(mReceiver);
        } catch (Throwable ignored) {}
        try {
            ConnectivityManager cm = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null && mWifiCallback != null) cm.unregisterNetworkCallback(mWifiCallback);
        } catch (Throwable ignored) {}
        mWifiCallback = null;
        if (mExecutor != null) {
            mExecutor.shutdownNow();
            mExecutor = null;
        }
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Hook execution                                                                           */
    /* ---------------------------------------------------------------------------------------- */

    private void runHook(@NonNull String scriptName, @NonNull String state, @Nullable Map<String, String> extraEnv) {
        if (!StudioPrefsManager.areEventHooksEnabled(mContext)) return;

        final ExecutorService executor;
        synchronized (this) {
            executor = mExecutor;
            long now = SystemClock.elapsedRealtime();
            Long last = mLastRun.get(scriptName + ":" + state);
            if (last != null && now - last < DEBOUNCE_MS) return;
            mLastRun.put(scriptName + ":" + state, now);
        }
        if (executor == null) return;

        final File script = new File(getHooksDir(), scriptName);
        if (!script.isFile()) return;

        try {
            executor.execute(() -> execute(script, state, extraEnv));
        } catch (Throwable t) {
            Logger.logDebug(LOG_TAG, "Hook rejected: " + t.getMessage());
        }
    }

    private void execute(@NonNull File script, @NonNull String state, @Nullable Map<String, String> extraEnv) {
        Process process = null;
        try {
            List<String> command = new ArrayList<>();
            command.add(SH_PATH);
            command.add("-c");
            // Use coreutils timeout when installed; fall back to direct execution guarded by the Java watchdog.
            command.add("if command -v timeout >/dev/null 2>&1; then "
                + "exec timeout -k 2 " + TIMEOUT_SECONDS + " " + SH_PATH + " \"$0\" \"$@\"; "
                + "else exec " + SH_PATH + " \"$0\" \"$@\"; fi");
            command.add(script.getAbsolutePath());
            command.add(state);

            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(new File(TermuxConstants.TERMUX_HOME_DIR_PATH));
            builder.redirectErrorStream(true);
            Map<String, String> env = builder.environment();
            env.clear();
            env.put("HOME", TermuxConstants.TERMUX_HOME_DIR_PATH);
            env.put("PREFIX", TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            env.put("PATH", TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + ":/system/bin:/system/xbin");
            env.put("LD_LIBRARY_PATH", TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/lib");
            env.put("TMPDIR", TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH);
            env.put("LANG", "en_US.UTF-8");
            env.put("HOOK_NAME", script.getName());
            env.put("HOOK_STATE", state);
            if (extraEnv != null) env.putAll(extraEnv);

            process = builder.start();
            final Process started = process;

            // Java-side hard watchdog in case `timeout` is missing or ignored.
            Thread watchdog = new Thread(() -> {
                try {
                    Thread.sleep(WATCHDOG_MS);
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        started.destroyForcibly();
                    } else {
                        started.destroy();
                    }
                } catch (InterruptedException ignored) {}
            }, "NativeEventHookManager-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();

            drainToLog(process.getInputStream(), script.getName(), state);
            try {
                process.waitFor();
            } catch (InterruptedException ignored) {}
            watchdog.interrupt();
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Hook " + script.getName() + " failed to run: " + t.getMessage());
        } finally {
            if (process != null) process.destroy();
        }
    }

    /** Drain the merged stdout / stderr so the child never blocks, appending it to hooks.log. */
    private void drainToLog(@NonNull InputStream stream, @NonNull String hookName, @NonNull String state) {
        File log = new File(getHooksDir(), "hooks.log");
        try {
            if (log.length() > MAX_LOG_BYTES) //noinspection ResultOfMethodCallIgnored
                log.delete();
            try (OutputStream out = new FileOutputStream(log, true)) {
                out.write(("--- " + hookName + " " + state + " @ " + System.currentTimeMillis() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
                byte[] buf = new byte[2048];
                int n;
                long written = 0;
                while ((n = stream.read(buf)) != -1) {
                    if (written < 16 * 1024) { // cap per run
                        out.write(buf, 0, n);
                        written += n;
                    }
                }
            }
        } catch (IOException ignored) {}
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Sample scripts                                                                           */
    /* ---------------------------------------------------------------------------------------- */

    private void installSampleHooks() {
        try {
            File dir = getHooksDir();
            if (!dir.isDirectory() && !dir.mkdirs()) return;
            writeSampleIfMissing(new File(dir, HOOK_WIFI),
                "# Runs when Wi-Fi connects or disconnects.\n"
                    + "# $1 = connected | disconnected   (also in $HOOK_STATE)\n"
                    + "# Example: termux-notification --title \"Wi-Fi $1\"\n"
                    + "case \"$1\" in\n"
                    + "  connected)    echo \"Wi-Fi connected at $(date)\" ;;\n"
                    + "  disconnected) echo \"Wi-Fi disconnected at $(date)\" ;;\n"
                    + "esac\n");
            writeSampleIfMissing(new File(dir, HOOK_USB),
                "# Runs when a USB device is attached.\n"
                    + "# $1 = attached. Extra variables: HOOK_USB_DEVICE, HOOK_USB_VENDOR_ID, HOOK_USB_PRODUCT_ID\n"
                    + "echo \"USB device attached at $(date): $HOOK_USB_DEVICE ($HOOK_USB_VENDOR_ID:$HOOK_USB_PRODUCT_ID)\"\n");
            writeSampleIfMissing(new File(dir, HOOK_POWER),
                "# Runs when a charger is connected or disconnected.\n"
                    + "# $1 = connected | disconnected   (also in $HOOK_STATE)\n"
                    + "case \"$1\" in\n"
                    + "  connected)    echo \"Charger connected at $(date)\" ;;\n"
                    + "  disconnected) echo \"Charger disconnected at $(date)\" ;;\n"
                    + "esac\n");
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed to install sample hooks: " + t.getMessage());
        }
    }

    private static void writeSampleIfMissing(@NonNull File file, @NonNull String body) throws IOException {
        if (file.exists()) return;
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(("#!" + SH_PATH + "\n# Termux Studio event hook. Edit freely; this file is never overwritten.\n"
                + "# Runs asynchronously with a 15 second time limit. Output goes to hooks.log.\n"
                + body).getBytes(StandardCharsets.UTF_8));
        }
        //noinspection ResultOfMethodCallIgnored
        file.setExecutable(true, true);
        //noinspection ResultOfMethodCallIgnored
        file.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        file.setWritable(true, true);
    }
}
