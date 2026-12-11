package com.termux.app.custom;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;
import android.system.Os;
import android.system.OsConstants;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Native Live Diagnostics, Bridge Watchdog &amp; Process Guard ({@code studio-doctor}).
 * <p>
 * Reports live CPU/RAM/battery telemetry, kernel &amp; runtime page size (4 KB vs 16 KB on Pixel
 * Android 15+/16), Samsung One UI / Google Pixel background-execution health (Battery Optimization,
 * Phantom Process Killer), live status of all loopback bridges, and active Termux child processes,
 * with 1-tap recovery actions.
 */
public final class StudioDiagnosticsDoctor {

    private StudioDiagnosticsDoctor() {}

    public static final class CliResult {
        public final boolean ok;
        public final String output;
        public CliResult(boolean ok, @NonNull String output) {
            this.ok = ok;
            this.output = output;
        }
    }

    /** Represents a child process visible under our app's UID in {@code /proc}. */
    public static final class ChildProcessInfo {
        public final int pid;
        public final long rssKb;
        public final String command;

        public ChildProcessInfo(int pid, long rssKb, @NonNull String command) {
            this.pid = pid;
            this.rssKb = rssKb;
            this.command = command;
        }
    }

    /** Complete point-in-time diagnostic snapshot. */
    public static final class Snapshot {
        public final String manufacturer;
        public final String model;
        public final String androidRelease;
        public final int sdkInt;
        public final String primaryAbi;
        public final long pageSizeBytes;
        public final int cpuCores;
        public final String cpuFreqSummary;
        public final long availMemMb;
        public final long totalMemMb;
        public final boolean lowMemory;
        public final int batteryPct;
        public final float batteryTempC;
        public final boolean charging;
        public final boolean ignoringBatteryOpt;
        public final boolean phantomKillerRisk;
        public final boolean nativeRishReady;
        public final boolean isSamsung;
        public final boolean isPixel;
        public final List<StudioNativeServices.BridgeStatus> bridges;
        public final List<ChildProcessInfo> childProcesses;
        public final int listeningPortCount;

        Snapshot(String manufacturer, String model, String androidRelease, int sdkInt,
                 String primaryAbi, long pageSizeBytes, int cpuCores, String cpuFreqSummary,
                 long availMemMb, long totalMemMb, boolean lowMemory,
                 int batteryPct, float batteryTempC, boolean charging,
                 boolean ignoringBatteryOpt, boolean phantomKillerRisk,
                 boolean nativeRishReady, boolean isSamsung, boolean isPixel,
                 List<StudioNativeServices.BridgeStatus> bridges,
                 List<ChildProcessInfo> childProcesses, int listeningPortCount) {
            this.manufacturer = manufacturer;
            this.model = model;
            this.androidRelease = androidRelease;
            this.sdkInt = sdkInt;
            this.primaryAbi = primaryAbi;
            this.pageSizeBytes = pageSizeBytes;
            this.cpuCores = cpuCores;
            this.cpuFreqSummary = cpuFreqSummary;
            this.availMemMb = availMemMb;
            this.totalMemMb = totalMemMb;
            this.lowMemory = lowMemory;
            this.batteryPct = batteryPct;
            this.batteryTempC = batteryTempC;
            this.charging = charging;
            this.ignoringBatteryOpt = ignoringBatteryOpt;
            this.phantomKillerRisk = phantomKillerRisk;
            this.nativeRishReady = nativeRishReady;
            this.isSamsung = isSamsung;
            this.isPixel = isPixel;
            this.bridges = bridges;
            this.childProcesses = childProcesses;
            this.listeningPortCount = listeningPortCount;
        }
    }

