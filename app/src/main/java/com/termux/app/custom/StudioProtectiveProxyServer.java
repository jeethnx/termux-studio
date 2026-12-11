package com.termux.app.custom;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Built-in local **Anonymising &amp; Protective Proxy** for the Termux environment.
 * <p>
 * Runs natively on {@code 127.0.0.1:8118} (HTTP + HTTPS {@code CONNECT}) with zero external binary
 * dependencies, and automatically integrates with Termux shells, {@code apt}/{@code pkg}, {@code curl},
 * {@code git}, {@code pip}, and {@code npm}.
 * <ul>
 *   <li><b>Malware &amp; Phishing Protection:</b> Checks every target domain against a built-in threat
 *       blocklist + live open threat feeds (URLhaus &amp; Phishing Army) AND resolves hostnames through
 *       encrypted **Quad9 Malware-Blocking DNS-over-HTTPS** (falling back to Cloudflare Security DoH),
 *       refusing sinkholed malware/C2/phishing domains before a single payload byte is transmitted.</li>
 *   <li><b>Privacy &amp; Header Anonymization:</b> Strips identifying/tracking HTTP headers
 *       ({@code X-Forwarded-For}, {@code Via}, {@code Referer}, {@code X-Real-IP}, {@code Forwarded},
 *       {@code Sec-CH-UA*}, {@code DNT}, {@code Client-IP}) and optionally normalizes {@code User-Agent}.</li>
 *   <li><b>Optional Tor Onion-Routing Chain:</b> When enabled (or when local Tor is active on
 *       {@code 127.0.0.1:9050}), transparently chains all outbound connections through Tor via
 *       SOCKS5h (remote DNS resolution over Tor) for full IP anonymization.</li>
 * </ul>
 */
public final class StudioProtectiveProxyServer {

    private static final String LOG_TAG = "StudioProtectiveProxy";

    public static final int DEFAULT_LISTEN_PORT = 18118;
    public static final String DEFAULT_ENDPOINT = "http://127.0.0.1:" + DEFAULT_LISTEN_PORT;
    public static final int TOR_SOCKS_PORT = 9050;

    public static final String PREF_DOH_MALWARE_FILTER = "studio_proxy_doh_malware_filter";
    public static final String PREF_CROSS_APP_TRACKER_SHIELD = "studio_proxy_tracker_shield";
    public static final String PREF_STRIP_HEADERS = "studio_proxy_strip_headers";
    public static final String PREF_NORMALIZE_UA = "studio_proxy_normalize_ua";
    public static final String PREF_TOR_CHAIN = "studio_proxy_tor_chain";
    private static final String PREF_FEED_LAST_SYNC_MS = "studio_proxy_feed_last_sync_ms";
    private static final String PREF_LEGACY_MIGRATED_V1 = "studio_protective_proxy_migrated_v1";

    private static final String DOH_QUAD9 = "https://dns.quad9.net/dns-query";
    private static final String DOH_CLOUDFLARE_SEC = "https://security.cloudflare-dns.com/dns-query";

    private static final String[] THREAT_FEED_URLS = new String[] {
        "https://urlhaus.abuse.ch/downloads/hostfile/",
        "https://phishing.army/download/phishing_army_blocklist.txt",
        "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext",
        "https://v.firebog.net/hosts/Easyprivacy.txt"
    };

    private static final String THREAT_CACHE_FILE = "studio_proxy_threat_feed.txt";
    private static final long FEED_REFRESH_INTERVAL_MS = 12L * 60L * 60L * 1000L; // 12 hours
    private static final long DNS_CACHE_TTL_MS = 5L * 60L * 1000L; // 5 minutes
    private static final int MAX_BLOCKLIST_ENTRIES = 120_000;

