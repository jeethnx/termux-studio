package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.widget.SwitchCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import android.net.Uri;
import com.termux.app.TermuxService;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.net.HttpURLConnection;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Material 3 Charcoal Dashboard for the built-in **Anonymising &amp; Protective Proxy**
 * ({@link StudioProtectiveProxyServer}).
 */
public final class StudioProxyDialog {

    private static final ExecutorService sProxyUiExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "StudioProxyDialog");
        t.setDaemon(true);
        return t;
    });

    private static java.lang.ref.WeakReference<AlertDialog> sActiveDialogRef = new java.lang.ref.WeakReference<>(null);

    private StudioProxyDialog() {}

    public static void show(@NonNull Activity activity) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            AlertDialog existing = sActiveDialogRef.get();
            if (existing != null && existing.isShowing()) return;
            showInternal(activity);
        });
    }

    private static void showInternal(@NonNull Activity activity) {
        final float density = activity.getResources().getDisplayMetrics().density;
        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        final StudioProtectiveProxyServer proxy = StudioProtectiveProxyServer.getInstance(activity);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding((int) (18 * density), (int) (16 * density), (int) (18 * density), (int) (14 * density));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF161B22);
        bg.setCornerRadius(24f * density);
        bg.setStroke((int) (1.5f * density), palette.primary);
        root.setBackground(bg);

        TextView title = new TextView(activity);
        title.setText("Proxy Dashboard");
        title.setTextColor(palette.primary);
        title.setTextSize(17.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        final TextView statusTv = new TextView(activity);
        statusTv.setTextColor(0xFF9AA4B2);
        statusTv.setTextSize(11.5f);
        statusTv.setPadding(0, (int) (3 * density), 0, (int) (10 * density));
        root.addView(statusTv);

        // Live stats pill row
        final TextView statsTv = new TextView(activity);
        statsTv.setTextColor(palette.primaryLight);
        statsTv.setTextSize(11.5f);
        statsTv.setPadding((int) (12 * density), (int) (8 * density), (int) (12 * density), (int) (8 * density));
        GradientDrawable statBg = new GradientDrawable();
        statBg.setColor(0xFF1D232A);
        statBg.setCornerRadius(12f * density);
        statBg.setStroke((int) (1f * density), 0xFF2D333B);
        statsTv.setBackground(statBg);
        root.addView(statsTv);

        // Switches Card
        LinearLayout switchesCard = new LinearLayout(activity);
        switchesCard.setOrientation(LinearLayout.VERTICAL);
        switchesCard.setPadding((int) (12 * density), (int) (8 * density), (int) (12 * density), (int) (8 * density));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF1D232A);
        cardBg.setCornerRadius(14f * density);
        cardBg.setStroke((int) (1f * density), 0xFF2D333B);
        switchesCard.setBackground(cardBg);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.setMargins(0, (int) (10 * density), 0, (int) (10 * density));
        switchesCard.setLayoutParams(cardLp);

        SwitchCompat swEnable = addSwitchRow(activity, switchesCard, "Enable App-Wide Protective Proxy (Default)",
            "Protects entire app, Termux, PRoot & X11 via 127.0.0.1:" + StudioProtectiveProxyServer.DEFAULT_LISTEN_PORT, palette.primary, density, true);
        SwitchCompat swTrackers = addSwitchRow(activity, switchesCard, "Block Cross-App Trackers & Ad SDKs",
            "Blocks AppsFlyer, Adjust, Branch, Meta, TikTok & OEM trackers + strips click IDs", palette.primary, density, true);
        SwitchCompat swDoh = addSwitchRow(activity, switchesCard, "Quad9 Malware-Blocking DoH",
            "Encrypted DNS-over-HTTPS blocks malware & phishing sinkholes", palette.primary, density, true);
        SwitchCompat swStrip = addSwitchRow(activity, switchesCard, "Anonymise Cross-App Headers",
            "Strips X-Requested-With, Referer, Client-IP & Sec-CH-UA; sends GPC", palette.primary, density, true);
        SwitchCompat swTor = addSwitchRow(activity, switchesCard, "Chain Through Tor Onion Network",
            "Routes outbound traffic via Tor SOCKS5h (127.0.0.1:9050)", palette.primary, density, false);
        root.addView(switchesCard);

        // Recent blocked threats box (dynamic height up to 140dp)
        final TextView recentTitle = new TextView(activity);
        recentTitle.setText("RECENT BLOCKED TRACKERS & THREATS");
        recentTitle.setTextColor(0xFF7D8590);
        recentTitle.setTextSize(10.5f);
        recentTitle.setTypeface(Typeface.DEFAULT_BOLD);
        recentTitle.setPadding(0, (int) (2 * density), 0, (int) (4 * density));
        root.addView(recentTitle);

        final int maxLogH = (int) (130 * density);
        ScrollView logScroll = new ScrollView(activity) {
            @Override
            protected void onMeasure(int w, int h) {
                super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(maxLogH, View.MeasureSpec.AT_MOST));
            }
        };
        final TextView blocksTv = new TextView(activity);
        blocksTv.setTextColor(0xFFECEFF1);
        blocksTv.setTextSize(11.5f);
        blocksTv.setTypeface(Typeface.MONOSPACE);
        logScroll.addView(blocksTv);
        root.addView(logScroll);

        // Action Buttons Row
        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, (int) (12 * density), 0, 0);

        Button testBtn = createPill(activity, "Self-Test", 0xFF252A30, palette.primary, density);
        Button feedBtn = createPill(activity, "Sync Feeds", 0xFF252A30, palette.primary, density);
        Button torBtn = createPill(activity, "Start Tor", 0xFF252A30, palette.primary, density);
        Button closeBtn = createPill(activity, "Close", palette.primary, 0xFF121417, density);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, (int) (34 * density));
        btnLp.setMargins((int) (6 * density), 0, 0, 0);
        actions.addView(testBtn, btnLp);
        actions.addView(feedBtn, btnLp);
        actions.addView(torBtn, btnLp);
        actions.addView(closeBtn, btnLp);
        root.addView(actions);

        final boolean[] syncing = {false};
        final boolean[] torLiveState = {false};
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final Runnable applyUiState = () -> {
            syncing[0] = true;
            try {
                boolean enabled = StudioPrefsManager.isProxyTunnelEnabled(activity);
                boolean running = proxy.isRunning();
                boolean torLive = torLiveState[0];
                swEnable.setChecked(enabled);
                swTrackers.setChecked(StudioProtectiveProxyServer.isCrossAppTrackerShieldEnabled(activity));
                swDoh.setChecked(StudioProtectiveProxyServer.isDohMalwareFilterEnabled(activity));
                swStrip.setChecked(StudioProtectiveProxyServer.isStripHeadersEnabled(activity));
                swTor.setChecked(StudioProtectiveProxyServer.isTorChainEnabled(activity));

                statusTv.setText(enabled
                    ? (running ? "Active App-Wide · Listening on " + proxy.getLocalEndpoint()
                        + (torLive && StudioProtectiveProxyServer.isTorChainEnabled(activity) ? " → Tor Onion" : " → Direct + Quad9 DoH")
                        : "Starting local proxy…")
                    : "Paused · App & Termux traffic goes direct without proxy filtering");

                statsTv.setText("Proxied: " + proxy.getProxiedCount()
                    + "   ·   Blocked: " + proxy.getBlockedCount()
                    + "   ·   Signatures: " + proxy.getThreatSignatureCount()
                    + (torLive ? "   ·   Tor: Ready" : ""));

                List<String> recent = proxy.getRecentBlocks();
                if (recent.isEmpty()) {
                    blocksTv.setText("No trackers or threats intercepted yet. Tap Self-Test to verify app-wide shield.");
                    blocksTv.setTextColor(0xFF7D8590);
                } else {
                    StringBuilder sb = new StringBuilder();
                    for (String r : recent) sb.append("• ").append(r).append('\n');
                    blocksTv.setText(sb.toString().trim());
                    blocksTv.setTextColor(0xFFFFB74D);
                }
            } finally {
                syncing[0] = false;
            }
        };

        final Runnable refreshUi = () -> {
            applyUiState.run();
            sProxyUiExecutor.execute(() -> {
                boolean live = StudioProtectiveProxyServer.isLocalTorReachable();
                if (live != torLiveState[0]) {
                    torLiveState[0] = live;
                    mainHandler.post(() -> {
                        if (!activity.isFinishing() && !activity.isDestroyed()) applyUiState.run();
                    });
                }
            });
        };

        swEnable.setOnCheckedChangeListener((b, isChecked) -> {
            if (syncing[0]) return;
            StudioPrefsManager.getSharedPreferences(activity).edit()
                .putBoolean(StudioPrefsManager.KEY_STUDIO_PROXY_TUNNEL_ENABLED, isChecked)
                .putString(StudioPrefsManager.KEY_STUDIO_PROXY_ENDPOINT, StudioProtectiveProxyServer.DEFAULT_ENDPOINT)
                .apply();
            sProxyUiExecutor.execute(() -> {
                if (isChecked) proxy.start();
                else proxy.stop();
                StudioProtectiveProxyServer.syncTermuxProxyConfig(activity);
                mainHandler.post(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    Toast.makeText(activity,
                        isChecked ? "App-wide Protective Proxy active on " + proxy.getLocalEndpoint()
                            : "Protective Proxy disabled",
                        Toast.LENGTH_SHORT).show();
                    refreshUi.run();
                });
            });
        });

        swTrackers.setOnCheckedChangeListener((b, isChecked) -> {
            if (syncing[0]) return;
            StudioPrefsManager.getSharedPreferences(activity).edit()
                .putBoolean(StudioProtectiveProxyServer.PREF_CROSS_APP_TRACKER_SHIELD, isChecked).apply();
            refreshUi.run();
        });

        swDoh.setOnCheckedChangeListener((b, isChecked) -> {
            if (syncing[0]) return;
            StudioPrefsManager.getSharedPreferences(activity).edit()
                .putBoolean(StudioProtectiveProxyServer.PREF_DOH_MALWARE_FILTER, isChecked).apply();
            refreshUi.run();
        });

        swStrip.setOnCheckedChangeListener((b, isChecked) -> {
            if (syncing[0]) return;
            StudioPrefsManager.getSharedPreferences(activity).edit()
                .putBoolean(StudioProtectiveProxyServer.PREF_STRIP_HEADERS, isChecked).apply();
            refreshUi.run();
        });

        swTor.setOnCheckedChangeListener((b, isChecked) -> {
            if (syncing[0]) return;
            StudioPrefsManager.getSharedPreferences(activity).edit()
                .putBoolean(StudioProtectiveProxyServer.PREF_TOR_CHAIN, isChecked).apply();
            if (isChecked) {
                sProxyUiExecutor.execute(() -> {
                    boolean live = StudioProtectiveProxyServer.isLocalTorReachable();
                    torLiveState[0] = live;
                    mainHandler.post(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        if (!live) {
                            Toast.makeText(activity, "Tor not running yet — tap 'Start Tor' to launch 127.0.0.1:9050", Toast.LENGTH_LONG).show();
                        }
                        applyUiState.run();
                    });
                });
            } else {
                refreshUi.run();
            }
        });

        feedBtn.setOnClickListener(v -> {
            Toast.makeText(activity, "Refreshing tracker, malware & phishing feeds…", Toast.LENGTH_SHORT).show();
            sProxyUiExecutor.execute(() -> {
                int count = proxy.refreshThreatFeedsBlocking();
                new Handler(Looper.getMainLooper()).post(() -> {
                    Toast.makeText(activity, "Shield feeds updated (" + count + " signatures)", Toast.LENGTH_SHORT).show();
                    refreshUi.run();
                });
            });
        });

        testBtn.setOnClickListener(v -> sProxyUiExecutor.execute(() -> {
            StudioProtectiveProxyServer.installAppWideProtection(activity);
            if (!proxy.isRunning()) proxy.start();
            int malwareCode = -1;
            int trackerCode = -1;
            try {
                Proxy javaProxy = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", proxy.getBoundPort()));
                HttpURLConnection c1 = (HttpURLConnection) new URL("http://malware.testcategory.com/").openConnection(javaProxy);
                c1.setConnectTimeout(4000);
                c1.setReadTimeout(4000);
                malwareCode = c1.getResponseCode();
                c1.disconnect();
            } catch (Throwable ignored) {}
            try {
                // Uses the app-wide default ProxySelector (no explicit Proxy passed) to verify entire-app tracker interception!
                HttpURLConnection c2 = (HttpURLConnection) new URL("http://app-measurement.com/?fbclid=test123").openConnection();
                c2.setConnectTimeout(4000);
                c2.setReadTimeout(4000);
                trackerCode = c2.getResponseCode();
                c2.disconnect();
            } catch (Throwable ignored) {}
            final int mCode = malwareCode;
            final int tCode = trackerCode;
            new Handler(Looper.getMainLooper()).post(() -> {
                Toast.makeText(activity,
                    (mCode == 403 && tCode == 403)
                        ? "Self-Test PASSED: App-wide tracker & malware shield active (HTTP 403)!"
                        : "Self-Test: malware=" + mCode + ", cross-app tracker=" + tCode,
                    Toast.LENGTH_LONG).show();
                refreshUi.run();
            });
        }));

        torBtn.setOnClickListener(v -> {
            File torBin = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/tor");
            String cmd = torBin.exists()
                ? "pgrep -x tor >/dev/null || (nohup tor >/dev/null 2>&1 &); sleep 2; echo 'Tor SOCKS5 ready on 127.0.0.1:9050'"
                : "pkg install -y tor && nohup tor >/dev/null 2>&1 &";
            Intent intent = new Intent(activity, TermuxService.class);
            intent.setAction(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_SERVICE_EXECUTE);
            intent.setData(Uri.fromFile(new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/bash")));
            intent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_ARGUMENTS, new String[] { "-lc", cmd });
            intent.putExtra(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_RUNNER,
                com.termux.shared.shell.command.ExecutionCommand.Runner.APP_SHELL.getName());
            try {
                activity.startService(intent);
                StudioPrefsManager.getSharedPreferences(activity).edit()
                    .putBoolean(StudioProtectiveProxyServer.PREF_TOR_CHAIN, true).apply();
                Toast.makeText(activity, torBin.exists()
                    ? "Starting Tor daemon on 127.0.0.1:9050…"
                    : "Installing & starting Tor in background…", Toast.LENGTH_LONG).show();
                new Handler(Looper.getMainLooper()).postDelayed(refreshUi, 2500L);
            } catch (Throwable t) {
                Toast.makeText(activity, "Could not launch Tor: " + t.getMessage(), Toast.LENGTH_SHORT).show();
            }
        });

        refreshUi.run();
        StudioFontHelper.applyGlobalFont(activity, root);

        MaterialAlertDialogBuilder mb = StudioDialogHelper.newThemedBuilder(activity);
        mb.setView(root);
        AlertDialog dlg = mb.create();
        if (dlg.getWindow() != null) dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        closeBtn.setOnClickListener(v -> dlg.dismiss());
        dlg.setOnDismissListener(d -> {
            if (sActiveDialogRef.get() == d) sActiveDialogRef.clear();
        });
        sActiveDialogRef = new java.lang.ref.WeakReference<>(dlg);
        dlg.show();
    }

    private static SwitchCompat addSwitchRow(@NonNull Context context, @NonNull LinearLayout parent,
                                             @NonNull String title, @NonNull String sub,
                                             int accent, float density, boolean addDividerAfter) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout labels = new LinearLayout(context);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvTitle = new TextView(context);
        tvTitle.setText(title);
        tvTitle.setTextColor(0xFFECEFF1);
        tvTitle.setTextSize(12.5f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        labels.addView(tvTitle);

        TextView tvSub = new TextView(context);
        tvSub.setText(sub);
        tvSub.setTextColor(0xFF8B949E);
        tvSub.setTextSize(10f);
        labels.addView(tvSub);

        SwitchCompat sw = new SwitchCompat(context);
        int[][] states = new int[][] { new int[] { android.R.attr.state_checked }, new int[] {} };
        int trackOn = Color.argb(120, Color.red(accent), Color.green(accent), Color.blue(accent));
        sw.setThumbTintList(new ColorStateList(states, new int[] { accent, 0xFF9AA4B2 }));
        sw.setTrackTintList(new ColorStateList(states, new int[] { trackOn, 0xFF3A414A }));

        row.addView(labels);
        row.addView(sw);
        parent.addView(row);

        if (addDividerAfter) {
            View div = new View(context);
            div.setBackgroundColor(0xFF2D333B);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, (int) (0.75f * density)));
            lp.setMargins(0, (int) (6 * density), 0, (int) (6 * density));
            parent.addView(div, lp);
        }
        return sw;
    }

    private static Button createPill(@NonNull Context context, @NonNull String text, int fill, int textColor, float density) {
        Button btn = new Button(context);
        btn.setText(text);
        btn.setTextColor(textColor);
        btn.setTextSize(11f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setAllCaps(false);
        btn.setPadding((int) (10 * density), 0, (int) (10 * density), 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(16f * density);
        btn.setBackground(bg);
        return btn;
    }
}
