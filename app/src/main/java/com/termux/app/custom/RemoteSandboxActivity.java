package com.termux.app.custom;

import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.net.http.SslError;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.ListPopupWindow;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.termux.R;
import com.termux.app.TermuxActivity;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Process-isolated viewer for the web interface of a connected server (Open WebUI, SillyTavern,
 * KoboldCpp, llama.cpp server, custom dashboards...).
 * <p>
 * Declared with {@code android:process=":remote_sandbox"}: the {@link WebView} renderer, cookies and storage
 * live in their own process and their own data directory ({@code remote_sandbox_isolated}), so a page can
 * never touch the main Termux process. It only receives names and URLs through the launching intent: no
 * credentials, no references to terminal sessions.
 */
public class RemoteSandboxActivity extends AppCompatActivity {

    public static final String EXTRA_NAMES = "com.termux.app.custom.extra.SANDBOX_NAMES";
    public static final String EXTRA_URLS = "com.termux.app.custom.extra.SANDBOX_URLS";
    public static final String EXTRA_SELECTED = "com.termux.app.custom.extra.SANDBOX_SELECTED";

    private static final String DATA_DIRECTORY_SUFFIX = "remote_sandbox_isolated";
    private static boolean sDataDirectorySuffixSet = false;

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mProbeExecutor = Executors.newSingleThreadExecutor();

    private final List<String> mNames = new ArrayList<>();
    private final List<String> mUrls = new ArrayList<>();
    private int mSelected = 0;

    private FrameLayout mWebContainer;
    private WebView mWebView;
    private ProgressBar mProgress;
    private TextView mTitle;
    private TextView mStatus;
    private View mStatusDot;
    private MaterialButton mSwitchButton;
    private StudioThemeEngine.Palette mPalette;
    private volatile boolean mDestroyed = false;
    /** Scheme + host + port of the page being shown: navigation is restricted to it. */
    private String mAllowedOrigin = "";