    @NonNull
    public static Snapshot collect(@NonNull Context context) {
        Context app = context.getApplicationContext();
        String mfr = Build.MANUFACTURER != null ? Build.MANUFACTURER : "Unknown";
        String model = Build.MODEL != null ? Build.MODEL : "Android";
        String rel = Build.VERSION.RELEASE != null ? Build.VERSION.RELEASE : "?";
        int sdk = Build.VERSION.SDK_INT;
        String abi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
            ? Build.SUPPORTED_ABIS[0] : "unknown";

        long pageSize = 4096L;
        try {
            pageSize = Os.sysconf(OsConstants._SC_PAGESIZE);
        } catch (Throwable ignored) {}

        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        String freqSummary = readCpuFreqSummary(cores);

        long availMb = 0;
        long totalMb = 0;
        boolean lowMem = false;
        try {
            ActivityManager am = (ActivityManager) app.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                availMb = mi.availMem / (1024L * 1024L);
                totalMb = mi.totalMem / (1024L * 1024L);
                lowMem = mi.lowMemory;
            }
        } catch (Throwable ignored) {}

        int batPct = -1;
        float batTemp = 0f;
        boolean charging = false;
        try {
            Intent bat = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bat != null) {
                int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) batPct = (level * 100) / scale;
                int tempDeci = bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                batTemp = tempDeci / 10f;
                int status = bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            }
        } catch (Throwable ignored) {}

        boolean ignoringOpt = false;
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                ignoringOpt = pm.isIgnoringBatteryOptimizations(app.getPackageName());
            }
        } catch (Throwable ignored) {}

        boolean phantomRisk = sdk >= Build.VERSION_CODES.S
            && !StudioPhantomKillerManager.isPhantomKillerDisabled(app);
        boolean rishReady = StudioNativeServices.hasNativeRishBinary(app);
        String mfrLower = mfr.toLowerCase(Locale.ROOT);
        boolean isSamsung = mfrLower.contains("samsung");
        boolean isPixel = mfrLower.contains("google");

        List<StudioNativeServices.BridgeStatus> bridges = StudioNativeServices.getBridgeHealthSnapshot(app);
        List<ChildProcessInfo> procs = scanOwnChildProcesses();
        int listenCount = StudioTunnelManager.discoverListeningPorts().size();

        return new Snapshot(mfr, model, rel, sdk, abi, pageSize, cores, freqSummary,
            availMb, totalMb, lowMem, batPct, batTemp, charging, ignoringOpt,
            phantomRisk, rishReady, isSamsung, isPixel, bridges, procs, listenCount);
    }

    @NonNull
    private static String readCpuFreqSummary(int cores) {
        long minKhz = Long.MAX_VALUE;
        long maxKhz = 0;
        int readable = 0;
        for (int i = 0; i < Math.min(cores, 16); i++) {
            File f = new File("/sys/devices/system/cpu/cpu" + i + "/cpufreq/scaling_cur_freq");
            if (!f.canRead()) continue;
            try (BufferedReader br = new BufferedReader(new FileReader(f))) {
                String line = br.readLine();
                if (line != null) {
                    long khz = Long.parseLong(line.trim());
                    if (khz > 0) {
                        readable++;
                        if (khz < minKhz) minKhz = khz;
                        if (khz > maxKhz) maxKhz = khz;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (readable > 0) {
            return String.format(Locale.US, "%d cores (%.2f–%.2f GHz)",
                cores, minKhz / 1_000_000.0, maxKhz / 1_000_000.0);
        }
        return cores + " cores";
    }

    /**
     * Scans {@code /proc} for running child processes owned by our app UID (excluding our own
     * JVM process PID). Sorted by RSS memory descending so runaway processes appear first.
     */
    @NonNull
    public static List<ChildProcessInfo> scanOwnChildProcesses() {
        List<ChildProcessInfo> result = new ArrayList<>();
        int myPid = Process.myPid();
        File procDir = new File("/proc");
        File[] entries = procDir.listFiles();
        if (entries == null) return result;

        for (File entry : entries) {
            if (!entry.isDirectory()) continue;
            String name = entry.getName();
            if (!isDigitsOnly(name)) continue;
            int pid;
            try {
                pid = Integer.parseInt(name);
            } catch (NumberFormatException e) {
                continue;
            }
            if (pid == myPid || pid <= 1) continue;

            File cmdFile = new File(entry, "cmdline");
            if (!cmdFile.canRead()) continue;
            String cmd = readProcCmdline(cmdFile);
            if (cmd.isEmpty()) continue;

            long rssKb = parseVmRssKbFromStatusFile(new File(entry, "status"));
            result.add(new ChildProcessInfo(pid, rssKb, cmd));
        }

        Collections.sort(result, Comparator.comparingLong((ChildProcessInfo p) -> p.rssKb).reversed());
        return result;
    }

    private static boolean isDigitsOnly(@NonNull String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    @NonNull
    private static String readProcCmdline(@NonNull File cmdFile) {
        try (FileInputStream fis = new FileInputStream(cmdFile)) {
            byte[] buf = new byte[512];
            int n = fis.read(buf);
            if (n <= 0) return "";
            StringBuilder sb = new StringBuilder(n);
            for (int i = 0; i < n; i++) {
                byte b = buf[i];
                if (b == 0) {
                    if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ' ') sb.append(' ');
                } else if (b >= 32 && b < 127) {
                    sb.append((char) b);
                }
            }
            return sb.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static long parseVmRssKbFromStatusFile(@NonNull File statusFile) {
        if (!statusFile.canRead()) return 0;
        try (BufferedReader br = new BufferedReader(new FileReader(statusFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("VmRSS:")) {
                    return parseVmRssKbLine(line);
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    /** Pure helper exposed for unit testing. Parses {@code "VmRSS:\t  12345 kB"} -> {@code 12345}. */
    static long parseVmRssKbLine(@Nullable String line) {
        if (line == null) return 0;
        String[] parts = line.trim().split("\\s+");
        if (parts.length >= 2) {
            try {
                return Long.parseLong(parts[1]);
            } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    /** Safely terminates a child process owned by our UID (refuses to kill self or PID <= 1). */
    public static boolean killChildProcess(int pid) {
        if (pid <= 1 || pid == Process.myPid()) return false;
        // Verify the PID is actually one of our readable child processes
        boolean owned = false;
        for (ChildProcessInfo p : scanOwnChildProcesses()) {
            if (p.pid == pid) {
                owned = true;
                break;
            }
        }
        if (!owned) return false;
        try {
            Os.kill(pid, OsConstants.SIGKILL);
            return true;
        } catch (Throwable t) {
            try {
                Process.killProcess(pid);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    @NonNull
    public static CliResult handleDoctorCli(@NonNull Context context,
                                            @Nullable Activity fgActivity,
                                            @NonNull List<String> args) {
        String sub = args.isEmpty() ? "status" : args.get(0).trim().toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status":
            case "check":
                return new CliResult(true, formatPlainReport(collect(context)));

            case "json":
                return formatJsonReport(collect(context));

            case "restart": {
                String msg = StudioNativeServices.restartAllBridgesBlocking(context);
                return new CliResult(true, msg);
            }

            case "procs":
            case "ps": {
                List<ChildProcessInfo> procs = scanOwnChildProcesses();
                if (procs.isEmpty()) {
                    return new CliResult(true, "(no child processes detected)");
                }
                StringBuilder sb = new StringBuilder();
                sb.append(String.format(Locale.US, "%-7s %-9s %s\n", "PID", "RSS", "COMMAND"));
                for (ChildProcessInfo p : procs) {
                    sb.append(String.format(Locale.US, "%-7d %-9s %s\n",
                        p.pid, formatRss(p.rssKb), truncate(p.command, 80)));
                }
                return new CliResult(true, sb.toString().trim());
            }

            case "kill": {
                if (args.size() < 2) {
                    return new CliResult(false, "Usage: studio-doctor kill <pid>");
                }
                try {
                    int pid = Integer.parseInt(args.get(1).trim());
                    boolean killed = killChildProcess(pid);
                    return killed
                        ? new CliResult(true, "Sent SIGKILL to child process PID " + pid)
                        : new CliResult(false, "Cannot kill PID " + pid + " (not an active Termux child process)");
                } catch (NumberFormatException e) {
                    return new CliResult(false, "Invalid PID: " + args.get(1));
                }
            }

            case "ui": {
                if (fgActivity == null || fgActivity.isFinishing() || fgActivity.isDestroyed()) {
                    return new CliResult(false, "Foreground Termux Studio window required");
                }
                fgActivity.runOnUiThread(() -> showDiagnosticsDialog(fgActivity));
                return new CliResult(true, "Opened Live Diagnostics & Bridge Watchdog");
            }

            default:
                return new CliResult(false, "Unknown subcommand '" + sub + "'. Run: studio-doctor --help");
        }
    }

    @NonNull
    static String formatPlainReport(@NonNull Snapshot s) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Termux Studio Live Diagnostics ===\n");
        sb.append(String.format(Locale.US, "Device    : %s %s (Android %s / API %d)\n",
            s.manufacturer, s.model, s.androidRelease, s.sdkInt));
        sb.append(String.format(Locale.US, "ABI / Page: %s • %d KB page size\n",
            s.primaryAbi, s.pageSizeBytes / 1024L));
        sb.append(String.format(Locale.US, "CPU       : %s\n", s.cpuFreqSummary));
        sb.append(String.format(Locale.US, "Memory    : %d MB free / %d MB total%s\n",
            s.availMemMb, s.totalMemMb, s.lowMemory ? " [LOW MEMORY]" : ""));
        if (s.batteryPct >= 0) {
            sb.append(String.format(Locale.US, "Battery   : %d%% (%.1f°C%s)\n",
                s.batteryPct, s.batteryTempC, s.charging ? ", charging" : ""));
        }
        sb.append(String.format(Locale.US, "Native rish: %s\n",
            s.nativeRishReady ? "OK (librish.so ELF packaged)" : "MISSING (shell fallback)"));
        sb.append(String.format(Locale.US, "Battery Opt: %s\n",
            s.ignoringBatteryOpt ? "OK (Unrestricted)" : "WARN (Restricted — may kill background sessions)"));
        if (s.isSamsung && !s.ignoringBatteryOpt) {
            sb.append("  -> Samsung One UI tip: Set Termux Studio battery to Unrestricted & exclude from Sleeping Apps.\n");
        } else if (s.isPixel && !s.ignoringBatteryOpt) {
            sb.append("  -> Google Pixel tip: Allow Unrestricted background usage in App Battery settings.\n");
        }
        if (s.phantomKillerRisk) {
            sb.append("Phantom Killer: Android 12+ active — run `studio-doctor ui` or Shizuku fix if PRoot/X11 gets signal 9.\n");
        }

        sb.append("\n=== Loopback Bridges ===\n");
        for (StudioNativeServices.BridgeStatus b : s.bridges) {
            String portStr = b.port > 0 ? (":" + b.port) : "     ";
            sb.append(String.format(Locale.US, "  [%s] %-22s %-6s  %s\n",
                b.running ? "UP" : "DN", b.name, portStr, b.detail));
        }
        sb.append(String.format(Locale.US, "\nChild Processes: %d   |   Listening TCP Ports: %d\n",
            s.childProcesses.size(), s.listeningPortCount));
        return sb.toString().trim();
    }

    @NonNull
    private static CliResult formatJsonReport(@NonNull Snapshot s) {
        try {
            JSONObject root = new JSONObject();
            root.put("manufacturer", s.manufacturer);
            root.put("model", s.model);
            root.put("android_release", s.androidRelease);
            root.put("sdk_int", s.sdkInt);
            root.put("primary_abi", s.primaryAbi);
            root.put("page_size_bytes", s.pageSizeBytes);
            root.put("cpu_cores", s.cpuCores);
            root.put("cpu_summary", s.cpuFreqSummary);
            root.put("avail_mem_mb", s.availMemMb);
            root.put("total_mem_mb", s.totalMemMb);
            root.put("low_memory", s.lowMemory);
            root.put("battery_pct", s.batteryPct);
            root.put("battery_temp_c", s.batteryTempC);
            root.put("charging", s.charging);
            root.put("ignoring_battery_optimizations", s.ignoringBatteryOpt);
            root.put("native_rish_ready", s.nativeRishReady);
            root.put("listening_ports_count", s.listeningPortCount);

            JSONArray bridgesArr = new JSONArray();
            for (StudioNativeServices.BridgeStatus b : s.bridges) {
                JSONObject bo = new JSONObject();
                bo.put("name", b.name);
                bo.put("running", b.running);
                bo.put("port", b.port);
                bo.put("detail", b.detail);
                bridgesArr.put(bo);
            }
            root.put("bridges", bridgesArr);

            JSONArray procsArr = new JSONArray();
            for (ChildProcessInfo p : s.childProcesses) {
                JSONObject po = new JSONObject();
                po.put("pid", p.pid);
                po.put("rss_kb", p.rssKb);
                po.put("command", p.command);
                procsArr.put(po);
            }
            root.put("child_processes", procsArr);
            return new CliResult(true, root.toString(2));
        } catch (Throwable t) {
            return new CliResult(false, "JSON error: " + t.getMessage());
        }
    }

    /** Opens the Material 3 Live Diagnostics &amp; Bridge Watchdog HUD sheet. */
    public static void showDiagnosticsDialog(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Snapshot s = collect(activity);
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        int dp16 = StudioThemeEngine.dpToPx(activity, 16);
        int dp12 = StudioThemeEngine.dpToPx(activity, 12);
        int dp8 = StudioThemeEngine.dpToPx(activity, 8);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp16, dp12, dp16, dp12);
        scroll.addView(root);

        // Device & Hardware card
        LinearLayout hwCard = makeCard(activity, palette.primary);
        TextView hwTitle = new TextView(activity);
        hwTitle.setText(s.manufacturer + " " + s.model + "  •  Android " + s.androidRelease + " (API " + s.sdkInt + ")");
        hwTitle.setTextColor(0xFFF0F6FC);
        hwTitle.setTypeface(null, Typeface.BOLD);
        hwTitle.setTextSize(13.5f);
        hwCard.addView(hwTitle);

        TextView hwMetrics = new TextView(activity);
        hwMetrics.setText(String.format(Locale.US,
            "ABI: %s (%d KB pages)  •  CPU: %s\nRAM: %d / %d MB free  •  Battery: %s  •  rish: %s",
            s.primaryAbi, s.pageSizeBytes / 1024L, s.cpuFreqSummary,
            s.availMemMb, s.totalMemMb,
            s.batteryPct >= 0 ? String.format(Locale.US, "%d%% (%.1f°C)", s.batteryPct, s.batteryTempC) : "N/A",
            s.nativeRishReady ? "Native ELF ✓" : "Fallback"));
        hwMetrics.setTextColor(0xFFBAC4CE);
        hwMetrics.setTextSize(12f);
        hwMetrics.setPadding(0, dp8 / 2, 0, 0);
        hwCard.addView(hwMetrics);
        root.addView(hwCard);

        // Samsung / Pixel Health Recommendations card
        if (!s.ignoringBatteryOpt || s.phantomKillerRisk) {
            LinearLayout oemCard = makeCard(activity, 0xFFFB8C00);
            TextView oemTitle = new TextView(activity);
            String label = s.isSamsung ? "Samsung One UI Background Health"
                : (s.isPixel ? "Google Pixel Background Health" : "Android Background Health");
            oemTitle.setText(label);
            oemTitle.setTextColor(0xFFFFCC80);
            oemTitle.setTypeface(null, Typeface.BOLD);
            oemTitle.setTextSize(13f);
            oemCard.addView(oemTitle);

            StringBuilder tips = new StringBuilder();
            if (!s.ignoringBatteryOpt) {
                tips.append("• Battery optimization is RESTRICTED. Exempt Termux Studio so background builds/servers stay alive.\n");
            }
            if (s.phantomKillerRisk) {
                tips.append("• Android 12+ Phantom Process Killer can terminate PRoot/X11 with signal 9 when >32 child processes run.");
            }
            TextView tipTv = new TextView(activity);
            tipTv.setText(tips.toString().trim());
            tipTv.setTextColor(0xFFD0D7DE);
            tipTv.setTextSize(12f);
            tipTv.setPadding(0, dp8 / 2, 0, dp8);
            oemCard.addView(tipTv);

            LinearLayout fixRow = new LinearLayout(activity);
            fixRow.setOrientation(LinearLayout.HORIZONTAL);
            if (!s.ignoringBatteryOpt) {
                fixRow.addView(makeChip(activity, "Allow Unrestricted Battery", 0xFFFFB74D, v ->
                    openBatteryOptimizationSettings(activity)));
            }
            if (s.phantomKillerRisk) {
                fixRow.addView(makeChip(activity, "Disable Phantom Killer", palette.primary, v ->
                    StudioPhantomKillerManager.togglePhantomKiller(activity, true, (ok, disabledNow, msg) ->
                        activity.runOnUiThread(() -> Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()))));
            }
            oemCard.addView(fixRow);
            root.addView(oemCard);
        }

        // Loopback Bridges Watchdog card
        addSectionTitle(activity, root, "Loopback Bridges Watchdog", palette.primary);
        LinearLayout bridgeCard = makeCard(activity, palette.primary);
        for (StudioNativeServices.BridgeStatus b : s.bridges) {
            TextView row = new TextView(activity);
            String dot = b.running ? "● " : "○ ";
            String portPart = b.port > 0 ? (" :" + b.port) : "";
            row.setText(dot + b.name + portPart + "  —  " + b.detail);
            row.setTextColor(b.running ? 0xFFA5D6A7 : 0xFFEF9A9A);
            row.setTypeface(Typeface.MONOSPACE);
            row.setTextSize(11.5f);
            row.setPadding(0, 3, 0, 3);
            bridgeCard.addView(row);
        }
        root.addView(bridgeCard);

        // Child Processes Guard
        addSectionTitle(activity, root, "Active Child Processes (" + s.childProcesses.size() + ")", palette.primary);
        if (s.childProcesses.isEmpty()) {
            TextView none = new TextView(activity);
            none.setText("No background child processes currently running.");
            none.setTextColor(0xFF9BA3AF);
            none.setTextSize(12f);
            none.setPadding(0, 0, 0, dp8);
            root.addView(none);
        } else {
            int limit = Math.min(s.childProcesses.size(), 8);
            for (int i = 0; i < limit; i++) {
                ChildProcessInfo p = s.childProcesses.get(i);
                LinearLayout rowCard = makeCard(activity, 0xFF455A64);
                LinearLayout rowLine = new LinearLayout(activity);
                rowLine.setOrientation(LinearLayout.HORIZONTAL);
                rowLine.setGravity(Gravity.CENTER_VERTICAL);

                TextView info = new TextView(activity);
                info.setText("PID " + p.pid + "  (" + formatRss(p.rssKb) + ")\n" + truncate(p.command, 56));
                info.setTextColor(0xFFE6EDF3);
                info.setTypeface(Typeface.MONOSPACE);
                info.setTextSize(11.5f);
                LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                info.setLayoutParams(infoLp);
                rowLine.addView(info);

                rowLine.addView(makeChip(activity, "Kill", 0xFFEF5350, v -> {
                    boolean killed = killChildProcess(p.pid);
                    Toast.makeText(activity, killed ? ("Killed PID " + p.pid) : ("Could not kill PID " + p.pid), Toast.LENGTH_SHORT).show();
                    showDiagnosticsDialog(activity);
                }));
                rowCard.addView(rowLine);
                root.addView(rowCard);
            }
        }

        MaterialAlertDialogBuilder b = StudioDialogHelper.newThemedBuilder(activity)
            .setTitle("Live Diagnostics & Bridge Watchdog")
            .setView(scroll)
            .setPositiveButton("Restart All Bridges", (d, w) -> {
                Toast.makeText(activity, "Restarting bridges…", Toast.LENGTH_SHORT).show();
                Thread t = new Thread(() -> {
                    String res = StudioNativeServices.restartAllBridgesBlocking(activity.getApplicationContext());
                    activity.runOnUiThread(() -> {
                        if (!activity.isFinishing() && !activity.isDestroyed()) {
                            Toast.makeText(activity, res, Toast.LENGTH_SHORT).show();
                            showDiagnosticsDialog(activity);
                        }
                    });
                }, "StudioDoctor-restart");
                t.setDaemon(true);
                t.start();
            })
            .setNeutralButton("Refresh", (d, w) -> showDiagnosticsDialog(activity))
            .setNegativeButton("Close", null);
        StudioDialogHelper.showThemedDialog(activity, b);
    }

    @SuppressLint("BatteryLife")
    private static void openBatteryOptimizationSettings(@NonNull Activity activity) {
        try {
            Intent req = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            req.setData(Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(req);
        } catch (Throwable t) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable ignored) {
                Toast.makeText(activity, "Open Android Settings > Apps > Termux > Battery > Unrestricted", Toast.LENGTH_LONG).show();
            }
        }
    }

    private static void addSectionTitle(@NonNull Context ctx, @NonNull LinearLayout parent, @NonNull String title, int color) {
        TextView tv = new TextView(ctx);
        tv.setText(title);
        tv.setTextColor(color);
        tv.setTextSize(13f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, StudioThemeEngine.dpToPx(ctx, 8), 0, StudioThemeEngine.dpToPx(ctx, 6));
        parent.addView(tv);
    }

    @NonNull
    private static LinearLayout makeCard(@NonNull Context ctx, int accent) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int p = StudioThemeEngine.dpToPx(ctx, 12);
        card.setPadding(p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF23272E);
        bg.setCornerRadius(StudioThemeEngine.dpToPx(ctx, 14));
        bg.setStroke(StudioThemeEngine.dpToPx(ctx, 1), (accent & 0x00FFFFFF) | 0x44000000);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = StudioThemeEngine.dpToPx(ctx, 8);
        card.setLayoutParams(lp);
        return card;
    }

    @NonNull
    private static TextView makeChip(@NonNull Context ctx,
                                     @NonNull String label,
                                     int color,
                                     @NonNull android.view.View.OnClickListener listener) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextColor(color);
        tv.setTextSize(11.5f);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        int ph = StudioThemeEngine.dpToPx(ctx, 10);
        int pv = StudioThemeEngine.dpToPx(ctx, 5);
        tv.setPadding(ph, pv, ph, pv);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor((color & 0x00FFFFFF) | 0x22000000);
        bg.setCornerRadius(StudioThemeEngine.dpToPx(ctx, 999));
        bg.setStroke(StudioThemeEngine.dpToPx(ctx, 1), (color & 0x00FFFFFF) | 0x66000000);
        tv.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = StudioThemeEngine.dpToPx(ctx, 6);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(listener);
        return tv;
    }

    @NonNull
    private static String formatRss(long rssKb) {
        if (rssKb <= 0) return "0 MB";
        if (rssKb < 1024) return rssKb + " KB";
        return String.format(Locale.US, "%.1f MB", rssKb / 1024.0);
    }

    @NonNull
    private static String truncate(@NonNull String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