    /** Legitimate Termux, Linux, and developer domains that must never be false-positived. */
    private static final Set<String> SAFE_ALLOWLIST = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "packages.termux.dev", "packages-cf.termux.dev", "grimler.se", "mirrors.tuna.tsinghua.edu.cn",
        "tur.kcubeterm.com", "github.com", "raw.githubusercontent.com", "objects.githubusercontent.com",
        "api.github.com", "huggingface.co", "hf.co", "cdn-lfs.huggingface.co", "cdn-lfs-us-1.huggingface.co",
        "pypi.org", "files.pythonhosted.org", "registry.npmjs.org", "crates.io", "static.crates.io",
        "deb.debian.org", "security.debian.org", "archive.ubuntu.com", "ports.ubuntu.com",
        "dl-cdn.alpinelinux.org", "dns.quad9.net", "security.cloudflare-dns.com",
        "api.openai.com", "generativelanguage.googleapis.com", "openrouter.ai", "api.groq.com",
        "api.deepseek.com", "hacker-news.firebaseio.com"
    )));

    /** Precomputed dot-prefixed suffixes for zero-allocation subdomain checks during feed loading. */
    private static final String[] SAFE_ALLOWLIST_DOT_SUFFIXES;
    static {
        SAFE_ALLOWLIST_DOT_SUFFIXES = new String[SAFE_ALLOWLIST.size()];
        int idx = 0;
        for (String safe : SAFE_ALLOWLIST) {
            SAFE_ALLOWLIST_DOT_SUFFIXES[idx++] = "." + safe;
        }
    }

    /** Built-in baseline malware/phishing/cryptojacking domains active immediately offline. */
    private static final Set<String> BUILTIN_THREAT_DOMAINS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "malware.testcategory.com", "eicar.org", "testsafebrowsing.appspot.com",
        "coinhive.com", "coin-hive.com", "authedmine.com", "cryptoloot.pro", "minero.cc",
        "webminepool.com", "jsecoin.com", "ppoi.org", "monerominer.rocks", "browsermine.com"
    )));

    /**
     * Built-in cross-app mobile attribution, fingerprinting, ad-SDK, and telemetry domains used by
     * third-party Android apps and embedded SDKs to track users across apps.
     */
    private static final Set<String> BUILTIN_CROSS_APP_TRACKER_DOMAINS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        // Google / Firebase / AdMob cross-app measurement & ad networks
        "doubleclick.net", "adservice.google.com", "pagead2.googlesyndication.com",
        "googleadservices.com", "google-analytics.com", "analytics.google.com",
        "app-measurement.com", "firebase-settings.crashlytics.com", "crashlyticsreports-pa.googleapis.com",
        "firebasedynamiclinks.googleapis.com", "admob.com",
        // Meta / Facebook / Instagram cross-app SDK & pixel
        "ads.facebook.com", "pixel.facebook.com", "an.facebook.com", "connect.facebook.net",
        // TikTok / ByteDance cross-app SDK & telemetry
        "ads.tiktok.com", "analytics.tiktok.com", "business-api.tiktok.com",
        "log-va.tiktokv.com", "mon.tiktokv.com", "log.byteoversea.com", "pangolin-sdk-toutiao.com",
        // Cross-app mobile attribution & deep-link fingerprinting SDKs
        "branch.io", "app.link", "bnc.lt", "adjust.com", "adj.st", "adjust.world",
        "appsflyer.com", "onelink.me", "appsflyersdk.com", "kochava.com", "singular.net", "sng.link",
        // Mobile ad SDKs & mediation networks
        "applovin.com", "applvn.com", "unityads.unity3d.com", "cdp.cloud.unity3d.com",
        "supersonicads.com", "ironsrc.mobi", "is.com", "vungle.com", "liftoff.io",
        "chartboost.com", "inmobi.com", "rayjump.com", "mintegral.com", "startappservice.com",
        // Cross-app push/engagement & behavioral analytics SDKs
        "onesignal.com", "braze.com", "iad-01.braze.com", "appboy.com", "clevertap-prod.com", "wzrkt.com",
        "mixpanel.com", "segment.io", "segment.com", "amplitude.com", "flurry.com",
        "hotjar.com", "fullstory.com", "clarity.ms", "mouseflow.com", "leanplum.com", "iterable.com",
        // Programmatic ad exchanges & verification trackers
        "scorecardresearch.com", "quantserve.com", "taboola.com", "outbrain.com",
        "criteo.com", "criteo.net", "rubiconproject.com", "pubmatic.com", "adnxs.com", "openx.net",
        "moatads.com", "adsafeprotected.com", "doubleverify.com", "casalemedia.com", "indexww.com",
        // OEM & OS cross-app telemetry beacons
        "telemetry.mozilla.org", "vortex.data.microsoft.com", "watson.telemetry.microsoft.com",
        "metrics.icloud.com", "appmetrica.yandex.ru", "appmetrica.yandex.net", "mc.yandex.ru",
        "tracking.miui.com", "data.mistat.xiaomi.com", "smetrics.samsung.com",
        "metrics.data.hicloud.com", "adsfs.oppomobile.com", "tr.snapchat.com", "sc-analytics.appspot.com"
    )));

    private static final Set<String> STRIPPED_HEADERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "x-forwarded-for", "x-real-ip", "via", "forwarded", "client-ip", "x-client-ip",
        "true-client-ip", "cf-connecting-ip", "referer", "dnt", "sec-gpc", "proxy-connection",
        "proxy-authorization", "x-requested-with", "x-att-deviceid", "x-wap-profile",
        "x-uidh", "x-network-info", "x-iorg-bs", "sec-ch-ua", "sec-ch-ua-mobile",
        "sec-ch-ua-platform", "sec-ch-ua-full-version-list", "sec-ch-ua-arch", "sec-ch-ua-model"
    )));

    /** Cross-app click IDs and campaign tracking parameters stripped from URLs. */
    private static final Set<String> CROSS_APP_TRACKING_PARAMS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "fbclid", "gclid", "dclid", "gbraid", "wbraid", "msclkid", "ttclid", "twclid",
        "igshid", "igsh", "mc_eid", "yclid", "_hsenc", "_hsmi", "mkt_tok", "vero_id",
        "oly_enc_id", "oly_anon_id", "rb_clickid", "s_kwcid", "_branch_match_id", "_branch_referrer",
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id"
    )));

    private static final AtomicBoolean sAppWideSelectorInstalled = new AtomicBoolean(false);

    private static final class DnsCacheEntry {
        final @Nullable InetAddress address;
        final boolean blockedByDoh;
        final long expiresAtMs;

        DnsCacheEntry(@Nullable InetAddress address, boolean blockedByDoh, long expiresAtMs) {
            this.address = address;
            this.blockedByDoh = blockedByDoh;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final ExecutorService sLifecycleExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "StudioProtectiveProxy-Lifecycle");
        t.setDaemon(true);
        return t;
    });

    private static volatile StudioProtectiveProxyServer sInstance;

    private final Context mAppContext;
    private final AtomicBoolean mRunning = new AtomicBoolean(false);
    private final AtomicLong mProxiedCount = new AtomicLong(0);
    private final AtomicLong mBlockedCount = new AtomicLong(0);
    private final Set<String> mDynamicBlocklist = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final ConcurrentHashMap<String, DnsCacheEntry> mDnsCache = new ConcurrentHashMap<>();
    private final LinkedList<String> mRecentBlocks = new LinkedList<>();
    private final AtomicBoolean mFeedSyncing = new AtomicBoolean(false);
    private final AtomicBoolean mCacheLoadScheduled = new AtomicBoolean(false);

    @Nullable private ServerSocket mServerSocket;
    @Nullable private Thread mAcceptThread;
    @Nullable private ExecutorService mWorkerPool;
    private volatile int mBoundPort = -1;

    private StudioProtectiveProxyServer(@NonNull Context context) {
        this.mAppContext = context.getApplicationContext();
        scheduleCachedThreatFeedLoad();
    }

    private void scheduleCachedThreatFeedLoad() {
        if (!mCacheLoadScheduled.compareAndSet(false, true)) return;
        sLifecycleExecutor.execute(this::loadCachedThreatFeed);
    }

    @NonNull
    public static StudioProtectiveProxyServer getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (StudioProtectiveProxyServer.class) {
                if (sInstance == null) {
                    sInstance = new StudioProtectiveProxyServer(context);
                }
            }
        }
        return sInstance;
    }

    /* ------------------------------------------------------------------------------------ */
    /* Lifecycle & Configuration                                                            */
    /* ------------------------------------------------------------------------------------ */

    public synchronized int start() {
        if (mRunning.get() && mServerSocket != null && !mServerSocket.isClosed()) {
            syncTermuxProxyConfig(mAppContext);
            return mBoundPort;
        }
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            try {
                ss.bind(new InetSocketAddress("127.0.0.1", DEFAULT_LISTEN_PORT));
            } catch (IOException busy) {
                ss.bind(new InetSocketAddress("127.0.0.1", 0));
            }
            mServerSocket = ss;
            mBoundPort = ss.getLocalPort();
            mRunning.set(true);
            mWorkerPool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "StudioProxyWorker");
                t.setDaemon(true);
                return t;
            });

            mAcceptThread = new Thread(this::acceptLoop, "StudioProtectiveProxy-Accept");
            mAcceptThread.setDaemon(true);
            mAcceptThread.start();

            Logger.logInfo(LOG_TAG, "Protective proxy active on 127.0.0.1:" + mBoundPort);
            syncTermuxProxyConfig(mAppContext);
            maybeRefreshThreatFeedsAsync(false);
            return mBoundPort;
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed starting protective proxy: " + t.getMessage());
            mRunning.set(false);
            mBoundPort = -1;
            return -1;
        }
    }

    public synchronized void stop() {
        mRunning.set(false);
        mBoundPort = -1;
        if (mServerSocket != null) {
            try { mServerSocket.close(); } catch (Throwable ignored) {}
            mServerSocket = null;
        }
        if (mWorkerPool != null) {
            mWorkerPool.shutdownNow();
            mWorkerPool = null;
        }
        mAcceptThread = null;
        syncTermuxProxyConfig(mAppContext);
    }

    public static void ensureRunningIfEnabledAsync(@NonNull Context context) {
        ensureRunningIfEnabledAsync(context, null);
    }

    public static void ensureRunningIfEnabledAsync(@NonNull Context context, @Nullable Runnable onComplete) {
        final Context appCtx = context.getApplicationContext();
        sLifecycleExecutor.execute(() -> {
            try {
                getInstance(appCtx).ensureRunningIfEnabled();
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Async protective proxy startup failed: " + t.getMessage());
            }
            if (onComplete != null) {
                try {
                    onComplete.run();
                } catch (Throwable ignored) {}
            }
        });
    }

    /**
     * Installs an app-wide JVM {@link java.net.ProxySelector} and system proxy properties so ALL
     * outbound HTTP/HTTPS/WebSocket traffic across the entire Android app (not just shell tools)
     * is automatically protected against trackers, fingerprinting headers, and malware by default.
     */
    public static void installAppWideProtection(@NonNull Context context) {
        final Context appCtx = context.getApplicationContext();
        migrateLegacyProxyPrefsOnce(appCtx);
        if (sAppWideSelectorInstalled.compareAndSet(false, true)) {
            final java.net.ProxySelector fallback = java.net.ProxySelector.getDefault();
            java.net.ProxySelector.setDefault(new java.net.ProxySelector() {
                @Override
                public List<java.net.Proxy> select(URI uri) {
                    if (uri != null) {
                        String scheme = uri.getScheme();
                        String host = uri.getHost();
                        if (scheme != null && host != null
                            && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)
                                || "ws".equalsIgnoreCase(scheme) || "wss".equalsIgnoreCase(scheme))
                            && !isLocalOrPrivateHost(host)
                            && StudioPrefsManager.isProxyTunnelEnabled(appCtx)) {
                            StudioProtectiveProxyServer srv = getInstance(appCtx);
                            if (!srv.isRunning()) {
                                ensureRunningIfEnabledAsync(appCtx);
                            }
                            int port = srv.mBoundPort > 0 ? srv.mBoundPort : DEFAULT_LISTEN_PORT;
                            return Collections.singletonList(
                                new java.net.Proxy(java.net.Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", port)));
                        }
                    }
                    if (fallback != null && uri != null) {
                        try {
                            return fallback.select(uri);
                        } catch (Throwable ignored) {}
                    }
                    return Collections.singletonList(java.net.Proxy.NO_PROXY);
                }

                @Override
                public void connectFailed(URI uri, java.net.SocketAddress sa, IOException ioe) {
                    if (fallback != null && uri != null && sa != null && ioe != null) {
                        try {
                            fallback.connectFailed(uri, sa, ioe);
                        } catch (Throwable ignored) {}
                    }
                }
            });
        }
        syncJvmProxyProperties(appCtx);
    }

    private static void syncJvmProxyProperties(@NonNull Context context) {
        try {
            boolean enabled = StudioPrefsManager.isProxyTunnelEnabled(context);
            StudioProtectiveProxyServer inst = sInstance;
            int port = (inst != null && inst.mBoundPort > 0) ? inst.mBoundPort : DEFAULT_LISTEN_PORT;
            if (enabled) {
                String p = String.valueOf(port);
                System.setProperty("http.proxyHost", "127.0.0.1");
                System.setProperty("http.proxyPort", p);
                System.setProperty("https.proxyHost", "127.0.0.1");
                System.setProperty("https.proxyPort", p);
                System.setProperty("http.nonProxyHosts", "localhost|127.*|[::1]|10.*|192.168.*|*.local");
            } else {
                System.clearProperty("http.proxyHost");
                System.clearProperty("http.proxyPort");
                System.clearProperty("https.proxyHost");
                System.clearProperty("https.proxyPort");
            }
        } catch (Throwable ignored) {}
    }

    public synchronized void ensureRunningIfEnabled() {
        installAppWideProtection(mAppContext);
        if (StudioPrefsManager.isProxyTunnelEnabled(mAppContext)) {
            if (!isRunning()) start();
            else syncTermuxProxyConfig(mAppContext);
        } else if (isRunning()) {
            stop();
        } else {
            syncTermuxProxyConfig(mAppContext);
        }
        syncJvmProxyProperties(mAppContext);
    }

    /**
     * One-time upgrade for existing installations that still hold the legacy broken default
     * ({@code studio_proxy_tunnel_enabled = false} + {@code socks5://127.0.0.1:9050} or port 8118).
     */
    private static void migrateLegacyProxyPrefsOnce(@NonNull Context context) {
        android.content.SharedPreferences sp = StudioPrefsManager.getSharedPreferences(context);
        if (sp.getBoolean(PREF_LEGACY_MIGRATED_V1, false)) return;
        String currentEp = StudioPrefsManager.safeGetString(sp, StudioPrefsManager.KEY_STUDIO_PROXY_ENDPOINT, "");
        if (currentEp == null) currentEp = "";
        boolean isLegacyDefault = currentEp.isEmpty()
            || "socks5://127.0.0.1:9050".equals(currentEp)
            || "http://127.0.0.1:8118".equals(currentEp);
        android.content.SharedPreferences.Editor ed = sp.edit().putBoolean(PREF_LEGACY_MIGRATED_V1, true);
        if (isLegacyDefault) {
            ed.putString(StudioPrefsManager.KEY_STUDIO_PROXY_ENDPOINT, DEFAULT_ENDPOINT);
            ed.putBoolean(StudioPrefsManager.KEY_STUDIO_PROXY_TUNNEL_ENABLED, true);
        }
        ed.apply();
    }

    public boolean isRunning() {
        return mRunning.get() && mServerSocket != null && !mServerSocket.isClosed();
    }

    public int getBoundPort() {
        return mBoundPort;
    }

    @NonNull
    public String getLocalEndpoint() {
        int port = mBoundPort > 0 ? mBoundPort : DEFAULT_LISTEN_PORT;
        return "http://127.0.0.1:" + port;
    }

    public long getProxiedCount() {
        return mProxiedCount.get();
    }

    public long getBlockedCount() {
        return mBlockedCount.get();
    }

    public int getThreatSignatureCount() {
        int base = BUILTIN_THREAT_DOMAINS.size()
            + (isCrossAppTrackerShieldEnabled(mAppContext) ? BUILTIN_CROSS_APP_TRACKER_DOMAINS.size() : 0);
        return base + mDynamicBlocklist.size();
    }

    @NonNull
    public List<String> getRecentBlocks() {
        synchronized (mRecentBlocks) {
            return new ArrayList<>(mRecentBlocks);
        }
    }

    public static boolean isDohMalwareFilterEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_DOH_MALWARE_FILTER, true);
    }

    public static boolean isCrossAppTrackerShieldEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_CROSS_APP_TRACKER_SHIELD, true);
    }

    public static boolean isStripHeadersEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_STRIP_HEADERS, true);
    }

    public static boolean isNormalizeUaEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_NORMALIZE_UA, false);
    }

    public static boolean isTorChainEnabled(@NonNull Context context) {
        return StudioPrefsManager.getSharedPreferences(context).getBoolean(PREF_TOR_CHAIN, false);
    }

    private volatile boolean mCachedTorReachable = false;
    private volatile long mLastTorProbeMs = 0L;
    private final AtomicBoolean mTorProbeRunning = new AtomicBoolean(false);

    public static boolean isLocalTorReachable() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", TOR_SOCKS_PORT), 250);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void refreshTorReachabilityAsyncIfStale() {
        long now = System.currentTimeMillis();
        if (now - mLastTorProbeMs < 15_000L) return;
        if (!mTorProbeRunning.compareAndSet(false, true)) return;
        sLifecycleExecutor.execute(() -> {
            try {
                mCachedTorReachable = isLocalTorReachable();
                mLastTorProbeMs = System.currentTimeMillis();
            } finally {
                mTorProbeRunning.set(false);
            }
        });
    }

    @NonNull
    public String getCompactStatusSummary() {
        if (!StudioPrefsManager.isProxyTunnelEnabled(mAppContext)) {
            return "Off · Tap to enable built-in protective proxy";
        }
        if (!isRunning()) {
            return "Starting protective proxy…";
        }
        boolean torOn = false;
        if (isTorChainEnabled(mAppContext)) {
            refreshTorReachabilityAsyncIfStale();
            torOn = mCachedTorReachable;
        }
        String tor = torOn ? " · Tor ON" : "";
        return "Active (" + getLocalEndpoint() + ") · " + mProxiedCount.get() + " proxied · "
            + mBlockedCount.get() + " blocked" + tor;
    }

    /**
     * Writes Termux shell profile ({@code $PREFIX/etc/profile.d/studio_proxy.sh}) and APT proxy
     * config ({@code $PREFIX/etc/apt/apt.conf.d/99studio-proxy}) so {@code pkg}, {@code apt},
     * {@code curl}, {@code wget}, {@code git}, {@code pip}, and {@code npm} all route through the
     * active protective proxy automatically.
     */
    public static void syncTermuxProxyConfig(@NonNull Context context) {
        try {
            File prefix = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH);
            if (!new File(prefix, "bin").isDirectory()) return;

            boolean enabled = StudioPrefsManager.isProxyTunnelEnabled(context);
            String endpoint = resolveEffectiveEndpoint(context);
            boolean active = enabled && StudioSessionEnvironment.isValidProxyEndpoint(endpoint);

            File profileDir = new File(prefix, "etc/profile.d");
            if (!profileDir.exists()) //noinspection ResultOfMethodCallIgnored
                profileDir.mkdirs();

            StringBuilder sh = new StringBuilder();
            sh.append("# Managed by Termux Studio Protective Proxy\n");
            if (active) {
                sh.append("export HTTP_PROXY='").append(endpoint).append("'\n");
                sh.append("export http_proxy='").append(endpoint).append("'\n");
                sh.append("export HTTPS_PROXY='").append(endpoint).append("'\n");
                sh.append("export https_proxy='").append(endpoint).append("'\n");
                sh.append("export ALL_PROXY='").append(endpoint).append("'\n");
                sh.append("export all_proxy='").append(endpoint).append("'\n");
                sh.append("export NO_PROXY='").append(StudioSessionEnvironment.NO_PROXY_VALUE).append("'\n");
                sh.append("export no_proxy='").append(StudioSessionEnvironment.NO_PROXY_VALUE).append("'\n");
            } else {
                sh.append("unset HTTP_PROXY http_proxy HTTPS_PROXY https_proxy ALL_PROXY all_proxy\n");
            }
            StudioBridgeSupport.writeFile(
                new File(profileDir, "studio_proxy.sh"),
                sh.toString().getBytes(StandardCharsets.UTF_8),
                0644);

            File aptConfDir = new File(prefix, "etc/apt/apt.conf.d");
            if (aptConfDir.isDirectory()) {
                File aptProxyFile = new File(aptConfDir, "99studio-proxy");
                if (active && (endpoint.startsWith("http://") || endpoint.startsWith("https://"))) {
                    String aptConf = "// Managed by Termux Studio Protective Proxy\n"
                        + "Acquire::http::Proxy \"" + endpoint + "\";\n"
                        + "Acquire::https::Proxy \"" + endpoint + "\";\n";
                    StudioBridgeSupport.writeFile(aptProxyFile, aptConf.getBytes(StandardCharsets.UTF_8), 0644);
                } else if (aptProxyFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    aptProxyFile.delete();
                }
            }
            StudioEnvironmentBridge.syncProxyEnvFile(context);
            syncJvmProxyProperties(context);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "Failed syncing Termux proxy config: " + t.getMessage());
        }
    }

    /** Non-blocking endpoint resolution safe to call on the UI thread during session creation. */
    @NonNull
    public static String resolveEffectiveEndpointFast(@NonNull Context context) {
        String configured = StudioPrefsManager.getProxyEndpoint(context);
        if (configured.equals("socks5://127.0.0.1:9050") && !isTorChainEnabled(context)) {
            StudioProtectiveProxyServer inst = sInstance;
            return inst != null ? inst.getLocalEndpoint() : DEFAULT_ENDPOINT;
        }
        if (configured.isEmpty()) {
            StudioProtectiveProxyServer inst = sInstance;
            return inst != null ? inst.getLocalEndpoint() : DEFAULT_ENDPOINT;
        }
        return configured;
    }

    @NonNull
    public static String resolveEffectiveEndpoint(@NonNull Context context) {
        String configured = StudioPrefsManager.getProxyEndpoint(context);
        // Migrate legacy unreachable default socks5://127.0.0.1:9050 cleanly to our live built-in proxy
        if (configured.equals("socks5://127.0.0.1:9050") && !isLocalTorReachable()) {
            StudioProtectiveProxyServer server = getInstance(context);
            return server.getLocalEndpoint();
        }
        return configured;
    }

    /* ------------------------------------------------------------------------------------ */
    /* Threat Feed Sync & Evaluation                                                        */
    /* ------------------------------------------------------------------------------------ */

    public void maybeRefreshThreatFeedsAsync(boolean force) {
        SharedPreferences sp = StudioPrefsManager.getSharedPreferences(mAppContext);
        long last = sp.getLong(PREF_FEED_LAST_SYNC_MS, 0L);
        if (!force && (System.currentTimeMillis() - last) < FEED_REFRESH_INTERVAL_MS && !mDynamicBlocklist.isEmpty()) {
            return;
        }
        if (!mFeedSyncing.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                refreshThreatFeedsBlocking();
            } finally {
                mFeedSyncing.set(false);
            }
        }, "StudioProxy-ThreatSync");
        t.setDaemon(true);
        t.start();
    }

    public int refreshThreatFeedsBlocking() {
        Set<String> fresh = new HashSet<>();
        for (String feedUrl : THREAT_FEED_URLS) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(feedUrl).openConnection(java.net.Proxy.NO_PROXY);
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", "Termux-Studio-Shield/1.0");
                if (conn.getResponseCode() != 200) continue;
                try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null && fresh.size() < MAX_BLOCKLIST_ENTRIES) {
                        String host = parseFeedLineToDomain(line);
                        if (host != null && !isAllowlisted(host)) {
                            fresh.add(host);
                        }
                    }
                }
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Threat feed fetch skipped (" + feedUrl + "): " + t.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        if (!fresh.isEmpty()) {
            mDynamicBlocklist.clear();
            mDynamicBlocklist.addAll(fresh);
            saveCachedThreatFeed(fresh);
            StudioPrefsManager.getSharedPreferences(mAppContext).edit()
                .putLong(PREF_FEED_LAST_SYNC_MS, System.currentTimeMillis())
                .apply();
            Logger.logInfo(LOG_TAG, "Loaded " + fresh.size() + " malware/phishing threat domains.");
        }
        return getThreatSignatureCount();
    }

    @Nullable
    private static String parseFeedLineToDomain(@NonNull String raw) {
        String s = raw.trim();
        if (s.isEmpty() || s.startsWith("#") || s.startsWith("!")) return null;
        int comment = s.indexOf('#');
        if (comment >= 0) s = s.substring(0, comment).trim();
        if (s.isEmpty()) return null;
        String[] parts = s.split("\\s+");
        String candidate = parts.length >= 2 && (parts[0].equals("0.0.0.0") || parts[0].equals("127.0.0.1"))
            ? parts[1] : parts[0];
        candidate = candidate.toLowerCase(Locale.ROOT).trim();
        if (candidate.endsWith(".")) candidate = candidate.substring(0, candidate.length() - 1);
        if (candidate.length() < 4 || candidate.length() > 253 || !candidate.contains(".")) return null;
        if (candidate.equals("localhost") || candidate.equals("localhost.localdomain") || candidate.endsWith(".local")) {
            return null;
        }
        for (int i = 0; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_')) {
                return null;
            }
        }
        return candidate;
    }

    private void loadCachedThreatFeed() {
        File cache = new File(mAppContext.getFilesDir(), THREAT_CACHE_FILE);
        if (!cache.isFile()) return;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(cache), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null && mDynamicBlocklist.size() < MAX_BLOCKLIST_ENTRIES) {
                String d = line.trim();
                if (!d.isEmpty() && !isAllowlisted(d)) mDynamicBlocklist.add(d);
            }
        } catch (Throwable ignored) {}
    }

    private void saveCachedThreatFeed(@NonNull Set<String> domains) {
        File cache = new File(mAppContext.getFilesDir(), THREAT_CACHE_FILE);
        try (FileOutputStream fos = new FileOutputStream(cache, false)) {
            StringBuilder sb = new StringBuilder(domains.size() * 24);
            for (String d : domains) {
                sb.append(d).append('\n');
            }
            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    private static boolean isAllowlisted(@NonNull String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if (SAFE_ALLOWLIST.contains(h)) return true;
        for (String dotSuffix : SAFE_ALLOWLIST_DOT_SUFFIXES) {
            if (h.endsWith(dotSuffix)) return true;
        }
        return false;
    }

    public static boolean isLocalOrPrivateHost(@NonNull String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if (h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1") || h.endsWith(".local")
            || h.startsWith("127.") || h.startsWith("10.") || h.startsWith("192.168.")) {
            return true;
        }
        if (h.startsWith("172.")) {
            String[] p = h.split("\\.");
            if (p.length == 4) {
                try {
                    int second = Integer.parseInt(p[1]);
                    return second >= 16 && second <= 31;
                } catch (NumberFormatException ignored) {}
            }
        }
        return false;
    }

    /** Checks exact domain + parent suffix match against malware and cross-app tracker blocklists. */
    @Nullable
    public String checkBlocklistReason(@NonNull String rawHost) {
        String host = rawHost.toLowerCase(Locale.ROOT).trim();
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty() || isLocalOrPrivateHost(host) || isAllowlisted(host)) return null;

        boolean blockTrackers = isCrossAppTrackerShieldEnabled(mAppContext);
        String cur = host;
        while (true) {
            if (BUILTIN_THREAT_DOMAINS.contains(cur)) {
                return "Blocked malware/phishing domain (" + cur + ")";
            }
            if (blockTrackers && BUILTIN_CROSS_APP_TRACKER_DOMAINS.contains(cur)) {
                return "Blocked cross-app tracker/SDK (" + cur + ")";
            }
            if (mDynamicBlocklist.contains(cur)) {
                return "Blocked by threat/tracker feed (" + cur + ")";
            }
            int dot = cur.indexOf('.');
            if (dot <= 0 || dot == cur.length() - 1) break;
            cur = cur.substring(dot + 1);
            if (!cur.contains(".")) break;
        }
        return null;
    }

    /**
     * Strips cross-app click-ID and attribution query parameters (such as {@code fbclid},
     * {@code gclid}, {@code ttclid}, {@code igshid}, {@code utm_*}, {@code _branch_match_id}) from
     * URLs shared into Termux Studio from other apps or sent over plain HTTP.
     */
    @NonNull
    public static String sanitizeCrossAppUrl(@NonNull Context context, @Nullable String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty() || !isCrossAppTrackerShieldEnabled(context)) {
            return rawUrl != null ? rawUrl : "";
        }
        int qIdx = rawUrl.indexOf('?');
        if (qIdx < 0 || qIdx == rawUrl.length() - 1) return rawUrl;

        int fragIdx = rawUrl.indexOf('#', qIdx);
        String base = rawUrl.substring(0, qIdx);
        String query = fragIdx >= 0 ? rawUrl.substring(qIdx + 1, fragIdx) : rawUrl.substring(qIdx + 1);
        String fragment = fragIdx >= 0 ? rawUrl.substring(fragIdx) : "";

        String cleanedQuery = stripTrackingQueryParams(query);
        return cleanedQuery.isEmpty() ? (base + fragment) : (base + "?" + cleanedQuery + fragment);
    }

    @NonNull
    private static String stripTrackingQueryParams(@NonNull String rawQuery) {
        if (rawQuery.isEmpty()) return "";
        String[] pairs = rawQuery.split("&");
        StringBuilder kept = new StringBuilder(rawQuery.length());
        for (String pair : pairs) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String key = (eq >= 0 ? pair.substring(0, eq) : pair).toLowerCase(Locale.ROOT).trim();
            if (CROSS_APP_TRACKING_PARAMS.contains(key) || key.startsWith("utm_")) {
                continue;
            }
            if (kept.length() > 0) kept.append('&');
            kept.append(pair);
        }
        return kept.toString();
    }

    private void recordBlocked(@NonNull String host, @NonNull String reason) {
        mBlockedCount.incrementAndGet();
        String entry = host + " — " + reason;
        synchronized (mRecentBlocks) {
            mRecentBlocks.addFirst(entry);
            while (mRecentBlocks.size() > 30) mRecentBlocks.removeLast();
        }
        try {
            StudioErrorLogManager.getInstance(mAppContext).record(
                StudioErrorLogManager.Severity.MEDIUM,
                "Proxy Shield",
                entry
            );
        } catch (Throwable ignored) {}
    }

    /* ------------------------------------------------------------------------------------ */
    /* Proxy Socket Accept & Request Handling                                               */
    /* ------------------------------------------------------------------------------------ */

    private void acceptLoop() {
        while (mRunning.get()) {
            ServerSocket ss = mServerSocket;
            if (ss == null || ss.isClosed()) break;
            try {
                Socket client = ss.accept();
                ExecutorService pool = mWorkerPool;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleClient(client));
                } else {
                    client.close();
                }
            } catch (IOException e) {
                if (mRunning.get()) {
                    Logger.logWarn(LOG_TAG, "Proxy accept error: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(@NonNull Socket client) {
        try {
            client.setSoTimeout(25_000);
            BufferedInputStream in = new BufferedInputStream(client.getInputStream(), 8192);
            OutputStream out = client.getOutputStream();

            String requestLine = readHttpLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split(" ");
            if (parts.length < 3) {
                sendError(out, 400, "Bad Request", "Malformed proxy request");
                return;
            }
            String method = parts[0].trim();
            String target = parts[1].trim();
            String version = parts[2].trim();

            List<String> headers = new ArrayList<>();
            String hostHeader = null;
            String line;
            while ((line = readHttpLine(in)) != null && !line.isEmpty()) {
                headers.add(line);
                if (line.regionMatches(true, 0, "Host:", 0, 5)) {
                    hostHeader = line.substring(5).trim();
                }
            }

            if ("CONNECT".equalsIgnoreCase(method)) {
                handleConnectTunnel(client, in, out, target);
            } else {
                handlePlainHttp(client, in, out, method, target, version, headers, hostHeader);
            }
        } catch (Throwable ignored) {
        } finally {
            try { client.close(); } catch (Throwable ignored) {}
        }
    }

    private void handleConnectTunnel(@NonNull Socket client, @NonNull BufferedInputStream clientIn,
                                     @NonNull OutputStream clientOut, @NonNull String target) throws IOException {
        String host = target;
        int port = 443;
        int colon = target.lastIndexOf(':');
        if (target.startsWith("[")) {
            int close = target.indexOf(']');
            if (close > 0) {
                host = target.substring(1, close);
                if (close + 1 < target.length() && target.charAt(close + 1) == ':') {
                    port = parsePort(target.substring(close + 2), 443);
                }
            }
        } else if (colon > 0) {
            host = target.substring(0, colon);
            port = parsePort(target.substring(colon + 1), 443);
        }

        String blockReason = checkBlocklistReason(host);
        if (blockReason != null) {
            recordBlocked(host, blockReason);
            sendError(clientOut, 403, "Forbidden", "Studio Protective Proxy: " + blockReason);
            return;
        }

        Socket upstream;
        try {
            upstream = openUpstreamSocket(host, port);
        } catch (BlockedByDohException dohBlocked) {
            recordBlocked(host, dohBlocked.getMessage() != null ? dohBlocked.getMessage() : "Blocked by Quad9 Malware DoH");
            sendError(clientOut, 403, "Forbidden", "Studio Protective Proxy: " + dohBlocked.getMessage());
            return;
        } catch (IOException connectErr) {
            sendError(clientOut, 502, "Bad Gateway", "Upstream connection failed: " + connectErr.getMessage());
            return;
        }

        mProxiedCount.incrementAndGet();
        try {
            clientOut.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: StudioShield\r\n\r\n"
                .getBytes(StandardCharsets.US_ASCII));
            clientOut.flush();
            client.setSoTimeout(0);
            upstream.setSoTimeout(0);
            relayBidirectional(client, clientIn, clientOut, upstream);
        } finally {
            try { upstream.close(); } catch (Throwable ignored) {}
        }
    }

    private void handlePlainHttp(@NonNull Socket client, @NonNull BufferedInputStream clientIn,
                                 @NonNull OutputStream clientOut, @NonNull String method,
                                 @NonNull String target, @NonNull String version,
                                 @NonNull List<String> headers, @Nullable String hostHeader) throws IOException {
        String host;
        int port = 80;
        String path = target;

        if (target.startsWith("http://") || target.startsWith("https://")) {
            try {
                URI uri = URI.create(target);
                host = uri.getHost();
                port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
                String rawPath = uri.getRawPath();
                path = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
                if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
            } catch (Throwable t) {
                sendError(clientOut, 400, "Bad Request", "Invalid URI");
                return;
            }
        } else if (hostHeader != null && !hostHeader.isEmpty()) {
            int colon = hostHeader.lastIndexOf(':');
            if (colon > 0 && !hostHeader.endsWith("]")) {
                host = hostHeader.substring(0, colon);
                port = parsePort(hostHeader.substring(colon + 1), 80);
            } else {
                host = hostHeader;
            }
        } else {
            sendError(clientOut, 400, "Bad Request", "Missing Host header");
            return;
        }

        if (host == null || host.isEmpty()) {
            sendError(clientOut, 400, "Bad Request", "Missing target host");
            return;
        }

        String blockReason = checkBlocklistReason(host);
        if (blockReason != null) {
            recordBlocked(host, blockReason);
            sendError(clientOut, 403, "Forbidden", "Studio Protective Proxy: " + blockReason);
            return;
        }

        Socket upstream;
        try {
            upstream = openUpstreamSocket(host, port);
        } catch (BlockedByDohException dohBlocked) {
            recordBlocked(host, dohBlocked.getMessage() != null ? dohBlocked.getMessage() : "Blocked by Quad9 Malware DoH");
            sendError(clientOut, 403, "Forbidden", "Studio Protective Proxy: " + dohBlocked.getMessage());
            return;
        } catch (IOException connectErr) {
            sendError(clientOut, 502, "Bad Gateway", "Upstream connection failed: " + connectErr.getMessage());
            return;
        }

        if (isCrossAppTrackerShieldEnabled(mAppContext)) {
            int qPos = path.indexOf('?');
            if (qPos >= 0 && qPos + 1 < path.length()) {
                String cleanQ = stripTrackingQueryParams(path.substring(qPos + 1));
                path = cleanQ.isEmpty() ? path.substring(0, qPos) : (path.substring(0, qPos + 1) + cleanQ);
            }
        }

        mProxiedCount.incrementAndGet();
        try {
            boolean strip = isStripHeadersEnabled(mAppContext);
            boolean normUa = isNormalizeUaEnabled(mAppContext);

            StringBuilder req = new StringBuilder();
            req.append(method).append(' ').append(path).append(' ').append(version).append("\r\n");
            boolean sawHost = false;
            boolean sawUa = false;
            for (String h : headers) {
                int idx = h.indexOf(':');
                if (idx <= 0) continue;
                String name = h.substring(0, idx).trim();
                String lower = name.toLowerCase(Locale.ROOT);
                if (lower.equals("host")) sawHost = true;
                if (strip && STRIPPED_HEADERS.contains(lower)) continue;
                if (lower.equals("connection")) {
                    req.append("Connection: close\r\n");
                    continue;
                }
                if (lower.equals("user-agent") && normUa) {
                    req.append("User-Agent: Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0\r\n");
                    sawUa = true;
                    continue;
                }
                req.append(h).append("\r\n");
            }
            if (!sawHost) {
                req.append("Host: ").append(host).append(port == 80 ? "" : ":" + port).append("\r\n");
            }
            if (normUa && !sawUa) {
                req.append("User-Agent: Mozilla/5.0 (X11; Linux x86_64; rv:128.0) Gecko/20100101 Firefox/128.0\r\n");
            }
            if (strip) {
                req.append("DNT: 1\r\nSec-GPC: 1\r\n");
            }
            req.append("Connection: close\r\n\r\n");

            OutputStream upOut = upstream.getOutputStream();
            upOut.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            upOut.flush();

            client.setSoTimeout(30_000);
            upstream.setSoTimeout(30_000);
            relayBidirectional(client, clientIn, clientOut, upstream);
        } finally {
            try { upstream.close(); } catch (Throwable ignored) {}
        }
    }

    private void relayBidirectional(@NonNull Socket client, @NonNull InputStream clientIn,
                                    @NonNull OutputStream clientOut, @NonNull Socket upstream) {
        ExecutorService pool = mWorkerPool;
        if (pool == null || pool.isShutdown()) return;

        Thread upToClient = new Thread(() -> copyQuietly(getInputQuietly(upstream), clientOut, client), "ProxyRelay-Down");
        upToClient.setDaemon(true);
        upToClient.start();
        copyQuietly(clientIn, getOutputQuietly(upstream), upstream);
        try {
            upToClient.join(30_000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    @Nullable
    private static InputStream getInputQuietly(@NonNull Socket s) {
        try { return s.getInputStream(); } catch (IOException e) { return null; }
    }

    @Nullable
    private static OutputStream getOutputQuietly(@NonNull Socket s) {
        try { return s.getOutputStream(); } catch (IOException e) { return null; }
    }

    private static void copyQuietly(@Nullable InputStream in, @Nullable OutputStream out, @NonNull Socket outSocket) {
        if (in == null || out == null) return;
        byte[] buf = new byte[16_384];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try { outSocket.shutdownOutput(); } catch (Throwable ignored) {}
        }
    }

    /* ------------------------------------------------------------------------------------ */
    /* Upstream Socket Opening (Tor SOCKS5h Chain + Quad9/Cloudflare DoH Malware Filter)    */
    /* ------------------------------------------------------------------------------------ */

    private static final class BlockedByDohException extends IOException {
        BlockedByDohException(String message) { super(message); }
    }

    @NonNull
    private Socket openUpstreamSocket(@NonNull String host, int port) throws IOException {
        // 1. If Tor onion chaining is enabled and local Tor is running, route via Tor SOCKS5h (remote DNS)
        if (!isLocalOrPrivateHost(host) && isTorChainEnabled(mAppContext) && isLocalTorReachable()) {
            return openViaSocks5h("127.0.0.1", TOR_SOCKS_PORT, host, port);
        }

        // 2. Otherwise resolve via Quad9/Cloudflare Malware-Blocking DoH when enabled
        InetAddress resolved = null;
        if (!isLocalOrPrivateHost(host) && !isNumericIp(host) && isDohMalwareFilterEnabled(mAppContext)) {
            resolved = resolveViaMalwareBlockingDoh(host);
        }

        Socket sock = new Socket();
        if (resolved != null) {
            sock.connect(new InetSocketAddress(resolved, port), 12_000);
        } else {
            sock.connect(new InetSocketAddress(host, port), 12_000);
        }
        return sock;
    }

    /** Connects through a SOCKS5h proxy (RFC 1928) using domain-name ATYP=0x03 so zero DNS leaks locally. */
    @NonNull
    private static Socket openViaSocks5h(@NonNull String proxyHost, int proxyPort,
                                         @NonNull String targetHost, int targetPort) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(proxyHost, proxyPort), 10_000);
        s.setSoTimeout(15_000);
        OutputStream out = s.getOutputStream();
        InputStream in = s.getInputStream();

        // Greeting: VER=5, NMETHODS=1, NO AUTH=0
        out.write(new byte[] { 0x05, 0x01, 0x00 });
        out.flush();
        byte[] greetResp = readExact(in, 2);
        if (greetResp[0] != 0x05 || greetResp[1] != 0x00) {
            s.close();
            throw new IOException("Tor SOCKS5 handshake rejected");
        }

        byte[] hostBytes = targetHost.getBytes(StandardCharsets.UTF_8);
        if (hostBytes.length > 255) {
            s.close();
            throw new IOException("Hostname too long for SOCKS5");
        }
        ByteArrayOutputStream req = new ByteArrayOutputStream();
        req.write(0x05); // VER
        req.write(0x01); // CMD = CONNECT
        req.write(0x00); // RSV
        req.write(0x03); // ATYP = DOMAINNAME (SOCKS5h)
        req.write(hostBytes.length);
        req.write(hostBytes);
        req.write((targetPort >> 8) & 0xFF);
        req.write(targetPort & 0xFF);
        out.write(req.toByteArray());
        out.flush();

        byte[] head = readExact(in, 4);
        if (head[1] != 0x00) {
            s.close();
            throw new IOException("Tor SOCKS5 connect error code " + (head[1] & 0xFF));
        }
        int atyp = head[3] & 0xFF;
        if (atyp == 0x01) readExact(in, 4 + 2);
        else if (atyp == 0x04) readExact(in, 16 + 2);
        else if (atyp == 0x03) {
            int len = in.read();
            if (len > 0) readExact(in, len + 2);
        }
        return s;
    }

    @NonNull
    private static byte[] readExact(@NonNull InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n == -1) throw new IOException("Unexpected EOF during SOCKS5 handshake");
            off += n;
        }
        return buf;
    }

    /**
     * Resolves {@code host} over encrypted RFC 8484 DNS-over-HTTPS using Quad9 Malware-Blocking
     * ({@code dns.quad9.net}) with fallback to Cloudflare Security ({@code security.cloudflare-dns.com}).
     * Throws {@link BlockedByDohException} if the security resolver sinkholes the domain.
     */
    @Nullable
    private InetAddress resolveViaMalwareBlockingDoh(@NonNull String host) throws BlockedByDohException {
        String key = host.toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        DnsCacheEntry cached = mDnsCache.get(key);
        if (cached != null && now < cached.expiresAtMs) {
            if (cached.blockedByDoh) {
                throw new BlockedByDohException("Malware/phishing domain blocked by Quad9 Security DoH");
            }
            return cached.address;
        }

        for (String dohUrl : new String[] { DOH_QUAD9, DOH_CLOUDFLARE_SEC }) {
            try {
                byte[] query = buildDnsQueryA(key);
                HttpURLConnection conn = (HttpURLConnection) new URL(dohUrl).openConnection(java.net.Proxy.NO_PROXY);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                conn.setRequestProperty("Content-Type", "application/dns-message");
                conn.setRequestProperty("Accept", "application/dns-message");
                try (DataOutputStream dos = new DataOutputStream(conn.getOutputStream())) {
                    dos.write(query);
                    dos.flush();
                }
                if (conn.getResponseCode() != 200) {
                    conn.disconnect();
                    continue;
                }
                ByteArrayOutputStream resp = new ByteArrayOutputStream();
                try (InputStream is = conn.getInputStream()) {
                    byte[] b = new byte[1024];
                    int n;
                    while ((n = is.read(b)) != -1) resp.write(b, 0, n);
                } finally {
                    conn.disconnect();
                }
                byte[] wire = resp.toByteArray();
                DohParseResult parsed = parseDnsResponseA(wire);
                if (parsed.sinkholed) {
                    mDnsCache.put(key, new DnsCacheEntry(null, true, now + DNS_CACHE_TTL_MS));
                    throw new BlockedByDohException("Malware/phishing domain blocked by Security DoH (" + key + ")");
                }
                if (parsed.address != null) {
                    mDnsCache.put(key, new DnsCacheEntry(parsed.address, false, now + DNS_CACHE_TTL_MS));
                    return parsed.address;
                }
            } catch (BlockedByDohException b) {
                throw b;
            } catch (Throwable ignored) {
                // Try next DoH resolver or fall back to system DNS
            }
        }
        return null;
    }

    private static byte[] buildDnsQueryA(@NonNull String host) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x12); out.write(0x34); // ID
        out.write(0x01); out.write(0x00); // RD=1 standard query
        out.write(0x00); out.write(0x01); // QDCOUNT=1
        out.write(0x00); out.write(0x00); // ANCOUNT=0
        out.write(0x00); out.write(0x00); // NSCOUNT=0
        out.write(0x00); out.write(0x00); // ARCOUNT=0
        for (String label : host.split("\\.")) {
            byte[] lb = label.getBytes(StandardCharsets.US_ASCII);
            out.write(lb.length);
            out.write(lb);
        }
        out.write(0x00);
        out.write(0x00); out.write(0x01); // QTYPE = A
        out.write(0x00); out.write(0x01); // QCLASS = IN
        return out.toByteArray();
    }

    private static final class DohParseResult {
        final @Nullable InetAddress address;
        final boolean sinkholed;

        DohParseResult(@Nullable InetAddress address, boolean sinkholed) {
            this.address = address;
            this.sinkholed = sinkholed;
        }
    }

    @NonNull
    private static DohParseResult parseDnsResponseA(@NonNull byte[] wire) {
        if (wire.length < 12) return new DohParseResult(null, false);
        int flags = ((wire[2] & 0xFF) << 8) | (wire[3] & 0xFF);
        int rcode = flags & 0x0F;
        int qdCount = ((wire[4] & 0xFF) << 8) | (wire[5] & 0xFF);
        int anCount = ((wire[6] & 0xFF) << 8) | (wire[7] & 0xFF);

        // Quad9 returns NXDOMAIN (rcode=3) with 0 answers for blocked malware domains; however normal typos
        // also return NXDOMAIN, so only treat explicit 0.0.0.0 sinkhole answers as definite malware blocks here
        // (and still let NXDOMAIN fail naturally).
        if (rcode != 0 || anCount == 0) return new DohParseResult(null, false);

        int pos = 12;
        for (int i = 0; i < qdCount; i++) {
            pos = skipDnsName(wire, pos);
            if (pos < 0 || pos + 4 > wire.length) return new DohParseResult(null, false);
            pos += 4;
        }
        for (int i = 0; i < anCount; i++) {
            pos = skipDnsName(wire, pos);
            if (pos < 0 || pos + 10 > wire.length) return new DohParseResult(null, false);
            int type = ((wire[pos] & 0xFF) << 8) | (wire[pos + 1] & 0xFF);
            int rdLen = ((wire[pos + 8] & 0xFF) << 8) | (wire[pos + 9] & 0xFF);
            pos += 10;
            if (pos + rdLen > wire.length) return new DohParseResult(null, false);
            if (type == 1 && rdLen == 4) {
                byte[] ip = Arrays.copyOfRange(wire, pos, pos + 4);
                if (ip[0] == 0 && ip[1] == 0 && ip[2] == 0 && ip[3] == 0) {
                    return new DohParseResult(null, true); // 0.0.0.0 malware sinkhole!
                }
                try {
                    return new DohParseResult(InetAddress.getByAddress(ip), false);
                } catch (Throwable ignored) {}
            }
            pos += rdLen;
        }
        return new DohParseResult(null, false);
    }

    private static int skipDnsName(@NonNull byte[] wire, int pos) {
        int safety = 0;
        while (pos < wire.length && safety++ < 64) {
            int len = wire[pos] & 0xFF;
            if (len == 0) return pos + 1;
            if ((len & 0xC0) == 0xC0) return pos + 2;
            pos += 1 + len;
        }
        return -1;
    }

    private static boolean isNumericIp(@NonNull String host) {
        if (host.contains(":")) return true; // IPv6
        String[] p = host.split("\\.");
        if (p.length != 4) return false;
        for (String seg : p) {
            try {
                int v = Integer.parseInt(seg);
                if (v < 0 || v > 255) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    private static String readHttpLine(@NonNull InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int prev = -1;
        int cur;
        while ((cur = in.read()) != -1) {
            if (cur == '\n') {
                byte[] bytes = baos.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') len--;
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (baos.size() < 8192) baos.write(cur);
            prev = cur;
        }
        if (baos.size() == 0 && prev == -1) return null;
        return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static int parsePort(@NonNull String raw, int fallback) {
        try {
            int p = Integer.parseInt(raw.trim());
            return (p >= 1 && p <= 65535) ? p : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void sendError(@NonNull OutputStream out, int code, @NonNull String status, @NonNull String body) {
        try {
            byte[] bodyBytes = (body + "\n").getBytes(StandardCharsets.UTF_8);
            String resp = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + bodyBytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.US_ASCII));
            out.write(bodyBytes);
            out.flush();
        } catch (Throwable ignored) {}
    }
}