    /**
     * {@link WebView#setDataDirectorySuffix} is mandatory when WebView is used in a secondary process
     * (API 28+) and throws {@link IllegalStateException} once any WebView exists in the process, so it is
     * called before anything else and guarded against being called twice (activity re-creation).
     */
    private static void configureWebViewProcess() {
        if (sDataDirectorySuffixSet) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                WebView.setDataDirectorySuffix(DATA_DIRECTORY_SUFFIX);
            } catch (IllegalStateException ignored) {
                // A WebView was already created in this process: the first suffix stays in effect.
            }
        }
        sDataDirectorySuffixSet = true;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        configureWebViewProcess(); // BEFORE any WebView is initialised in this process
        StudioThemeEngine.applyThemeOverlay(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_remote_sandbox);
        StudioThemeEngine.applySystemBars(this, StudioThemeEngine.CHARCOAL_BG);

        mPalette = StudioThemeEngine.getActivePalette(this);
        mWebContainer = findViewById(R.id.sandbox_web_container);
        mProgress = findViewById(R.id.sandbox_progress);
        mTitle = findViewById(R.id.sandbox_title);
        mStatus = findViewById(R.id.sandbox_status);
        mStatusDot = findViewById(R.id.sandbox_status_dot);
        mSwitchButton = findViewById(R.id.sandbox_switch);
        MaterialButton reloadButton = findViewById(R.id.sandbox_reload);
        MaterialButton returnButton = findViewById(R.id.sandbox_return);

        styleControlBar(reloadButton, returnButton);

        mSwitchButton.setOnClickListener(v -> showServerDropdown());
        reloadButton.setOnClickListener(v -> reload());
        returnButton.setOnClickListener(v -> returnToTerminal());

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (mWebView != null && mWebView.canGoBack()) mWebView.goBack();
                else finish();
            }
        });

        if (!readServers(getIntent().getExtras())) {
            Toast.makeText(this, "No server interface to show", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        createWebView();
        showServer(mSelected);
        StudioFontHelper.applyGlobalFont(this, getWindow().getDecorView());
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (readServers(intent.getExtras())) showServer(mSelected);
    }

    private boolean readServers(@Nullable Bundle extras) {
        if (extras == null) return false;
        ArrayList<String> names = extras.getStringArrayList(EXTRA_NAMES);
        ArrayList<String> urls = extras.getStringArrayList(EXTRA_URLS);
        if (names == null || urls == null || urls.isEmpty() || names.size() != urls.size()) return false;
        mNames.clear();
        mUrls.clear();
        for (int i = 0; i < urls.size(); i++) {
            String url = urls.get(i);
            if (isHttpUrl(url)) {
                mNames.add(names.get(i));
                mUrls.add(url);
            }
        }
        if (mUrls.isEmpty()) return false;
        mSelected = Math.max(0, Math.min(extras.getInt(EXTRA_SELECTED, 0), mUrls.size() - 1));
        return true;
    }

    private static boolean isHttpUrl(@Nullable String url) {
        if (url == null) return false;
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        return ("http".equals(scheme) || "https".equals(scheme)) && uri.getHost() != null;
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Control bar                                                                              */
    /* ---------------------------------------------------------------------------------------- */

    private void styleControlBar(@NonNull MaterialButton reload, @NonNull MaterialButton back) {
        View bar = findViewById(R.id.sandbox_bar);
        float radius = StudioThemeEngine.dpToPx(this, StudioDialogs.CORNER_DP);
        GradientDrawable barBackground = new GradientDrawable();
        barBackground.setShape(GradientDrawable.RECTANGLE);
        barBackground.setColor(ContextCompat.getColor(this, R.color.charcoal_surface));
        barBackground.setCornerRadii(new float[]{0f, 0f, 0f, 0f, radius, radius, radius, radius});
        bar.setBackground(barBackground);

        for (MaterialButton button : new MaterialButton[]{mSwitchButton, reload, back}) {
            button.setBackgroundTintList(ColorStateList.valueOf(mPalette.container));
            button.setTextColor(mPalette.onContainer);
            button.setRippleColor(ColorStateList.valueOf((mPalette.onContainer & 0x00FFFFFF) | 0x33000000));
        }
        mProgress.setProgressTintList(ColorStateList.valueOf(mPalette.primary));
        mProgress.setProgressBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this, R.color.charcoal_bg)));
        mSwitchButton.setVisibility(View.VISIBLE);
        setStatus(false, "Connecting\u2026");
    }

    private void setStatus(boolean reachable, @NonNull String text) {
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(reachable ? mPalette.primary : ContextCompat.getColor(this, R.color.text_secondary_charcoal));
        mStatusDot.setBackground(dot);
        mStatus.setText(text);
    }

    private void showServerDropdown() {
        if (mNames.size() <= 1) {
            Toast.makeText(this, "Only one server interface is connected", Toast.LENGTH_SHORT).show();
            return;
        }
        final ListPopupWindow popup = new ListPopupWindow(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, mNames) {
            @NonNull
            @Override
            public View getView(int position, @Nullable View convertView, @NonNull ViewGroup parent) {
                TextView view = (TextView) super.getView(position, convertView, parent);
                view.setTextColor(position == mSelected ? mPalette.primaryLight : ContextCompat.getColor(getContext(), R.color.text_primary_charcoal));
                view.setPadding(StudioThemeEngine.dpToPx(getContext(), 24), StudioThemeEngine.dpToPx(getContext(), 14),
                    StudioThemeEngine.dpToPx(getContext(), 24), StudioThemeEngine.dpToPx(getContext(), 14));
                view.setTypeface(StudioFontHelper.resolveTypeface(getContext()));
                return view;
            }
        };
        popup.setAdapter(adapter);
        popup.setAnchorView(mSwitchButton);
        popup.setModal(true);
        popup.setWidth(StudioThemeEngine.dpToPx(this, 280));
        popup.setBackgroundDrawable(StudioDialogs.roundedSurface(this, ContextCompat.getColor(this, R.color.charcoal_surface_high)));
        popup.setOnItemClickListener((parent, view, position, id) -> {
            popup.dismiss();
            showServer(position);
        });
        popup.show();
    }

    private void returnToTerminal() {
        startActivity(TermuxActivity.newInstance(this));
        finish();
    }



    /* ---------------------------------------------------------------------------------------- */
    /* Sandboxed WebView                                                                        */
    /* ---------------------------------------------------------------------------------------- */

    private void createWebView() {
        if (mWebView != null) {
            mWebContainer.removeView(mWebView);
            mWebView.destroy();
        }
        mWebView = new WebView(this);
        mWebView.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mWebView.setBackgroundColor(ContextCompat.getColor(this, R.color.charcoal_bg));

        WebSettings settings = mWebView.getSettings();
        settings.setJavaScriptEnabled(true);   // chat UIs are SPAs using fetch / WebSocket / SSE streaming
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        //noinspection deprecation
        settings.setAllowFileAccessFromFileURLs(false);
        //noinspection deprecation
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setSupportMultipleWindows(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setGeolocationEnabled(false);
        settings.setSaveFormData(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        // Cookies live in this process' isolated data directory only.
        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(mWebView, false);

        mWebView.setDownloadListener((url, userAgent, contentDisposition, mimetype, contentLength) ->
            Toast.makeText(this, "Downloads are disabled inside the sandbox", Toast.LENGTH_SHORT).show());

        mWebView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                mProgress.setProgress(newProgress);
                mProgress.setVisibility(newProgress >= 100 ? View.INVISIBLE : View.VISIBLE);
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                request.deny(); // no camera / microphone / clipboard-style grants for remote pages
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                callback.invoke(origin, false, false);
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, android.os.Message resultMsg) {
                return false;
            }
        });

        mWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (originOf(uri).equals(mAllowedOrigin)) return false;
                Toast.makeText(RemoteSandboxActivity.this,
                    "Blocked navigation to " + uri.getHost() + " (outside the sandboxed server)", Toast.LENGTH_SHORT).show();
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                mProgress.setVisibility(View.VISIBLE);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                probeServer();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) setStatus(false, "Unreachable \u2013 is the server / tunnel still up?");
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.cancel(); // never proceed past a certificate problem
                setStatus(false, "TLS certificate rejected");
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // The renderer died (OOM / crash): rebuild the view instead of taking the activity down.
                createWebView();
                showServer(mSelected);
                return true;
            }
        });

        mWebContainer.addView(mWebView);
    }

    @NonNull
    private static String originOf(@NonNull Uri uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme();
        int port = uri.getPort();
        if (port == -1) port = "https".equals(scheme) ? 443 : 80;
        return scheme + "://" + uri.getHost() + ":" + port;
    }

    private void showServer(int index) {
        if (mUrls.isEmpty() || mWebView == null) return;
        mSelected = Math.max(0, Math.min(index, mUrls.size() - 1));
        String url = mUrls.get(mSelected);
        mAllowedOrigin = originOf(Uri.parse(url));
        mTitle.setText(mNames.get(mSelected));
        mSwitchButton.setEnabled(mNames.size() > 1);
        setStatus(false, "Connecting to " + url);
        mWebView.loadUrl(url);
        probeServer();
    }

    private void reload() {
        if (mWebView == null) return;
        setStatus(false, "Reloading\u2026");
        mWebView.reload();
        probeServer();
    }

    /** TCP reachability check of the current server (loopback tunnel or LAN host), off the UI thread. */
    private void probeServer() {
        if (mUrls.isEmpty()) return;
        final String url = mUrls.get(mSelected);
        final Uri uri = Uri.parse(url);
        mProbeExecutor.execute(() -> {
            boolean reachable;
            try (Socket socket = new Socket()) {
                int port = uri.getPort() != -1 ? uri.getPort() : ("https".equals(uri.getScheme()) ? 443 : 80);
                socket.connect(new InetSocketAddress(uri.getHost(), port), 1500);
                reachable = true;
            } catch (Exception e) {
                reachable = false;
            }
            final boolean result = reachable;
            mMainHandler.post(() -> {
                if (mDestroyed) return;
                setStatus(result, result ? "Connected \u00b7 " + url : "Unreachable \u00b7 " + url);
            });
        });
    }



    @Override
    protected void onPause() {
        super.onPause();
        if (mWebView != null) mWebView.onPause();
        CookieManager.getInstance().flush();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mWebView != null) mWebView.onResume();
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        mProbeExecutor.shutdownNow();
        mMainHandler.removeCallbacksAndMessages(null);
        if (mWebView != null) {
            mWebContainer.removeView(mWebView);
            mWebView.destroy();
            mWebView = null;
        }
        super.onDestroy();
        // This process exists only for the sandbox: end it so no page state outlives the viewer and the
        // next launch always starts from a clean process with the current theme.
        if (isFinishing()) {
            CookieManager.getInstance().flush();
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }
}
