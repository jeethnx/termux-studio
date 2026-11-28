package com.termux.app.custom;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.style.ForegroundColorSpan;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * <b>Byte Mixer</b> — Universal Interactive Canvas, All-Media Player, Sandboxed GUI/UI Code
 * Environment, and Raw Code / Hex Inspector.
 *
 * <p>Provides three integrated tabs inside a strict local sandbox ({@code https://sandbox.bytemixer.studio/}
 * with external network &amp; arbitrary file access blocked):</p>
 * <ul>
 *   <li><b>Canvas / UI</b>: Renders HTML/CSS/JS/JSX GUIs, interactive 2D/WebGL Canvas with drawing,
 *       shapes, grid, zoom &amp; pixel eyedropper, SVG, Markdown (GFM tables + tasks), JSON trees &amp; grids,
 *       sortable CSV/TSV tables + charts, Archives (ZIP/TAR/GZ), SQLite schemas &amp; rows, PDF pages,
 *       all Image types, Audio with live WebAudio spectrum canvas, and Video with frame-grab to Canvas.</li>
 *   <li><b>Sandbox</b>: Live editable code &amp; Canvas scratchpad with instant hot-reload into the
 *       sandboxed Canvas/UI stage and optional save-back to disk.</li>
 *   <li><b>Raw Code / Hex</b>: Syntax-highlighted source view with line numbers, wrap toggle, and
 *       universal binary header + Hex/ASCII byte inspection for any file type.</li>
 * </ul>
 */
public final class StudioCodePreviewDialog {

    public static final String SANDBOX_ORIGIN = "https://sandbox.bytemixer.studio/";
    private static final String SANDBOX_HOST = "sandbox.bytemixer.studio";
    private static final String MEDIA_PATH = "/__media__";

    public enum CodeType {
        // Web, Canvas & Sandboxed GUI
        CANVAS("CANVAS", false, "text/html"),
        HTML("HTML", false, "text/html"),
        SVG("SVG", false, "image/svg+xml"),
        CSS("CSS", false, "text/css"),
        JAVASCRIPT("JS / UI", false, "application/javascript"),
        // Documents & Structured Data
        MARKDOWN("MARKDOWN", false, "text/markdown"),
        JSON("JSON", false, "application/json"),
        CSV("CSV", false, "text/csv"),
        XML("XML", false, "application/xml"),
        YAML("YAML / CFG", false, "text/yaml"),
        // Source Code & Languages
        PYTHON("PYTHON", false, "text/x-python"),
        SHELL("SHELL", false, "text/x-shellscript"),
        JAVA_KT("JAVA / KT", false, "text/x-java"),
        C_CPP("C / SYS", false, "text/x-c"),
        CODE("CODE", false, "text/plain"),
        // Images & Vector
        PNG("PNG", true, "image/png"),
        JPEG("JPEG", true, "image/jpeg"),
        GIF("GIF", true, "image/gif"),
        WEBP("WEBP", true, "image/webp"),
        BMP("BMP", true, "image/bmp"),
        ICO("ICO", true, "image/x-icon"),
        HEIF("HEIF / AVIF", true, "image/heif"),
        // Audio Media
        MP3("MP3", true, "audio/mpeg"),
        WAV("WAV", true, "audio/wav"),
        OGG("OGG", true, "audio/ogg"),
        FLAC("FLAC", true, "audio/flac"),
        M4A("M4A / AAC", true, "audio/mp4"),
        // Video Media
        MP4("MP4", true, "video/mp4"),
        WEBM("WEBM", true, "video/webm"),
        MKV("VIDEO", true, "video/x-matroska"),
        // Documents, Databases, Archives & Raw Binary
        PDF("PDF", true, "application/pdf"),
        SQLITE("SQLITE", true, "application/vnd.sqlite3"),
        ARCHIVE("ARCHIVE", true, "application/zip"),
        BINARY("BINARY", true, "application/octet-stream");

        public final String label;
        public final boolean isBinary;
        public final String mimeType;

        CodeType(String label, boolean isBinary, String mimeType) {
            this.label = label;
            this.isBinary = isBinary;
            this.mimeType = mimeType;
        }

        public boolean isRasterImage() {
            return this == PNG || this == JPEG || this == GIF || this == WEBP
                || this == BMP || this == ICO || this == HEIF;
        }

        public boolean isAudio() {
            return this == MP3 || this == WAV || this == OGG || this == FLAC || this == M4A;
        }

        public boolean isVideo() {
            return this == MP4 || this == WEBM || this == MKV;
        }
    }

    private enum ActiveTab {
        CANVAS_UI,
        SANDBOX,
        RAW_CODE
    }

    private static final int MAX_PDF_PAGES = 30;
    private static final int MAX_HEX_DUMP_BYTES = 8192;

    private final Activity mActivity;
    private CodeType mCodeType;
    @Nullable private String mRawCode;
    @Nullable private final byte[] mBinaryBytes;
    @Nullable private final File mSourceFile;
    @Nullable private final String mDisplayTitle;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mRenderExecutor = Executors.newSingleThreadExecutor();
    private final List<Bitmap> mPdfBitmaps = new ArrayList<>();
    private final List<String> mConsoleLogs = Collections.synchronizedList(new ArrayList<>());

    private Dialog mDialog;
    private View mHeaderView;
    private View mFooterView;
    private TextView mBadgeView;
    private WebView mWebView;
    private ScrollView mPdfScrollView;
    private View mSandboxContainer;
    private View mPureCodeContainer;
    private EditText mSandboxEditor;
    private TextView mConsoleStatusTv;
    private TextView mTabAssembled;
    private TextView mTabSandbox;
    private TextView mTabPureCode;
    private TextView mWrapToggleBtn;
    private TextView mHexToggleBtn;
    private TextView mFullscreenBtn;
    private TextView mCodeTextView;
    private HorizontalScrollView mCodeHScroll;
    private File mTempPdfFile;
    @Nullable private byte[] mTranscodedPngBytes;

    private boolean mWordWrap = true;
    private boolean mShowHexInRaw = false;
    private boolean mIsFullscreen = false;
    private ActiveTab mActiveTab = ActiveTab.CANVAS_UI;
    private int mAssembledBodyHeightPx = -1;
    private int mPureCodeBodyHeightPx = -1;
    private boolean mReadyDispatched = false;
    private boolean mDismissed = false;

    /** Text/code payload constructor. */
    public StudioCodePreviewDialog(@NonNull Activity activity,
                                   @NonNull CodeType codeType,
                                   @NonNull String rawCode) {
        this(activity, codeType, rawCode, null, null, null);
    }

    /** Full multi-format constructor (text, binary bytes, or local file). */
    public StudioCodePreviewDialog(@NonNull Activity activity,
                                   @NonNull CodeType codeType,
                                   @Nullable String rawCode,
                                   @Nullable byte[] binaryBytes,
                                   @Nullable File sourceFile,
                                   @Nullable String displayTitle) {
        mActivity = activity;
        mCodeType = codeType;
        mRawCode = rawCode;
        mBinaryBytes = binaryBytes;
        mSourceFile = sourceFile;
        mDisplayTitle = displayTitle;
        mShowHexInRaw = codeType.isBinary;
    }

    @SuppressLint("SetJavaScriptEnabled")
    public void preRenderAndShow(@Nullable Runnable onReadyToShow, @Nullable Runnable onClosed) {
        if (mActivity.isFinishing() || mActivity.isDestroyed()) {
            if (onReadyToShow != null) onReadyToShow.run();
            if (onClosed != null) onClosed.run();
            return;
        }

        // Load text from sourceFile if text mode was opened directly via file reference
        if (!mCodeType.isBinary && mRawCode == null && mSourceFile != null && mSourceFile.isFile()) {
            byte[] fileBytes = readPayloadBytes(1024 * 1024);
            mRawCode = fileBytes != null ? new String(fileBytes, StandardCharsets.UTF_8) : "";
        }

        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(mActivity);
        final int accent = palette.primary;
        final int bgCard = 0xFF1B1E23;
        final int bgDeep = StudioThemeEngine.CHARCOAL_BG;
        final int textPrimary = 0xFFE6EDF3;
        final int textSecondary = 0xFF9BA3AF;

        mDialog = new Dialog(mActivity);
        mDialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        mDialog.setCanceledOnTouchOutside(true);
        mDialog.setCancelable(true);

        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(bgCard);
        rootBg.setCornerRadius(dp(28));
        rootBg.setStroke(dp(1), (accent & 0x00FFFFFF) | 0x66000000);
        root.setBackground(rootBg);
        root.setClipToOutline(true);

        // --- Header row ---
        LinearLayout header = new LinearLayout(mActivity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(14), dp(12), dp(12), dp(10));
        header.setBackgroundColor(bgDeep);
        mHeaderView = header;

        TextView badge = new TextView(mActivity);
        badge.setText(mCodeType.label);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(0xFF0E1114);
        badge.setMaxLines(1);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(accent);
        badgeBg.setCornerRadius(dp(99));
        badge.setBackground(badgeBg);
        mBadgeView = badge;
        header.addView(badge);

        LinearLayout toggleGroup = new LinearLayout(mActivity);
        toggleGroup.setOrientation(LinearLayout.HORIZONTAL);
        toggleGroup.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable toggleBg = new GradientDrawable();
        toggleBg.setColor(0xFF1C2026);
        toggleBg.setCornerRadius(dp(99));
        toggleBg.setStroke(dp(1), 0x33FFFFFF);
        toggleGroup.setBackground(toggleBg);
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        toggleLp.leftMargin = dp(7);
        toggleGroup.setLayoutParams(toggleLp);

        mTabAssembled = createSegmentButton("Canvas / UI");
        mTabSandbox = createSegmentButton("Sandbox");
        mTabPureCode = createSegmentButton(mCodeType.isBinary ? "Raw / Hex" : "Raw Code");
        toggleGroup.addView(mTabAssembled);
        toggleGroup.addView(mTabSandbox);
        toggleGroup.addView(mTabPureCode);
        header.addView(toggleGroup);

        View spacer = new View(mActivity);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        mFullscreenBtn = createHeaderAction("⤢", textPrimary, 0xFF232830);
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fsLp.rightMargin = dp(5);
        mFullscreenBtn.setLayoutParams(fsLp);
        mFullscreenBtn.setOnClickListener(v -> {
            mIsFullscreen = !mIsFullscreen;
            mFullscreenBtn.setText(mIsFullscreen ? "⤡" : "⤢");
            applyDialogWindowBounds();
        });
        header.addView(mFullscreenBtn);

        TextView copyBtn = createHeaderAction("Copy", textPrimary, 0xFF232830);
        copyBtn.setOnClickListener(v -> copyActiveText());
        header.addView(copyBtn);

        TextView closeBtn = createHeaderAction("✕", textPrimary, 0xFF2A2024);
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        closeLp.leftMargin = dp(5);
        closeBtn.setLayoutParams(closeLp);
        closeBtn.setOnClickListener(v -> dismissSafely());
        header.addView(closeBtn);

        root.addView(header, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View topDiv = new View(mActivity);
        topDiv.setBackgroundColor(0x22FFFFFF);
        root.addView(topDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        // --- Body ---
        FrameLayout body = new FrameLayout(mActivity);
        body.setBackgroundColor(bgCard);

        final Runnable dispatchReady = () -> {
            if (mReadyDispatched || mDismissed) return;
            mReadyDispatched = true;
            if (mActivity.isFinishing() || mActivity.isDestroyed()) {
                if (onReadyToShow != null) onReadyToShow.run();
                if (onClosed != null) onClosed.run();
                return;
            }
            if (onReadyToShow != null) onReadyToShow.run();
            if (mDialog != null && !mDialog.isShowing()) {
                try {
                    mDialog.show();
                    applyDialogWindowBounds();
                } catch (Throwable ignored) {}
            }
        };

        // Always create the sandboxed WebView so even PDF/Binary sessions can run interactive Sandbox code!
        mWebView = createSandboxedWebView(bgDeep, dispatchReady);
        body.addView(mWebView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (mCodeType == CodeType.PDF) {
            mPdfScrollView = new ScrollView(mActivity);
            mPdfScrollView.setBackgroundColor(bgDeep);
            mPdfScrollView.setFillViewport(true);
            LinearLayout pagesCol = new LinearLayout(mActivity);
            pagesCol.setOrientation(LinearLayout.VERTICAL);
            pagesCol.setPadding(dp(12), dp(12), dp(12), dp(20));
            mPdfScrollView.addView(pagesCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            body.addView(mPdfScrollView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            mWebView.setVisibility(View.GONE);
            renderPdfPagesAsync(pagesCol, accent, dispatchReady);
        }

        // --- Sandbox Live Code / GUI / Canvas Editor Tab ---
        mSandboxContainer = buildSandboxEditorTab(accent, bgDeep, textPrimary, textSecondary);
        mSandboxContainer.setVisibility(View.GONE);
        body.addView(mSandboxContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // --- Raw Code / Hex Inspection Tab ---
        mPureCodeContainer = buildRawCodeAndHexTab(accent, bgDeep, textPrimary, textSecondary);
        mPureCodeContainer.setVisibility(View.GONE);
        body.addView(mPureCodeContainer, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(body, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // --- Footer bar ---
        View botDiv = new View(mActivity);
        botDiv.setBackgroundColor(0x22FFFFFF);
        root.addView(botDiv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout footer = new LinearLayout(mActivity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(16), dp(10), dp(14), dp(12));
        footer.setBackgroundColor(bgDeep);
        mFooterView = footer;

        TextView stats = new TextView(mActivity);
        stats.setText(buildFooterSummary());
        stats.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        stats.setTextColor(textSecondary);
        stats.setMaxLines(1);
        stats.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        statsLp.rightMargin = dp(10);
        footer.addView(stats, statsLp);

        TextView doneBtn = createHeaderAction("Return to ~ $", 0xFF0E1114, accent);
        doneBtn.setTypeface(Typeface.DEFAULT_BOLD);
        doneBtn.setMaxLines(1);
        doneBtn.setOnClickListener(v -> dismissSafely());
        footer.addView(doneBtn);

        root.addView(footer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mTabAssembled.setOnClickListener(v -> switchTab(ActiveTab.CANVAS_UI, accent, textSecondary));
        mTabSandbox.setOnClickListener(v -> switchTab(ActiveTab.SANDBOX, accent, textSecondary));
        mTabPureCode.setOnClickListener(v -> switchTab(ActiveTab.RAW_CODE, accent, textSecondary));
        switchTab(ActiveTab.CANVAS_UI, accent, textSecondary);

        StudioFontHelper.applyGlobalFont(mActivity, root);
        mCodeTextView.setTypeface(Typeface.MONOSPACE);
        if (mSandboxEditor != null) mSandboxEditor.setTypeface(Typeface.MONOSPACE);

        mDialog.setContentView(root);
        mDialog.setOnDismissListener(d -> {
            mDismissed = true;
            mHandler.removeCallbacksAndMessages(null);
            destroyWebView();
            recyclePdfResources();
            mRenderExecutor.shutdownNow();
            if (onClosed != null) onClosed.run();
        });

        if (mCodeType != CodeType.PDF) {
            loadInitialCanvasOrMediaContent(accent, dispatchReady);
            mHandler.postDelayed(dispatchReady, 950L);
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @NonNull
    private WebView createSandboxedWebView(int bgDeep, @NonNull Runnable dispatchReady) {
        WebView wv = new WebView(mActivity);
        wv.setBackgroundColor(bgDeep);
        wv.setVerticalScrollBarEnabled(true);
        wv.setHorizontalScrollBarEnabled(true);

        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setAllowFileAccessFromFileURLs(false);
        ws.setAllowUniversalAccessFromFileURLs(false);
        ws.setGeolocationEnabled(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(mCodeType == CodeType.HTML || mCodeType == CodeType.SVG
            || mCodeType == CodeType.CANVAS || mCodeType.isRasterImage());
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setSupportZoom(true);

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                if (cm != null) {
                    String entry = "[" + cm.messageLevel().name() + " L" + cm.lineNumber() + "] " + cm.message();
                    if (mConsoleLogs.size() < 200) mConsoleLogs.add(entry);
                    if (mConsoleStatusTv != null) {
                        mHandler.post(() -> {
                            if (mConsoleStatusTv != null) {
                                mConsoleStatusTv.setText("Sandbox Console (" + mConsoleLogs.size() + "): " + cm.message());
                            }
                        });
                    }
                }
                return true;
            }
        });

        wv.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null) return null;
                Uri uri = request.getUrl();
                String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
                if ("data".equals(scheme) || "blob".equals(scheme) || "about".equals(scheme)) {
                    return null;
                }
                if (SANDBOX_HOST.equalsIgnoreCase(uri.getHost()) && MEDIA_PATH.equals(uri.getPath())) {
                    return serveSandboxedMediaPayload(request);
                }
                // Block all external HTTP/HTTPS/WS/file/content requests to enforce airtight sandbox isolation!
                Map<String, String> headers = new HashMap<>();
                headers.put("Access-Control-Allow-Origin", "*");
                headers.put("X-Byte-Mixer-Sandbox", "isolated");
                return new WebResourceResponse(
                    "text/plain", "UTF-8", 403, "Blocked by Byte Mixer Sandbox",
                    headers, new ByteArrayInputStream(new byte[0]));
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if ((mCodeType.isRasterImage() || mCodeType.isAudio() || mCodeType.isVideo())
                    && mAssembledBodyHeightPx > 0) {
                    mHandler.postDelayed(dispatchReady, 45L);
                    return;
                }
                try {
                    view.evaluateJavascript(
                        "(function(){var b=document.body,e=document.documentElement;"
                            + "return Math.ceil(Math.max(b?b.scrollHeight:0,b?b.offsetHeight:0,e?e.scrollHeight:0));})();",
                        result -> {
                            if (result != null) {
                                try {
                                    float cssH = Float.parseFloat(result.replace("\"", "").trim());
                                    if (cssH > 20f) {
                                        float density = mActivity.getResources().getDisplayMetrics().density;
                                        mAssembledBodyHeightPx = Math.round(cssH * density) + dp(24);
                                    }
                                } catch (Throwable ignored) {}
                            }
                            if (mReadyDispatched && mActiveTab == ActiveTab.CANVAS_UI) {
                                applyDialogWindowBounds();
                            } else {
                                dispatchReady.run();
                            }
                        }
                    );
                } catch (Throwable ignored) {
                    mHandler.postDelayed(dispatchReady, 55L);
                }
            }
        });
        return wv;
    }

    @Nullable
    private WebResourceResponse serveSandboxedMediaPayload(@NonNull WebResourceRequest req) {
        try {
            String mime = mTranscodedPngBytes != null ? "image/png" : mCodeType.mimeType;
            byte[] mem = mTranscodedPngBytes != null ? mTranscodedPngBytes : mBinaryBytes;
            Map<String, String> headers = new HashMap<>();
            headers.put("Accept-Ranges", "bytes");
            headers.put("Access-Control-Allow-Origin", "*");

            if (mem != null && mem.length > 0) {
                return buildByteRangeResponse(mime, mem, req.getRequestHeaders(), headers);
            }
            if (mSourceFile != null && mSourceFile.isFile()) {
                long total = mSourceFile.length();
                String range = req.getRequestHeaders() != null ? req.getRequestHeaders().get("Range") : null;
                if (range == null && req.getRequestHeaders() != null) {
                    range = req.getRequestHeaders().get("range");
                }
                if (range != null && range.startsWith("bytes=") && total > 0) {
                    String spec = range.substring(6).trim();
                    int dash = spec.indexOf('-');
                    long start = 0;
                    long end = total - 1;
                    if (dash >= 0) {
                        String sPart = spec.substring(0, dash).trim();
                        String ePart = spec.substring(dash + 1).trim();
                        if (!sPart.isEmpty()) start = Math.max(0, Long.parseLong(sPart));
                        if (!ePart.isEmpty()) end = Math.min(total - 1, Long.parseLong(ePart));
                    }
                    if (start <= end && start < total) {
                        long sliceLen = end - start + 1;
                        FileInputStream fis = new FileInputStream(mSourceFile);
                        long skipped = 0;
                        while (skipped < start) {
                            long n = fis.skip(start - skipped);
                            if (n <= 0) break;
                            skipped += n;
                        }
                        headers.put("Content-Range", "bytes " + start + "-" + end + "/" + total);
                        headers.put("Content-Length", String.valueOf(sliceLen));
                        return new WebResourceResponse(mime, null, 206, "Partial Content",
                            headers, new BoundedInputStream(fis, sliceLen));
                    }
                }
                headers.put("Content-Length", String.valueOf(total));
                return new WebResourceResponse(mime, null, 200, "OK",
                    headers, new BufferedInputStream(new FileInputStream(mSourceFile), 16 * 1024));
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @NonNull
    private static WebResourceResponse buildByteRangeResponse(@NonNull String mime,
                                                              @NonNull byte[] bytes,
                                                              @Nullable Map<String, String> reqHeaders,
                                                              @NonNull Map<String, String> outHeaders) {
        String range = reqHeaders != null ? reqHeaders.get("Range") : null;
        if (range == null && reqHeaders != null) range = reqHeaders.get("range");
        if (range != null && range.startsWith("bytes=") && bytes.length > 0) {
            try {
                String spec = range.substring(6).trim();
                int dash = spec.indexOf('-');
                int start = 0;
                int end = bytes.length - 1;
                if (dash >= 0) {
                    String sPart = spec.substring(0, dash).trim();
                    String ePart = spec.substring(dash + 1).trim();
                    if (!sPart.isEmpty()) start = Math.max(0, Integer.parseInt(sPart));
                    if (!ePart.isEmpty()) end = Math.min(bytes.length - 1, Integer.parseInt(ePart));
                }
                if (start <= end && start < bytes.length) {
                    int len = end - start + 1;
                    outHeaders.put("Content-Range", "bytes " + start + "-" + end + "/" + bytes.length);
                    outHeaders.put("Content-Length", String.valueOf(len));
                    return new WebResourceResponse(mime, null, 206, "Partial Content",
                        outHeaders, new ByteArrayInputStream(bytes, start, len));
                }
            } catch (Throwable ignored) {}
        }
        outHeaders.put("Content-Length", String.valueOf(bytes.length));
        return new WebResourceResponse(mime, null, 200, "OK",
            outHeaders, new ByteArrayInputStream(bytes));
    }

    private static final class BoundedInputStream extends InputStream {
        private final InputStream mIn;
        private long mRemaining;

        BoundedInputStream(@NonNull InputStream in, long maxBytes) {
            mIn = in;
            mRemaining = maxBytes;
        }

        @Override
        public int read() throws java.io.IOException {
            if (mRemaining <= 0) return -1;
            int r = mIn.read();
            if (r >= 0) mRemaining--;
            return r;
        }

        @Override
        public int read(@NonNull byte[] b, int off, int len) throws java.io.IOException {
            if (mRemaining <= 0) return -1;
            int toRead = (int) Math.min(len, mRemaining);
            int n = mIn.read(b, off, toRead);
            if (n > 0) mRemaining -= n;
            return n;
        }

        @Override
        public void close() throws java.io.IOException {
            mIn.close();
        }
    }

    @NonNull
    private View buildSandboxEditorTab(int accent, int bgDeep, int textPrimary, int textSecondary) {
        LinearLayout box = new LinearLayout(mActivity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(bgDeep);

        LinearLayout bar = new LinearLayout(mActivity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(7), dp(12), dp(7));
        bar.setBackgroundColor(0xFF15181D);

        TextView label = new TextView(mActivity);
        label.setText("Sandboxed UI & Canvas Pad");
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        label.setTextColor(textSecondary);
        bar.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView presetBtn = createHeaderAction("Canvas Demo", textPrimary, 0xFF232830);
        presetBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        presetBtn.setOnClickListener(v -> {
            if (mSandboxEditor != null) {
                mSandboxEditor.setText(defaultCanvasSandboxTemplate(accent));
            }
        });
        bar.addView(presetBtn);

        if (!mCodeType.isBinary && mSourceFile != null && mSourceFile.isFile() && mSourceFile.canWrite()) {
            TextView saveBtn = createHeaderAction("Save", textPrimary, 0xFF232830);
            saveBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sLp.leftMargin = dp(6);
            saveBtn.setLayoutParams(sLp);
            saveBtn.setOnClickListener(v -> saveSandboxToSourceFile());
            bar.addView(saveBtn);
        }

        TextView runBtn = createHeaderAction("▶ Run in Sandbox", 0xFF0E1114, accent);
        runBtn.setTypeface(Typeface.DEFAULT_BOLD);
        runBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rLp.leftMargin = dp(6);
        runBtn.setLayoutParams(rLp);
        runBtn.setOnClickListener(v -> runSandboxLive(accent, textSecondary));
        bar.addView(runBtn);

        box.addView(bar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView editorScroll = new ScrollView(mActivity);
        editorScroll.setFillViewport(true);

        mSandboxEditor = new EditText(mActivity);
        mSandboxEditor.setBackgroundColor(0xFF101317);
        mSandboxEditor.setTextColor(0xFFE6EDF3);
        mSandboxEditor.setHintTextColor(0xFF6E7681);
        mSandboxEditor.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mSandboxEditor.setGravity(Gravity.TOP | Gravity.START);
        mSandboxEditor.setPadding(dp(14), dp(12), dp(14), dp(18));
        mSandboxEditor.setInputType(InputType.TYPE_CLASS_TEXT
            | InputType.TYPE_TEXT_FLAG_MULTI_LINE
            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        mSandboxEditor.setHorizontallyScrolling(false);

        String initialSandboxCode = (!mCodeType.isBinary && mRawCode != null && !mRawCode.trim().isEmpty())
            ? mRawCode
            : defaultCanvasSandboxTemplate(accent);
        mSandboxEditor.setText(initialSandboxCode);

        editorScroll.addView(mSandboxEditor, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(editorScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mConsoleStatusTv = new TextView(mActivity);
        mConsoleStatusTv.setText("Sandbox isolated · External network & filesystem blocked");
        mConsoleStatusTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        mConsoleStatusTv.setTextColor(textSecondary);
        mConsoleStatusTv.setSingleLine(true);
        mConsoleStatusTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        mConsoleStatusTv.setPadding(dp(12), dp(6), dp(12), dp(6));
        mConsoleStatusTv.setBackgroundColor(0xFF15181D);
        mConsoleStatusTv.setOnClickListener(v -> showFullConsoleDialog());
        box.addView(mConsoleStatusTv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return box;
    }

    private void runSandboxLive(int accent, int textSecondary) {
        if (mSandboxEditor == null || mWebView == null) return;
        String edited = mSandboxEditor.getText().toString();
        mConsoleLogs.clear();
        if (mConsoleStatusTv != null) {
            mConsoleStatusTv.setText("Running in isolated Byte Mixer Sandbox...");
        }

        // Infer best sandbox render type for live-edited code
        CodeType runType = inferSandboxCodeType(edited, mCodeType);
        if (!mCodeType.isBinary) {
            mRawCode = edited;
            mCodeType = runType;
            if (mBadgeView != null) mBadgeView.setText(runType.label);
            refreshRawCodeText();
        }

        if (mPdfScrollView != null) mPdfScrollView.setVisibility(View.GONE);
        String html = buildAssembledHtml(runType, edited, accent);
        mAssembledBodyHeightPx = dp(460);
        mWebView.loadDataWithBaseURL(SANDBOX_ORIGIN, html, "text/html", "UTF-8", null);
        switchTab(ActiveTab.CANVAS_UI, accent, textSecondary);
    }

    @NonNull
    private static CodeType inferSandboxCodeType(@NonNull String code, @NonNull CodeType current) {
        String trimmed = code.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("<!doctype") || lower.startsWith("<html") || lower.contains("<canvas")
            || lower.contains("<body") || lower.contains("<div") || lower.contains("<button")
            || lower.contains("<style") || lower.contains("<script")) {
            return CodeType.HTML;
        }
        if (lower.startsWith("<svg")) return CodeType.SVG;
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
            || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return CodeType.JSON;
        }
        if (!current.isBinary) return current;
        return CodeType.JAVASCRIPT;
    }

    private void saveSandboxToSourceFile() {
        if (mSandboxEditor == null || mSourceFile == null) return;
        try {
            byte[] out = mSandboxEditor.getText().toString().getBytes(StandardCharsets.UTF_8);
            try (FileOutputStream fos = new FileOutputStream(mSourceFile, false)) {
                fos.write(out);
            }
            mRawCode = mSandboxEditor.getText().toString();
            refreshRawCodeText();
            Toast.makeText(mActivity, "Saved to " + mSourceFile.getName(), Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(mActivity, "Save failed: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void showFullConsoleDialog() {
        String logDump;
        synchronized (mConsoleLogs) {
            logDump = mConsoleLogs.isEmpty()
                ? "No console output recorded yet."
                : android.text.TextUtils.join("\n", mConsoleLogs);
        }
        StudioDialogHelper.showThemedDialog(mActivity,
            StudioDialogHelper.newThemedBuilder(mActivity)
                .setTitle("Byte Mixer · Sandbox Console")
                .setMessage(logDump)
                .setPositiveButton("Close", null)
                .setNeutralButton("Clear", (d, w) -> {
                    mConsoleLogs.clear();
                    if (mConsoleStatusTv != null) mConsoleStatusTv.setText("Sandbox Console cleared");
                }));
    }

    @NonNull
    private View buildRawCodeAndHexTab(int accent, int bgDeep, int textPrimary, int textSecondary) {
        LinearLayout pureWrapper = new LinearLayout(mActivity);
        pureWrapper.setOrientation(LinearLayout.VERTICAL);
        pureWrapper.setBackgroundColor(bgDeep);

        LinearLayout pureSubBar = new LinearLayout(mActivity);
        pureSubBar.setOrientation(LinearLayout.HORIZONTAL);
        pureSubBar.setGravity(Gravity.CENTER_VERTICAL);
        pureSubBar.setPadding(dp(14), dp(6), dp(14), dp(6));
        pureSubBar.setBackgroundColor(0xFF15181D);

        TextView pureHint = new TextView(mActivity);
        pureHint.setText(mCodeType.isBinary ? "Binary Metadata & Hex Inspector" : "Raw Source & Byte Hex View");
        pureHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        pureHint.setTextColor(textSecondary);
        pureSubBar.addView(pureHint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!mCodeType.isBinary) {
            mHexToggleBtn = createHeaderAction("Mode: Code", textPrimary, 0xFF232830);
            mHexToggleBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hLp.rightMargin = dp(6);
            mHexToggleBtn.setLayoutParams(hLp);
            mHexToggleBtn.setOnClickListener(v -> {
                mShowHexInRaw = !mShowHexInRaw;
                mHexToggleBtn.setText(mShowHexInRaw ? "Mode: Hex" : "Mode: Code");
                refreshRawCodeText();
            });
            pureSubBar.addView(mHexToggleBtn);
        }

        mWrapToggleBtn = createHeaderAction("Wrap: ON", textPrimary, 0xFF232830);
        mWrapToggleBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        mWrapToggleBtn.setOnClickListener(v -> toggleWordWrap());
        pureSubBar.addView(mWrapToggleBtn);
        pureWrapper.addView(pureSubBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView codeVScroll = new ScrollView(mActivity);
        codeVScroll.setFillViewport(true);
        codeVScroll.setVerticalScrollBarEnabled(true);

        mCodeHScroll = new HorizontalScrollView(mActivity);
        mCodeHScroll.setFillViewport(true);
        mCodeHScroll.setHorizontalScrollBarEnabled(true);

        mCodeTextView = new TextView(mActivity);
        mCodeTextView.setTypeface(Typeface.MONOSPACE);
        mCodeTextView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        mCodeTextView.setLineSpacing(dp(2), 1.08f);
        mCodeTextView.setTextColor(0xFFE6EDF3);
        mCodeTextView.setPadding(dp(14), dp(12), dp(14), dp(18));
        mCodeTextView.setTextIsSelectable(true);
        mCodeTextView.setHorizontallyScrolling(false);

        refreshRawCodeText();

        mCodeHScroll.addView(mCodeTextView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        codeVScroll.addView(mCodeHScroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pureWrapper.addView(codeVScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        return pureWrapper;
    }

    private void refreshRawCodeText() {
        if (mCodeTextView == null) return;
        if (mCodeType.isBinary || mShowHexInRaw) {
            String binInfo = buildBinaryInspectionText();
            mCodeTextView.setText(binInfo);
            mPureCodeBodyHeightPx = estimateTextBodyHeightPx(binInfo);
        } else {
            String src = mRawCode != null ? mRawCode : "";
            String formatted = addLineNumbers(formatForPureView(mCodeType, src));
            mCodeTextView.setText(highlightCode(mCodeType, formatted));
            mPureCodeBodyHeightPx = estimateTextBodyHeightPx(formatted);
        }
    }

    @NonNull
    private static String addLineNumbers(@NonNull String code) {
        if (code.isEmpty()) return "";
        String[] lines = code.split("\n", -1);
        int width = Math.max(2, String.valueOf(lines.length).length());
        StringBuilder sb = new StringBuilder(code.length() + lines.length * (width + 4));
        String fmt = "%" + width + "d │ ";
        for (int i = 0; i < lines.length; i++) {
            sb.append(String.format(Locale.US, fmt, i + 1)).append(lines[i]);
            if (i + 1 < lines.length) sb.append('\n');
        }
        return sb.toString();
    }

    private void loadInitialCanvasOrMediaContent(int accent, @NonNull Runnable dispatchReady) {
        if (mCodeType.isRasterImage()) {
            loadRasterImageCanvasAsync(accent, dispatchReady);
        } else if (mCodeType.isAudio()) {
            loadAudioCanvasAsync(accent);
        } else if (mCodeType.isVideo()) {
            loadVideoCanvasAsync(accent);
        } else if (mCodeType == CodeType.ARCHIVE) {
            loadArchiveExplorerAsync(accent, dispatchReady);
        } else if (mCodeType == CodeType.SQLITE) {
            loadSqliteInspectorAsync(accent, dispatchReady);
        } else if (mCodeType == CodeType.BINARY) {
            String html = buildBinaryCanvasSummaryHtml(buildBinaryInspectionText(), accent);
            mWebView.loadDataWithBaseURL(SANDBOX_ORIGIN, html, "text/html", "UTF-8", null);
        } else {
            String htmlToRender = buildAssembledHtml(mCodeType, mRawCode != null ? mRawCode : "", accent);
            mWebView.loadDataWithBaseURL(SANDBOX_ORIGIN, htmlToRender, "text/html", "UTF-8", null);
        }
    }

    private void loadRasterImageCanvasAsync(int accent, @NonNull Runnable dispatchReady) {
        mRenderExecutor.execute(() -> {
            try {
                byte[] bytes = readPayloadBytes(20 * 1024 * 1024);
                if (bytes == null || bytes.length == 0) {
                    mHandler.post(dispatchReady);
                    return;
                }
                int outW = 0;
                int outH = 0;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                outW = opts.outWidth;
                outH = opts.outHeight;

                // Transcode HEIF/AVIF/ICO/BMP if needed so HTML5 <img> + <canvas> eyedropper always works
                if ((mCodeType == CodeType.HEIF || mCodeType == CodeType.ICO || mCodeType == CodeType.BMP)
                    || (outW <= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && mSourceFile != null && mSourceFile.isFile())) {
                    Bitmap decoded = null;
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && mSourceFile != null && mSourceFile.isFile()) {
                            decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(mSourceFile),
                                (decoder, info, src) -> decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE));
                        } else {
                            decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                        }
                        if (decoded != null) {
                            outW = decoded.getWidth();
                            outH = decoded.getHeight();
                            ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
                            decoded.compress(Bitmap.CompressFormat.PNG, 100, pngOut);
                            mTranscodedPngBytes = pngOut.toByteArray();
                            decoded.recycle();
                        }
                    } catch (Throwable ignored) {
                        if (decoded != null) decoded.recycle();
                    }
                }

                String dims = (outW > 0 && outH > 0) ? (outW + " × " + outH + " px") : mCodeType.label;
                DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
                if (outW > 0 && outH > 0) {
                    int maxContentW = Math.max(dp(220), dm.widthPixels - dp(64));
                    int displayW = Math.min(maxContentW, Math.max(dp(180), (int) (outW * dm.density)));
                    int displayH = Math.max(dp(140), (int) ((long) displayW * outH / outW));
                    mAssembledBodyHeightPx = displayH + dp(136);
                } else {
                    mAssembledBodyHeightPx = dp(360);
                }

                String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accent));
                String titleEsc = escapeHtml(mDisplayTitle != null ? mDisplayTitle : mCodeType.label);
                String html = buildInteractiveImageCanvasHtml(
                    SANDBOX_ORIGIN + "__media__", titleEsc, dims, formatBytes(getPayloadByteCount()), accentHex);

                mHandler.post(() -> {
                    if (mDismissed || mWebView == null) return;
                    mWebView.loadDataWithBaseURL(SANDBOX_ORIGIN, html, "text/html", "UTF-8", null);
                });
            } catch (Throwable t) {
                mHandler.post(dispatchReady);
            }
        });
    }

    private void loadAudioCanvasAsync(int accent) {
        mAssembledBodyHeightPx = dp(330);
        String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accent));
        String titleEsc = escapeHtml(mDisplayTitle != null ? mDisplayTitle : (mCodeType.label + " Audio"));
        String sizeStr = formatBytes(getPayloadByteCount());
        String html = buildAudioSpectrumCanvasHtml(SANDBOX_ORIGIN + "__media__", mCodeType.mimeType, titleEsc, sizeStr, accentHex);
        mWebView.loadDataWithBaseURL(SANDBOX_ORIGIN, html, "text/html", "UTF-8", null);
    }

    private void loadVideoCanvasAsync(int accent) {
        mAssembledBodyHeightPx = dp(430);
        String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accent));
        String titleEsc = escapeHtml(mDisplayTitle != null ? mDisplayTitle : (mCodeType.label + " Video"));
        String sizeStr = formatBytes(getPayloadByteCount());
        String html = buildVideoFrameCanvasHtml(SANDBOX_ORIGIN + "__media__", mCodeType.mimeType, titleEsc, sizeStr, accentHex);
        mWebView.loadDataWithBaseURL(SANDBOX_ORIGIN, html, "text/html", "UTF-8", null);
    }

    private void loadArchiveExplorerAsync(int accent, @NonNull Runnable dispatchReady) {
        mRenderExecutor.execute(() -> {
            String html = buildArchiveInspectorHtml(accent);
            mHandler.post(() -> {
                if (mDismissed || mWebView == null) {
                    dispatchReady.run();
                    return;
                }
                mWebView.loadDataWithBaseURL(SANDBOX_ORIGIN, html, "text/html", "UTF-8", null);
            });
        });
    }

    private void loadSqliteInspectorAsync(int accent, @NonNull Runnable dispatchReady) {
        mRenderExecutor.execute(() -> {
            String html = buildSqliteInspectorHtml(accent);
            mHandler.post(() -> {
                if (mDismissed || mWebView == null) {
                    dispatchReady.run();
                    return;
                }
                mWebView.loadDataWithBaseURL(SANDBOX_ORIGIN, html, "text/html", "UTF-8", null);
            });
        });
    }

    @NonNull
    private String buildArchiveInspectorHtml(int accent) {
        String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accent));
        StringBuilder rows = new StringBuilder();
        int count = 0;
        long totalUncompressed = 0L;
        String name = mDisplayTitle != null ? mDisplayTitle.toLowerCase(Locale.ROOT) : "";

        try {
            byte[] raw = readPayloadBytes(32 * 1024 * 1024);
            if (raw != null && raw.length >= 4) {
                boolean isZip = (raw[0] == 'P' && raw[1] == 'K');
                boolean isGzip = ((raw[0] & 0xFF) == 0x1F && (raw[1] & 0xFF) == 0x8B);
                if (isZip) {
                    try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(raw))) {
                        ZipEntry ze;
                        while ((ze = zis.getNextEntry()) != null && count < 300) {
                            count++;
                            long sz = Math.max(0L, ze.getSize());
                            totalUncompressed += sz;
                            rows.append("<tr><td>").append(ze.isDirectory() ? "📁 " : "📄 ")
                                .append(escapeHtml(ze.getName())).append("</td><td>")
                                .append(ze.isDirectory() ? "dir" : formatBytes(sz)).append("</td></tr>");
                        }
                    }
                } else if (isGzip || name.endsWith(".tar") || name.endsWith(".tgz") || name.endsWith(".tar.gz")) {
                    InputStream in = isGzip
                        ? new GZIPInputStream(new ByteArrayInputStream(raw))
                        : new ByteArrayInputStream(raw);
                    byte[] hdr = new byte[512];
                    while (count < 300 && readFully(in, hdr) == 512) {
                        if (hdr[0] == 0) break;
                        String entryName = readTarString(hdr, 0, 100);
                        String sizeOct = readTarString(hdr, 124, 12).trim();
                        long sz = 0L;
                        try { if (!sizeOct.isEmpty()) sz = Long.parseLong(sizeOct, 8); } catch (Throwable ignored) {}
                        count++;
                        totalUncompressed += sz;
                        rows.append("<tr><td>📄 ").append(escapeHtml(entryName))
                            .append("</td><td>").append(formatBytes(sz)).append("</td></tr>");
                        long skipBlocks = ((sz + 511) / 512) * 512;
                        while (skipBlocks > 0) {
                            long sk = in.skip(skipBlocks);
                            if (sk <= 0) break;
                            skipBlocks -= sk;
                        }
                    }
                    in.close();
                }
            }
        } catch (Throwable t) {
            rows.append("<tr><td colspan='2'>Archive stream note: ").append(escapeHtml(String.valueOf(t.getMessage()))).append("</td></tr>");
        }

        if (count == 0) {
            rows.append("<tr><td colspan='2'>Compressed stream (switch to Raw / Hex to inspect binary header).</td></tr>");
        }
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>body{background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;margin:0;padding:14px;}"
            + ".hdr{font-size:13px;color:#9BA3AF;margin-bottom:12px;} .hdr b{color:" + accentHex + ";}"
            + "table{width:100%;border-collapse:collapse;font-size:12.5px;background:#181C22;border-radius:12px;overflow:hidden;}"
            + "th{text-align:left;padding:9px 10px;background:#1F242D;color:" + accentHex + ";border-bottom:1px solid #2B313B;}"
            + "td{padding:7px 10px;border-bottom:1px solid #232831;word-break:break-all;font-family:monospace;}"
            + "td:last-child,th:last-child{text-align:right;white-space:nowrap;}</style></head><body>"
            + "<div class='hdr'><b>" + escapeHtml(mDisplayTitle != null ? mDisplayTitle : "Archive") + "</b> · "
            + count + " entries · Unpacked " + formatBytes(totalUncompressed) + "</div>"
            + "<table><thead><tr><th>Entry Path</th><th>Size</th></tr></thead><tbody>" + rows + "</tbody></table>"
            + "</body></html>";
    }

    private static int readFully(@NonNull InputStream in, @NonNull byte[] buf) throws java.io.IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) break;
            off += n;
        }
        return off;
    }

    @NonNull
    private static String readTarString(@NonNull byte[] buf, int off, int len) {
        int end = off;
        while (end < off + len && buf[end] != 0) end++;
        return new String(buf, off, end - off, StandardCharsets.UTF_8);
    }

    @NonNull
    private String buildSqliteInspectorHtml(int accent) {
        String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accent));
        File dbFile = mSourceFile;
        File tempDb = null;
        StringBuilder body = new StringBuilder();
        try {
            if ((dbFile == null || !dbFile.isFile()) && mBinaryBytes != null && mBinaryBytes.length > 0) {
                tempDb = File.createTempFile("bytemixer_sqlite_", ".db", mActivity.getCacheDir());
                try (FileOutputStream fos = new FileOutputStream(tempDb)) {
                    fos.write(mBinaryBytes);
                }
                dbFile = tempDb;
            }
            if (dbFile != null && dbFile.isFile()) {
                try (SQLiteDatabase db = SQLiteDatabase.openDatabase(
                    dbFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS)) {
                    List<String> tables = new ArrayList<>();
                    try (Cursor c = db.rawQuery(
                        "SELECT name FROM sqlite_master WHERE type='table' ORDER BY name", null)) {
                        while (c.moveToNext()) tables.add(c.getString(0));
                    }
                    body.append("<div class='hdr'><b>SQLite Database</b> · ").append(tables.size()).append(" tables</div>");
                    for (String tbl : tables) {
                        String quoted = "\"" + tbl.replace("\"", "\"\"") + "\"";
                        body.append("<h3>").append(escapeHtml(tbl)).append("</h3>");
                        try (Cursor rc = db.rawQuery("SELECT * FROM " + quoted + " LIMIT 30", null)) {
                            String[] cols = rc.getColumnNames();
                            body.append("<div class='tw'><table><thead><tr>");
                            for (String col : cols) body.append("<th>").append(escapeHtml(col)).append("</th>");
                            body.append("</tr></thead><tbody>");
                            while (rc.moveToNext()) {
                                body.append("<tr>");
                                for (int i = 0; i < cols.length; i++) {
                                    String val;
                                    int t = rc.getType(i);
                                    if (t == Cursor.FIELD_TYPE_NULL) val = "NULL";
                                    else if (t == Cursor.FIELD_TYPE_BLOB) val = "[BLOB " + rc.getBlob(i).length + " B]";
                                    else val = rc.getString(i);
                                    body.append("<td>").append(escapeHtml(val != null ? val : "")).append("</td>");
                                }
                                body.append("</tr>");
                            }
                            body.append("</tbody></table></div>");
                        }
                    }
                }
            }
        } catch (Throwable t) {
            body.append("<p>SQLite inspection note: ").append(escapeHtml(String.valueOf(t.getMessage()))).append("</p>");
        } finally {
            if (tempDb != null) //noinspection ResultOfMethodCallIgnored
                tempDb.delete();
        }
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>body{background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;margin:0;padding:14px;}"
            + ".hdr b,h3{color:" + accentHex + ";} h3{margin:14px 0 6px;font-size:13.5px;}"
            + ".tw{overflow-x:auto;border-radius:10px;border:1px solid #2B313B;}"
            + "table{width:100%;border-collapse:collapse;font-size:12px;background:#181C22;font-family:monospace;}"
            + "th{text-align:left;padding:7px 9px;background:#1F242D;color:" + accentHex + ";border-bottom:1px solid #2B313B;white-space:nowrap;}"
            + "td{padding:6px 9px;border-bottom:1px solid #232831;max-width:240px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}</style>"
            + "</head><body>" + body + "</body></html>";
    }

    private void renderPdfPagesAsync(@NonNull LinearLayout pagesCol, int accent, @NonNull Runnable dispatchReady) {
        mRenderExecutor.execute(() -> {
            ParcelFileDescriptor pfd = null;
            PdfRenderer renderer = null;
            try {
                File pdfFile = mSourceFile;
                if ((pdfFile == null || !pdfFile.isFile()) && mBinaryBytes != null && mBinaryBytes.length > 0) {
                    mTempPdfFile = File.createTempFile("studio_render_", ".pdf", mActivity.getCacheDir());
                    try (FileOutputStream fos = new FileOutputStream(mTempPdfFile)) {
                        fos.write(mBinaryBytes);
                    }
                    pdfFile = mTempPdfFile;
                }
                if (pdfFile == null || !pdfFile.isFile()) {
                    mHandler.post(() -> {
                        addPdfNotice(pagesCol, "Unable to open PDF payload.");
                        dispatchReady.run();
                    });
                    return;
                }

                pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY);
                renderer = new PdfRenderer(pfd);
                final int totalPages = renderer.getPageCount();
                final int renderCount = Math.min(totalPages, MAX_PDF_PAGES);
                DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
                int targetWidth = Math.max(480, Math.min(1440, dm.widthPixels - dp(48)));
                int innerDialogWidth = Math.max(dp(260), dm.widthPixels - dp(48));
                int accumulatedPdfHeightPx = dp(32);

                for (int i = 0; i < renderCount && !mDismissed; i++) {
                    PdfRenderer.Page page = renderer.openPage(i);
                    int pw = Math.max(1, page.getWidth());
                    int ph = Math.max(1, page.getHeight());
                    int targetHeight = Math.max(1, (int) ((long) targetWidth * ph / pw));
                    Bitmap bmp = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888);
                    bmp.eraseColor(Color.WHITE);
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    page.close();

                    int displayPageH = Math.max(dp(80), (int) ((long) innerDialogWidth * ph / pw));
                    accumulatedPdfHeightPx += dp(32) + displayPageH;
                    final int updatedPdfHeightPx = accumulatedPdfHeightPx;

                    final int pageNum = i + 1;
                    mPdfBitmaps.add(bmp);
                    mHandler.post(() -> {
                        if (mDismissed) return;
                        TextView pageLbl = new TextView(mActivity);
                        pageLbl.setText("Page " + pageNum + " / " + totalPages);
                        pageLbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                        pageLbl.setTextColor(0xFF9BA3AF);
                        pageLbl.setPadding(dp(4), pageNum == 1 ? dp(2) : dp(14), dp(4), dp(6));
                        pagesCol.addView(pageLbl);

                        ImageView iv = new ImageView(mActivity);
                        iv.setImageBitmap(bmp);
                        iv.setAdjustViewBounds(true);
                        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        GradientDrawable card = new GradientDrawable();
                        card.setColor(Color.WHITE);
                        card.setCornerRadius(dp(14));
                        card.setStroke(dp(1), (accent & 0x00FFFFFF) | 0x44000000);
                        iv.setBackground(card);
                        iv.setClipToOutline(true);
                        pagesCol.addView(iv, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                        mAssembledBodyHeightPx = updatedPdfHeightPx;
                        if (pageNum == 1) {
                            dispatchReady.run();
                        } else if (mReadyDispatched && mActiveTab == ActiveTab.CANVAS_UI) {
                            applyDialogWindowBounds();
                        }
                    });
                }

                if (totalPages > renderCount) {
                    mHandler.post(() -> addPdfNotice(pagesCol,
                        "Showing first " + renderCount + " of " + totalPages + " pages."));
                }
                if (totalPages == 0) {
                    mHandler.post(() -> {
                        addPdfNotice(pagesCol, "PDF has 0 pages.");
                        dispatchReady.run();
                    });
                }
            } catch (Throwable t) {
                mHandler.post(() -> {
                    addPdfNotice(pagesCol, "PDF render error: " + t.getMessage());
                    dispatchReady.run();
                });
            } finally {
                try { if (renderer != null) renderer.close(); } catch (Throwable ignored) {}
                try { if (pfd != null) pfd.close(); } catch (Throwable ignored) {}
            }
        });
    }

    private void addPdfNotice(@NonNull LinearLayout col, @NonNull String text) {
        TextView tv = new TextView(mActivity);
        tv.setText(text);
        tv.setTextColor(0xFFB8C2CC);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setPadding(dp(8), dp(14), dp(8), dp(14));
        col.addView(tv);
    }

    @NonNull
    private String buildBinaryInspectionText() {
        StringBuilder sb = new StringBuilder();
        sb.append("Byte Mixer Inspector · ").append(mCodeType.label)
            .append(" (").append(mCodeType.mimeType).append(")\n");
        if (mDisplayTitle != null && !mDisplayTitle.isEmpty()) {
            sb.append("Source: ").append(mDisplayTitle).append('\n');
        }
        long size = getPayloadByteCount();
        sb.append("Size:   ").append(formatBytes(size)).append(" (").append(size).append(" bytes)\n");

        byte[] sample = readPayloadBytes(MAX_HEX_DUMP_BYTES);
        if ((sample == null || sample.length == 0) && mRawCode != null) {
            byte[] rawUtf8 = mRawCode.getBytes(StandardCharsets.UTF_8);
            int n = Math.min(rawUtf8.length, MAX_HEX_DUMP_BYTES);
            sample = new byte[n];
            System.arraycopy(rawUtf8, 0, sample, 0, n);
        }

        if (sample != null && sample.length > 0) {
            sb.append("SHA256: ").append(shortSha256(sample)).append(" (sample)\n");
            if (mCodeType.isRasterImage()) {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                if (mSourceFile != null && mSourceFile.isFile()) {
                    BitmapFactory.decodeFile(mSourceFile.getAbsolutePath(), opts);
                } else if (mBinaryBytes != null) {
                    BitmapFactory.decodeByteArray(mBinaryBytes, 0, mBinaryBytes.length, opts);
                }
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    sb.append("Pixels: ").append(opts.outWidth).append(" × ").append(opts.outHeight).append('\n');
                }
            }
            sb.append("\n--- Byte Mixer Hex / ASCII (first ").append(sample.length).append(" bytes) ---\n\n");
            int cols = 12;
            for (int i = 0; i < sample.length; i += cols) {
                sb.append(String.format(Locale.US, "%04X  ", i));
                StringBuilder ascii = new StringBuilder();
                for (int j = 0; j < cols; j++) {
                    if (i + j < sample.length) {
                        int b = sample[i + j] & 0xFF;
                        sb.append(String.format(Locale.US, "%02X ", b));
                        ascii.append((b >= 32 && b < 127) ? (char) b : '.');
                    } else {
                        sb.append("   ");
                    }
                }
                sb.append(" |").append(ascii).append("|\n");
            }
        }
        return sb.toString();
    }

    @NonNull
    private static String shortSha256(@NonNull byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(bytes);
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < Math.min(8, d.length); i++) {
                hex.append(String.format(Locale.US, "%02x", d[i] & 0xFF));
            }
            return hex.toString();
        } catch (Throwable ignored) {
            return "n/a";
        }
    }

    @Nullable
    private byte[] readPayloadBytes(int maxBytes) {
        if (mBinaryBytes != null && mBinaryBytes.length > 0) {
            if (mBinaryBytes.length <= maxBytes) return mBinaryBytes;
            byte[] slice = new byte[maxBytes];
            System.arraycopy(mBinaryBytes, 0, slice, 0, maxBytes);
            return slice;
        }
        if (mSourceFile != null && mSourceFile.isFile()) {
            try (FileInputStream fis = new FileInputStream(mSourceFile)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = fis.read(buf, 0, Math.min(buf.length, maxBytes - total))) > 0) {
                    out.write(buf, 0, n);
                    total += n;
                    if (total >= maxBytes) break;
                }
                return out.toByteArray();
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private long getPayloadByteCount() {
        if (mSourceFile != null && mSourceFile.isFile()) return mSourceFile.length();
        if (mBinaryBytes != null) return mBinaryBytes.length;
        if (mRawCode != null) return mRawCode.getBytes(StandardCharsets.UTF_8).length;
        return 0L;
    }

    @NonNull
    private String buildFooterSummary() {
        String sizeLabel = formatBytes(getPayloadByteCount());
        String name = mDisplayTitle != null ? (mDisplayTitle + " · ") : "Byte Mixer · ";
        if (mCodeType.isBinary) {
            return name + sizeLabel + " · Sandboxed";
        }
        int lineCount = countLines(mRawCode != null ? mRawCode : "");
        return name + lineCount + " lines · " + sizeLabel + " · Sandboxed";
    }

    public void dismissSafely() {
        try {
            if (mDialog != null && mDialog.isShowing()) {
                mDialog.dismiss();
            }
        } catch (Throwable ignored) {}
    }

    private void destroyWebView() {
        if (mWebView != null) {
            try {
                mWebView.stopLoading();
                mWebView.loadUrl("about:blank");
                mWebView.clearHistory();
                mWebView.removeAllViews();
                mWebView.destroy();
            } catch (Throwable ignored) {}
            mWebView = null;
        }
    }

    private void recyclePdfResources() {
        for (Bitmap b : mPdfBitmaps) {
            try { if (b != null && !b.isRecycled()) b.recycle(); } catch (Throwable ignored) {}
        }
        mPdfBitmaps.clear();
        if (mTempPdfFile != null) {
            //noinspection ResultOfMethodCallIgnored
            mTempPdfFile.delete();
            mTempPdfFile = null;
        }
    }

    private int estimateTextBodyHeightPx(@Nullable String text) {
        int lines = Math.max(6, countLines(text != null ? text : ""));
        return lines * dp(18) + dp(96);
    }

    private int measureChromeHeightPx() {
        int h = 0;
        if (mHeaderView != null && mHeaderView.getHeight() > 0) h += mHeaderView.getHeight();
        else h += dp(56);
        if (mFooterView != null && mFooterView.getHeight() > 0) h += mFooterView.getHeight();
        else h += dp(50);
        return h + dp(4);
    }

    private void applyDialogWindowBounds() {
        if (mDialog == null || mDialog.getWindow() == null) return;
        Window window = mDialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
        int width;
        int height;
        if (mIsFullscreen) {
            width = Math.max(dp(320), dm.widthPixels - dp(8));
            height = Math.max(dp(360), (int) (dm.heightPixels * 0.94f));
        } else {
            width = Math.max(dp(310), dm.widthPixels - dp(20));
            int maxHeight = Math.max(dp(340), (int) (dm.heightPixels * 0.85f));
            int minHeight = dp(260);

            int desiredBodyPx;
            if (mActiveTab == ActiveTab.SANDBOX) {
                desiredBodyPx = (int) (dm.heightPixels * 0.62f);
            } else if (mActiveTab == ActiveTab.CANVAS_UI) {
                desiredBodyPx = mAssembledBodyHeightPx;
            } else {
                desiredBodyPx = mPureCodeBodyHeightPx;
            }

            if (desiredBodyPx > 0) {
                height = Math.max(minHeight, Math.min(maxHeight, measureChromeHeightPx() + desiredBodyPx));
            } else {
                height = Math.max(minHeight, (int) (dm.heightPixels * 0.58f));
            }
        }

        WindowManager.LayoutParams lp = window.getAttributes();
        lp.width = width;
        lp.height = height;
        lp.gravity = Gravity.CENTER;
        lp.dimAmount = 0.72f;
        window.setAttributes(lp);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void switchTab(@NonNull ActiveTab tab, int accent, int mutedText) {
        mActiveTab = tab;
        boolean showCanvas = (tab == ActiveTab.CANVAS_UI);
        boolean showPdf = showCanvas && (mCodeType == CodeType.PDF) && mPdfScrollView != null
            && mPdfScrollView.getVisibility() != View.GONE;

        if (mCodeType == CodeType.PDF && mPdfScrollView != null) {
            mPdfScrollView.setVisibility(showCanvas ? View.VISIBLE : View.GONE);
            if (mWebView != null) mWebView.setVisibility(View.GONE);
        } else if (mWebView != null) {
            mWebView.setVisibility(showCanvas ? View.VISIBLE : View.GONE);
        }
        if (mSandboxContainer != null) {
            mSandboxContainer.setVisibility(tab == ActiveTab.SANDBOX ? View.VISIBLE : View.GONE);
        }
        if (mPureCodeContainer != null) {
            mPureCodeContainer.setVisibility(tab == ActiveTab.RAW_CODE ? View.VISIBLE : View.GONE);
        }

        applySegmentStyle(mTabAssembled, tab == ActiveTab.CANVAS_UI, accent, mutedText);
        applySegmentStyle(mTabSandbox, tab == ActiveTab.SANDBOX, accent, mutedText);
        applySegmentStyle(mTabPureCode, tab == ActiveTab.RAW_CODE, accent, mutedText);
        if (mDialog != null && mDialog.isShowing()) {
            applyDialogWindowBounds();
        }
    }

    private void toggleWordWrap() {
        mWordWrap = !mWordWrap;
        if (mWrapToggleBtn != null) {
            mWrapToggleBtn.setText(mWordWrap ? "Wrap: ON" : "Wrap: OFF");
        }
        if (mCodeTextView != null) {
            mCodeTextView.setHorizontallyScrolling(!mWordWrap);
            mCodeHScroll.setFillViewport(mWordWrap);
            ViewGroup.LayoutParams lp = mCodeTextView.getLayoutParams();
            if (lp != null) {
                lp.width = mWordWrap ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT;
                mCodeTextView.setLayoutParams(lp);
            }
            mCodeTextView.requestLayout();
        }
    }

    private void copyActiveText() {
        String payload = null;
        if (mActiveTab == ActiveTab.SANDBOX && mSandboxEditor != null) {
            payload = mSandboxEditor.getText().toString();
        } else if (!mCodeType.isBinary && !mShowHexInRaw && mRawCode != null) {
            payload = mRawCode;
        } else if (mCodeTextView != null) {
            payload = mCodeTextView.getText().toString();
        }
        if (payload == null) return;
        try {
            ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Byte Mixer", payload));
                Toast.makeText(mActivity, "Copied from Byte Mixer", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {}
    }

    private TextView createSegmentButton(String label) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setMaxLines(1);
        tv.setPadding(dp(8), dp(5), dp(8), dp(5));
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private void applySegmentStyle(TextView tv, boolean active, int accent, int mutedText) {
        if (tv == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(99));
        if (active) {
            bg.setColor(accent);
            tv.setTextColor(0xFF0E1114);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        } else {
            bg.setColor(Color.TRANSPARENT);
            tv.setTextColor(mutedText);
            tv.setTypeface(Typeface.DEFAULT);
        }
        tv.setBackground(bg);
    }

    private TextView createHeaderAction(String label, int textColor, int bgColor) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTextColor(textColor);
        tv.setPadding(dp(9), dp(5), dp(9), dp(5));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(99));
        tv.setBackground(bg);
        return tv;
    }

    private int dp(int v) {
        return (int) (v * mActivity.getResources().getDisplayMetrics().density + 0.5f);
    }

    public static String formatBytes(long bytes) {
        if (bytes >= 1024 * 1024) return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
        if (bytes >= 1024) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        return bytes + " B";
    }

    private static int countLines(String s) {
        if (s == null || s.isEmpty()) return 0;
        int n = 1;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') n++;
        }
        return n;
    }

    /* -------------------------------------------------------------------------------------------- */
    /* Byte Mixer Interactive Canvas, Media & Sandboxed UI HTML Builders                            */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    public static String defaultCanvasSandboxTemplate(int accentColor) {
        String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accentColor));
        return "<!DOCTYPE html>\n"
            + "<html>\n"
            + "<head>\n"
            + "<style>\n"
            + "  body { margin:0; padding:14px; background:#121417; color:#E6EDF3; font-family:system-ui,sans-serif; }\n"
            + "  .bar { display:flex; gap:8px; flex-wrap:wrap; align-items:center; margin-bottom:10px; }\n"
            + "  button { background:#232830; color:#E6EDF3; border:1px solid #353C47; border-radius:99px; padding:6px 12px; font-size:12px; cursor:pointer; }\n"
            + "  button.active { background:" + accentHex + "; color:#0E1114; font-weight:700; border-color:transparent; }\n"
            + "  canvas { width:100%; height:280px; background:#181C22; border-radius:14px; border:1px solid #2D333E; touch-action:none; display:block; }\n"
            + "</style>\n"
            + "</head>\n"
            + "<body>\n"
            + "  <div class='bar'>\n"
            + "    <button id='bPen' class='active' onclick=\"setTool('pen')\">Pen</button>\n"
            + "    <button id='bLine' onclick=\"setTool('line')\">Line</button>\n"
            + "    <button id='bRect' onclick=\"setTool('rect')\">Rect</button>\n"
            + "    <button id='bWave' onclick='drawSynthWave()'>Synth Wave</button>\n"
            + "    <input id='col' type='color' value='" + accentHex + "' style='border:none;background:none;width:30px;height:28px;'/>\n"
            + "    <button onclick='clearStage()'>Clear</button>\n"
            + "  </div>\n"
            + "  <canvas id='stage' width='680' height='360'></canvas>\n"
            + "  <script>\n"
            + "    const c = document.getElementById('stage'), ctx = c.getContext('2d');\n"
            + "    let tool = 'pen', down = false, sx = 0, sy = 0, snap = null;\n"
            + "    function setTool(t){ tool=t; ['Pen','Line','Rect'].forEach(n=>document.getElementById('b'+n).className=(t===n.toLowerCase()?'active':'')); }\n"
            + "    function pt(e){ const r=c.getBoundingClientRect(), p=e.touches?e.touches[0]:e; return [(p.clientX-r.left)*c.width/r.width, (p.clientY-r.top)*c.height/r.height]; }\n"
            + "    function start(e){ e.preventDefault(); down=true; [sx,sy]=pt(e); snap=ctx.getImageData(0,0,c.width,c.height); ctx.beginPath(); ctx.moveTo(sx,sy); }\n"
            + "    function move(e){ if(!down)return; e.preventDefault(); const [x,y]=pt(e); ctx.strokeStyle=document.getElementById('col').value; ctx.lineWidth=3; ctx.lineCap='round';\n"
            + "      if(tool==='pen'){ ctx.lineTo(x,y); ctx.stroke(); } else { ctx.putImageData(snap,0,0); ctx.beginPath(); if(tool==='line'){ctx.moveTo(sx,sy);ctx.lineTo(x,y);} else {ctx.rect(sx,sy,x-sx,y-sy);} ctx.stroke(); } }\n"
            + "    function end(){ down=false; }\n"
            + "    c.addEventListener('pointerdown',start); c.addEventListener('pointermove',move); window.addEventListener('pointerup',end);\n"
            + "    function clearStage(){ ctx.clearRect(0,0,c.width,c.height); drawGrid(); }\n"
            + "    function drawGrid(){ ctx.strokeStyle='rgba(255,255,255,0.04)'; ctx.lineWidth=1; for(let x=0;x<c.width;x+=24){ctx.beginPath();ctx.moveTo(x,0);ctx.lineTo(x,c.height);ctx.stroke();} for(let y=0;y<c.height;y+=24){ctx.beginPath();ctx.moveTo(0,y);ctx.lineTo(c.width,y);ctx.stroke();} }\n"
            + "    function drawSynthWave(){ clearStage(); for(let k=0;k<3;k++){ ctx.beginPath(); ctx.strokeStyle=k===0?document.getElementById('col').value:(k===1?'#7CC8FF':'#D4A5FF'); ctx.lineWidth=2.5;\n"
            + "      for(let x=0;x<c.width;x++){ const y=c.height/2 + Math.sin(x*0.022 + k*1.1)*65*Math.cos(x*0.006); x===0?ctx.moveTo(x,y):ctx.lineTo(x,y); } ctx.stroke(); } console.log('Byte Mixer rendered harmonic wave'); }\n"
            + "    drawSynthWave();\n"
            + "  </script>\n"
            + "</body>\n"
            + "</html>";
    }

    @NonNull
    static String buildAssembledHtml(@NonNull CodeType type, @NonNull String raw, int accentColor) {
        String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accentColor));
        switch (type) {
            case CANVAS:
                return raw.trim().isEmpty() ? defaultCanvasSandboxTemplate(accentColor)
                    : wrapHtmlWithCanvasOverlay(raw, accentHex);
            case HTML: {
                String lower = raw.toLowerCase(Locale.ROOT);
                if (lower.contains("<html") || lower.contains("<!doctype")) {
                    return wrapHtmlWithCanvasOverlay(raw, accentHex);
                }
                String doc = "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<style>body{font-family:system-ui,-apple-system,sans-serif;background:#121417;color:#E6EDF3;margin:16px;line-height:1.55;}a{color:" + accentHex + ";}</style>"
                    + "</head><body>" + raw + "</body></html>";
                return wrapHtmlWithCanvasOverlay(doc, accentHex);
            }
            case SVG:
                return buildSvgCanvasHtml(raw, accentHex);
            case CSS:
                return buildCssSandboxShowcaseHtml(raw, accentHex);
            case JAVASCRIPT:
                return buildJsAndJsxSandboxHtml(raw, accentHex);
            case MARKDOWN:
                return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<style>"
                    + "body{font-family:system-ui,-apple-system,sans-serif;background:#121417;color:#E6EDF3;margin:0;padding:18px;line-height:1.6;}"
                    + "h1,h2,h3,h4{color:" + accentHex + ";margin-top:1.1em;margin-bottom:.45em;border-bottom:1px solid #262B33;padding-bottom:4px;}"
                    + "code{background:#1D2229;color:#A5E6A1;padding:2px 6px;border-radius:5px;font-family:monospace;font-size:.92em;}"
                    + "pre{background:#181C22;padding:12px;border-radius:10px;overflow-x:auto;border:1px solid #2B313B;}"
                    + "pre code{background:none;padding:0;color:#E6EDF3;}"
                    + "blockquote{border-left:3px solid " + accentHex + ";margin:10px 0;padding:6px 12px;background:#171B21;color:#B8C2CC;border-radius:0 8px 8px 0;}"
                    + "table{width:100%;border-collapse:collapse;margin:12px 0;background:#181C22;border-radius:8px;overflow:hidden;font-size:13px;}"
                    + "th{background:#1F242D;color:" + accentHex + ";text-align:left;padding:8px 10px;border-bottom:1px solid #2B313B;}"
                    + "td{padding:7px 10px;border-bottom:1px solid #232831;}"
                    + "ul,ol{padding-left:22px;}li{margin:4px 0;}a{color:" + accentHex + ";}"
                    + "hr{border:none;border-top:1px solid #2B313B;margin:16px 0;}"
                    + "</style></head><body>" + renderMarkdownToHtml(raw) + "</body></html>";
            case JSON:
                return buildInteractiveJsonHtml(raw, accentHex);
            case CSV:
                return buildInteractiveCsvTableAndChartHtml(raw, accentHex);
            case XML:
            case YAML:
                return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<style>body{background:#121417;color:#E6EDF3;font-family:monospace;font-size:13px;padding:14px;margin:0;white-space:pre-wrap;line-height:1.5;}"
                    + ".t{color:#7CC8FF;font-weight:600;}.a{color:#F0B36B;}.s{color:#A5E6A1;}.c{color:#7D8590;font-style:italic;}</style>"
                    + "</head><body>" + (type == CodeType.XML ? highlightXmlAsHtml(raw) : escapeHtml(raw)) + "</body></html>";
            case PYTHON:
            case SHELL:
            case JAVA_KT:
            case C_CPP:
            case CODE:
            default:
                return buildCodeStructureAndCanvasDeckHtml(type, raw, accentHex);
        }
    }

    /** Injects a non-intrusive floating Canvas Annotate / Grid / Stage button into HTML GUIs. */
    @NonNull
    private static String wrapHtmlWithCanvasOverlay(@NonNull String html, @NonNull String accentHex) {
        String widget = "<script>(function(){if(window.__bm_ov)return;window.__bm_ov=1;"
            + "window.addEventListener('DOMContentLoaded',function(){"
            + "var bar=document.createElement('div');"
            + "bar.style.cssText='position:fixed;right:10px;bottom:10px;z-index:2147483646;display:flex;gap:5px;background:rgba(18,20,23,.88);padding:5px 8px;border-radius:99px;border:1px solid rgba(255,255,255,.16);font:11px system-ui,sans-serif;backdrop-filter:blur(6px);';"
            + "var cv=null,draw=false,grid=false;"
            + "function mkBtn(txt,fn){var b=document.createElement('button');b.textContent=txt;b.style.cssText='background:#232830;color:#E6EDF3;border:none;border-radius:99px;padding:4px 8px;font-size:10.5px;cursor:pointer;';b.onclick=fn;bar.appendChild(b);return b;}"
            + "var bDraw=mkBtn('✎ Sketch',function(){"
            + "if(!cv){cv=document.createElement('canvas');cv.style.cssText='position:fixed;inset:0;width:100vw;height:100vh;z-index:2147483645;touch-action:none;pointer-events:none;';cv.width=window.innerWidth;cv.height=window.innerHeight;document.body.appendChild(cv);"
            + "var ctx=cv.getContext('2d'),dn=false;cv.addEventListener('pointerdown',function(e){if(!draw)return;dn=true;ctx.beginPath();ctx.moveTo(e.clientX,e.clientY);});"
            + "cv.addEventListener('pointermove',function(e){if(!dn||!draw)return;ctx.strokeStyle='" + accentHex + "';ctx.lineWidth=2.8;ctx.lineCap='round';ctx.lineTo(e.clientX,e.clientY);ctx.stroke();});"
            + "window.addEventListener('pointerup',function(){dn=false;});}"
            + "draw=!draw;cv.style.pointerEvents=draw?'auto':'none';bDraw.style.background=draw?'" + accentHex + "':'#232830';bDraw.style.color=draw?'#0E1114':'#E6EDF3';});"
            + "var bGrid=mkBtn('# Grid',function(){grid=!grid;document.documentElement.style.backgroundImage=grid?'linear-gradient(rgba(124,200,255,.12) 1px,transparent 1px),linear-gradient(90deg,rgba(124,200,255,.12) 1px,transparent 1px)':'';document.documentElement.style.backgroundSize=grid?'20px 20px':'';bGrid.style.background=grid?'" + accentHex + "':'#232830';bGrid.style.color=grid?'#0E1114':'#E6EDF3';});"
            + "mkBtn('Clear',function(){if(cv)cv.getContext('2d').clearRect(0,0,cv.width,cv.height);});"
            + "if(document.body)document.body.appendChild(bar);});})();</script>";
        int idx = html.toLowerCase(Locale.ROOT).lastIndexOf("</body>");
        if (idx >= 0) {
            return html.substring(0, idx) + widget + html.substring(idx);
        }
        return html + widget;
    }

    @NonNull
    private static String buildSvgCanvasHtml(@NonNull String svgRaw, @NonNull String accentHex) {
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=6,user-scalable=yes'>"
            + "<style>html,body{margin:0;padding:12px;background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;box-sizing:border-box;}"
            + ".bar{display:flex;gap:6px;align-items:center;margin-bottom:10px;flex-wrap:wrap;}"
            + "button{background:#232830;color:#E6EDF3;border:1px solid #343B46;border-radius:99px;padding:4px 10px;font-size:11px;}"
            + ".stage{display:flex;align-items:center;justify-content:center;min-height:200px;border-radius:16px;padding:16px;border:1px solid #2A303A;background:#181B20;overflow:auto;}"
            + "svg{max-width:100%;height:auto;transform-origin:center center;transition:transform .12s ease;}</style></head><body>"
            + "<div class='bar'>"
            + "<button onclick='z(0.8)'>Zoom −</button><button onclick='z(1.25)'>Zoom +</button>"
            + "<button onclick='bg(\"#181B20\")'>Dark</button><button onclick='bg(\"#FFFFFF\")'>Light</button>"
            + "<span id='zl' style='font-size:11px;color:" + accentHex + ";margin-left:auto;'>100%</span></div>"
            + "<div id='st' class='stage'>" + svgRaw + "</div>"
            + "<script>let s=1;function z(f){s=Math.min(8,Math.max(.25,s*f));const g=document.querySelector('svg');if(g)g.style.transform='scale('+s+')';document.getElementById('zl').textContent=Math.round(s*100)+'%';}"
            + "function bg(c){document.getElementById('st').style.background=c;}</script></body></html>";
    }

    @NonNull
    private static String buildCssSandboxShowcaseHtml(@NonNull String cssRaw, @NonNull String accentHex) {
        String safeCss = cssRaw.replace("</style", "<\\/style");
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>body{background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;margin:0;padding:14px;}"
            + ".bm-hdr{font-size:12px;color:" + accentHex + ";font-weight:700;margin-bottom:10px;}"
            + ".bm-stage{padding:16px;border-radius:14px;border:1px solid #2B313B;background:#181C22;display:grid;gap:12px;}"
            + "</style><style id='user-css'>" + safeCss + "</style></head><body>"
            + "<div class='bm-hdr'>Byte Mixer · Live CSS Component Stage</div>"
            + "<div class='bm-stage container app root card'>"
            + "<h1>Heading Preview</h1><p>Paragraph text styled with your stylesheet rules (<a href='#'>sample link</a>).</p>"
            + "<div style='display:flex;gap:8px;flex-wrap:wrap;'>"
            + "<button class='btn primary button'>Primary Button</button>"
            + "<button class='btn secondary'>Secondary</button>"
            + "<input class='input' placeholder='Input control preview' style='padding:6px 10px;border-radius:6px;'/>"
            + "</div></div></body></html>";
    }

    @NonNull
    private static String buildJsAndJsxSandboxHtml(@NonNull String jsRaw, @NonNull String accentHex) {
        String safeJs = jsRaw.replace("</script", "<\\/script");
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>"
            + "body{margin:0;padding:14px;background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;}"
            + "#root{margin-bottom:10px;}"
            + "#canvas{width:100%;height:240px;background:#181C22;border-radius:14px;border:1px solid #2B313B;display:block;touch-action:none;}"
            + "#bm-log{margin-top:10px;padding:10px;background:#0D1014;border-radius:10px;border:1px solid #252B34;font:12px/1.45 monospace;color:#A5E6A1;white-space:pre-wrap;max-height:160px;overflow:auto;}"
            + ".lbl{font-size:11px;color:" + accentHex + ";font-weight:700;margin:6px 0;}"
            + "</style></head><body>"
            + "<div id='root'></div>"
            + "<div class='lbl' id='cv-lbl'>Canvas Stage (#canvas · ctx)</div>"
            + "<canvas id='canvas' width='640' height='300'></canvas>"
            + "<div class='lbl'>Console Output</div>"
            + "<div id='bm-log'></div>"
            + "<script id='bm-src' type='text/plain'>" + safeJs + "</script>"
            + "<script>"
            + "(function(){"
            + "const logEl=document.getElementById('bm-log'),root=document.getElementById('root'),canvas=document.getElementById('canvas'),ctx=canvas.getContext('2d');"
            + "function append(kind,args){const line=(kind?kind+': ':'')+Array.from(args).map(x=>{try{return typeof x==='object'?JSON.stringify(x,null,2):String(x);}catch(e){return String(x);}}).join(' ');logEl.textContent+=(logEl.textContent?'\\n':'')+line;}"
            + "const origLog=console.log,origErr=console.error,origWarn=console.warn;"
            + "console.log=function(){append('',arguments);origLog.apply(console,arguments);};"
            + "console.warn=function(){append('WARN',arguments);origWarn.apply(console,arguments);};"
            + "console.error=function(){append('ERR',arguments);origErr.apply(console,arguments);};"
            + "window.h=function(tag,props,...kids){const el=document.createElement(tag);if(props){Object.keys(props).forEach(k=>{if(k.startsWith('on')&&typeof props[k]==='function')el.addEventListener(k.slice(2).toLowerCase(),props[k]);else if(k==='className')el.className=props[k];else if(k==='style'&&typeof props[k]==='object')Object.assign(el.style,props[k]);else el.setAttribute(k,props[k]);});}kids.flat().forEach(c=>{if(c!=null&&c!==false)el.appendChild(c instanceof Node?c:document.createTextNode(String(c)));});return el;};"
            + "let src=document.getElementById('bm-src').textContent;"
            + "src=src.replace(/^\\s*import\\s+.*$/gm,'').replace(/^\\s*export\\s+default\\s+/gm,'window.__BMDefault=').replace(/^\\s*export\\s+/gm,'');"
            + "try{const fn=new Function('root','canvas','ctx','h',src);const ret=fn(root,canvas,ctx,window.h);"
            + "const comp=ret||window.__BMDefault||(typeof App==='function'?App:null);"
            + "if(typeof comp==='function'){const out=comp({});if(out instanceof Node)root.appendChild(out);else if(typeof out==='string')root.innerHTML=out;}"
            + "else if(ret instanceof Node){root.appendChild(ret);}"
            + "if(!logEl.textContent)logEl.textContent='✓ Executed cleanly in isolated sandbox.';"
            + "}catch(e){logEl.style.color='#FF8A75';append('RuntimeError',[e&&e.stack?e.stack:e]);}"
            + "})();</script></body></html>";
    }

    @NonNull
    static String buildInteractiveCsvTableAndChartHtml(@NonNull String rawCsv, @NonNull String accentHex) {
        String safeCsv = rawCsv.replace("</script", "<\\/script");
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>"
            + "body{margin:0;padding:14px;background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;}"
            + ".bar{display:flex;gap:8px;align-items:center;margin-bottom:10px;flex-wrap:wrap;}"
            + "input{background:#181C22;color:#E6EDF3;border:1px solid #2B313B;border-radius:99px;padding:6px 12px;font-size:12px;flex:1;min-width:130px;}"
            + "button{background:#232830;color:#E6EDF3;border:1px solid #353C47;border-radius:99px;padding:6px 11px;font-size:11.5px;cursor:pointer;}"
            + "canvas{width:100%;height:190px;background:#181C22;border-radius:12px;border:1px solid #2B313B;margin-bottom:10px;display:none;}"
            + ".tw{overflow-x:auto;border-radius:12px;border:1px solid #2B313B;}"
            + "table{width:100%;border-collapse:collapse;font-size:12px;background:#181C22;}"
            + "th{background:#1F242D;color:" + accentHex + ";text-align:left;padding:8px 10px;cursor:pointer;user-select:none;white-space:nowrap;border-bottom:1px solid #2B313B;}"
            + "td{padding:7px 10px;border-bottom:1px solid #232831;font-family:monospace;white-space:nowrap;}"
            + "</style></head><body>"
            + "<div class='bar'><input id='q' placeholder='Filter rows...' oninput='render()'/>"
            + "<button onclick='toggleChart()'>📊 Canvas Chart</button></div>"
            + "<canvas id='ch' width='640' height='210'></canvas>"
            + "<div class='tw'><table id='tb'></table></div>"
            + "<script id='csv-src' type='text/plain'>" + safeCsv + "</script>"
            + "<script>"
            + "const txt=document.getElementById('csv-src').textContent.trim();"
            + "const delim=txt.indexOf('\\t')>=0&&txt.split('\\n')[0].indexOf('\\t')>=0?'\\t':',';"
            + "function parseLine(l){const out=[];let cur='',q=false;for(let i=0;i<l.length;i++){const c=l[i];if(c==='\"'){q=!q;}else if(c===delim&&!q){out.push(cur);cur='';}else cur+=c;}out.push(cur);return out;}"
            + "const lines=txt.split(/\\r?\\n/).filter(Boolean).map(parseLine);"
            + "const hdr=lines[0]||[],rows=lines.slice(1);let sortCol=-1,asc=true,showCh=false;"
            + "function esc(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;');}"
            + "function sortBy(c){if(sortCol===c)asc=!asc;else{sortCol=c;asc=true;}render();}"
            + "function render(){const q=document.getElementById('q').value.toLowerCase();"
            + "let r=rows.filter(x=>!q||x.some(v=>String(v).toLowerCase().includes(q)));"
            + "if(sortCol>=0)r=r.slice().sort((a,b)=>{const va=a[sortCol]||'',vb=b[sortCol]||'',na=parseFloat(va),nb=parseFloat(vb);return (!isNaN(na)&&!isNaN(nb)?(na-nb):String(va).localeCompare(String(vb)))*(asc?1:-1);});"
            + "document.getElementById('tb').innerHTML='<thead><tr>'+hdr.map((h,i)=>'<th onclick=\"sortBy('+i+')\">'+esc(h)+(sortCol===i?(asc?' ▲':' ▼'):'')+'</th>').join('')+'</tr></thead><tbody>'+r.slice(0,400).map(x=>'<tr>'+hdr.map((_,i)=>'<td>'+esc(x[i])+'</td>').join('')+'</tr>').join('')+'</tbody>';"
            + "if(showCh)drawChart(r);}"
            + "function toggleChart(){showCh=!showCh;document.getElementById('ch').style.display=showCh?'block':'none';if(showCh)render();}"
            + "function drawChart(r){const cv=document.getElementById('ch'),ctx=cv.getContext('2d');ctx.clearRect(0,0,cv.width,cv.height);"
            + "let numCol=hdr.findIndex((_,i)=>r.some(x=>!isNaN(parseFloat(x[i]))&&i>0));if(numCol<0)numCol=0;"
            + "const vals=r.slice(0,24).map(x=>parseFloat(x[numCol])||0),mx=Math.max(1,...vals.map(Math.abs));"
            + "const bw=Math.max(8,(cv.width-40)/Math.max(1,vals.length)-6);"
            + "vals.forEach((v,i)=>{const h=Math.round((Math.abs(v)/mx)*(cv.height-48)),x=24+i*(bw+6),y=cv.height-26-h;"
            + "ctx.fillStyle='" + accentHex + "';ctx.fillRect(x,y,bw,h);ctx.fillStyle='#9BA3AF';ctx.font='10px monospace';ctx.fillText(String(r[i][0]||i).slice(0,6),x,cv.height-10);});}"
            + "render();</script></body></html>";
    }

    @NonNull
    private static String buildCodeStructureAndCanvasDeckHtml(@NonNull CodeType type,
                                                              @NonNull String raw,
                                                              @NonNull String accentHex) {
        // Extract structural symbols (functions, classes, CLI flags, imports) for an interactive architecture overview + Canvas sketchpad
        List<String> symbols = new ArrayList<>();
        Matcher m = Pattern.compile(
            "(?m)^\\s*(?:public\\s+|private\\s+|protected\\s+|static\\s+|async\\s+|export\\s+)*"
                + "(?:def|class|fn|func|function|struct|interface|enum)\\s+([A-Za-z0-9_]+)"
                + "|^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*\\(\\s*\\)\\s*\\{").matcher(raw);
        while (m.find() && symbols.size() < 40) {
            String sym = m.group(1) != null ? m.group(1) : m.group(2);
            if (sym != null && !symbols.contains(sym)) symbols.add(sym);
        }
        StringBuilder chips = new StringBuilder();
        for (String sym : symbols) {
            chips.append("<span class='chip'>ƒ ").append(escapeHtml(sym)).append("</span>");
        }
        if (chips.length() == 0) {
            chips.append("<span class='chip'>").append(countLines(raw)).append(" lines</span>");
        }
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>"
            + "body{margin:0;padding:14px;background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;}"
            + ".hdr{font-size:12px;color:#9BA3AF;margin-bottom:8px;} .hdr b{color:" + accentHex + ";}"
            + ".chips{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:12px;}"
            + ".chip{background:#1D222A;border:1px solid #2D3440;color:#7CC8FF;border-radius:99px;padding:4px 10px;font:11.5px monospace;}"
            + "pre{background:#181C22;border:1px solid #2B313B;border-radius:12px;padding:12px;overflow-x:auto;font:12px/1.5 monospace;margin:0;white-space:pre-wrap;}"
            + "</style></head><body>"
            + "<div class='hdr'><b>Byte Mixer · " + escapeHtml(type.label) + " Overview</b> · Use <b>Sandbox</b> tab to prototype UI/Canvas or <b>Raw Code</b> for line numbers &amp; Hex</div>"
            + "<div class='chips'>" + chips + "</div>"
            + "<pre>" + escapeHtml(raw) + "</pre></body></html>";
    }

    @NonNull
    private static String buildBinaryCanvasSummaryHtml(@NonNull String hexDump, int accent) {
        String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accent));
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>body{margin:0;padding:14px;background:#121417;color:#E6EDF3;font-family:monospace;font-size:12px;}"
            + "h3{font-family:system-ui,sans-serif;color:" + accentHex + ";margin:0 0 8px;font-size:13.5px;}"
            + "pre{background:#181C22;border:1px solid #2B313B;border-radius:12px;padding:12px;overflow-x:auto;margin:0;}</style></head><body>"
            + "<h3>Byte Mixer · Binary Payload Map</h3><pre>" + escapeHtml(hexDump) + "</pre></body></html>";
    }

    @NonNull
    private static String buildInteractiveImageCanvasHtml(@NonNull String mediaUrl,
                                                          @NonNull String titleEsc,
                                                          @NonNull String dimsEsc,
                                                          @NonNull String sizeEsc,
                                                          @NonNull String accentHex) {
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=6,user-scalable=yes'>"
            + "<style>"
            + "html,body{margin:0;padding:12px;background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;box-sizing:border-box;}"
            + ".meta{font-size:11.5px;color:#9BA3AF;margin-bottom:8px;display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap;}"
            + ".meta b{color:" + accentHex + ";}"
            + ".bar{display:flex;gap:5px;flex-wrap:wrap;margin-bottom:10px;align-items:center;}"
            + "button{background:#232830;color:#E6EDF3;border:1px solid #343B46;border-radius:99px;padding:4px 9px;font-size:10.5px;cursor:pointer;}"
            + "button.on{background:" + accentHex + ";color:#0E1114;font-weight:700;border-color:transparent;}"
            + ".frame{position:relative;background-image:linear-gradient(45deg,#1d2128 25%,transparent 25%),linear-gradient(-45deg,#1d2128 25%,transparent 25%),linear-gradient(45deg,transparent 75%,#1d2128 75%),linear-gradient(-45deg,transparent 75%,#1d2128 75%);"
            + "background-size:16px 16px;background-position:0 0,0 8px,8px -8px,-8px 0;background-color:#15181d;border-radius:16px;padding:8px;overflow:auto;display:flex;justify-content:center;align-items:center;}"
            + "canvas{max-width:100%;height:auto;border-radius:10px;touch-action:none;}"
            + "img#anim{max-width:100%;height:auto;border-radius:10px;display:none;}"
            + ".sw{display:inline-block;width:11px;height:11px;border-radius:3px;vertical-align:middle;margin-right:4px;border:1px solid rgba(255,255,255,.3);}"
            + "</style></head><body>"
            + "<div class='meta'><span><b>" + titleEsc + "</b> · " + escapeHtml(dimsEsc) + " · " + escapeHtml(sizeEsc) + "</span>"
            + "<span id='px'><span class='sw' id='sw'></span>Tap/Pick pixel</span></div>"
            + "<div class='bar'>"
            + "<button id='bView' class='on' onclick=\"setM('pick')\">Eyedropper</button>"
            + "<button id='bDraw' onclick=\"setM('draw')\">✎ Annotate</button>"
            + "<button onclick='rot()'>↻ 90°</button>"
            + "<button onclick='zm(1.25)'>Zoom +</button><button onclick='zm(0.8)'>Zoom −</button>"
            + "<button onclick='resetImg()'>Reset</button></div>"
            + "<div class='frame' id='fr'><canvas id='cv'></canvas><img id='anim' src='" + mediaUrl + "' alt='" + titleEsc + "'/></div>"
            + "<script>"
            + "const img=document.getElementById('anim'),cv=document.getElementById('cv'),ctx=cv.getContext('2d',{willReadFrequently:true});"
            + "let mode='pick',scale=1,deg=0,dn=false;"
            + "img.onload=function(){resetImg();};"
            + "function resetImg(){deg=0;scale=1;cv.width=img.naturalWidth||320;cv.height=img.naturalHeight||240;cv.style.width='';ctx.clearRect(0,0,cv.width,cv.height);ctx.drawImage(img,0,0);}"
            + "function setM(m){mode=m;document.getElementById('bView').className=m==='pick'?'on':'';document.getElementById('bDraw').className=m==='draw'?'on':'';}"
            + "function zm(f){scale=Math.min(6,Math.max(.25,scale*f));cv.style.width=Math.round(cv.width*scale)+'px';}"
            + "function rot(){deg=(deg+90)%360;const w=img.naturalWidth||cv.width,h=img.naturalHeight||cv.height;cv.width=(deg%180)?h:w;cv.height=(deg%180)?w:h;ctx.save();ctx.translate(cv.width/2,cv.height/2);ctx.rotate(deg*Math.PI/180);ctx.drawImage(img,-w/2,-h/2);ctx.restore();}"
            + "function pos(e){const r=cv.getBoundingClientRect();return [Math.floor((e.clientX-r.left)*cv.width/r.width),Math.floor((e.clientY-r.top)*cv.height/r.height)];}"
            + "function pick(x,y){if(x<0||y<0||x>=cv.width||y>=cv.height)return;const d=ctx.getImageData(x,y,1,1).data;const hex='#'+[d[0],d[1],d[2]].map(v=>v.toString(16).padStart(2,'0')).join('').toUpperCase();"
            + "document.getElementById('px').innerHTML='<span class=\"sw\" style=\"background:'+hex+'\"></span>('+x+','+y+') '+hex;}"
            + "cv.addEventListener('pointerdown',e=>{const [x,y]=pos(e);if(mode==='pick'){pick(x,y);}else{dn=true;ctx.beginPath();ctx.moveTo(x,y);}});"
            + "cv.addEventListener('pointermove',e=>{if(!dn||mode!=='draw')return;const [x,y]=pos(e);ctx.strokeStyle='" + accentHex + "';ctx.lineWidth=Math.max(2,cv.width/180);ctx.lineCap='round';ctx.lineTo(x,y);ctx.stroke();});"
            + "window.addEventListener('pointerup',()=>dn=false);"
            + "</script></body></html>";
    }

    @NonNull
    private static String buildAudioSpectrumCanvasHtml(@NonNull String mediaUrl,
                                                       @NonNull String mimeType,
                                                       @NonNull String titleEsc,
                                                       @NonNull String sizeEsc,
                                                       @NonNull String accentHex) {
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>"
            + "body{margin:0;padding:16px;background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;}"
            + ".title{font-size:13.5px;font-weight:700;color:" + accentHex + ";margin-bottom:3px;}"
            + ".sub{font-size:11.5px;color:#9BA3AF;margin-bottom:12px;}"
            + "canvas{width:100%;height:140px;background:#181C22;border-radius:14px;border:1px solid #2B313B;display:block;margin-bottom:12px;}"
            + "audio{width:100%;margin-bottom:10px;}"
            + ".bar{display:flex;gap:6px;flex-wrap:wrap;}"
            + "button{background:#232830;color:#E6EDF3;border:1px solid #353C47;border-radius:99px;padding:5px 10px;font-size:11px;cursor:pointer;}"
            + "</style></head><body>"
            + "<div class='title'>♪ " + titleEsc + "</div>"
            + "<div class='sub'>" + escapeHtml(mimeType) + " · " + escapeHtml(sizeEsc) + " · WebAudio Spectrum Canvas</div>"
            + "<canvas id='viz' width='600' height='160'></canvas>"
            + "<audio id='au' controls crossorigin='anonymous' src='" + mediaUrl + "'></audio>"
            + "<div class='bar'>"
            + "<button onclick='spd(0.75)'>0.75×</button><button onclick='spd(1)'>1.0×</button>"
            + "<button onclick='spd(1.25)'>1.25×</button><button onclick='spd(1.5)'>1.5×</button><button onclick='spd(2)'>2.0×</button>"
            + "<button id='lp' onclick='tglLoop()'>Loop: OFF</button></div>"
            + "<script>"
            + "const au=document.getElementById('au'),cv=document.getElementById('viz'),ctx=cv.getContext('2d');let actx=null,an=null,data=null;"
            + "function spd(r){au.playbackRate=r;}"
            + "function tglLoop(){au.loop=!au.loop;document.getElementById('lp').textContent='Loop: '+(au.loop?'ON':'OFF');}"
            + "function initViz(){if(actx)return;try{actx=new (window.AudioContext||window.webkitAudioContext)();const src=actx.createMediaElementSource(au);an=actx.createAnalyser();an.fftSize=128;src.connect(an);an.connect(actx.destination);data=new Uint8Array(an.frequencyBinCount);loop();}catch(e){}}"
            + "function loop(){requestAnimationFrame(loop);ctx.fillStyle='#181C22';ctx.fillRect(0,0,cv.width,cv.height);if(!an)return;an.getByteFrequencyData(data);"
            + "const bw=(cv.width-20)/data.length;for(let i=0;i<data.length;i++){const h=(data[i]/255)*(cv.height-20);ctx.fillStyle='" + accentHex + "';ctx.fillRect(10+i*bw,cv.height-10-h,Math.max(2,bw-2),h);}}"
            + "au.addEventListener('play',()=>{initViz();if(actx&&actx.state==='suspended')actx.resume();});"
            + "ctx.fillStyle='#9BA3AF';ctx.font='12px system-ui';ctx.fillText('Press Play to start live spectrum canvas',18,cv.height/2);"
            + "</script></body></html>";
    }

    @NonNull
    private static String buildVideoFrameCanvasHtml(@NonNull String mediaUrl,
                                                    @NonNull String mimeType,
                                                    @NonNull String titleEsc,
                                                    @NonNull String sizeEsc,
                                                    @NonNull String accentHex) {
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>"
            + "body{margin:0;padding:14px;background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;}"
            + ".meta{font-size:12px;color:#9BA3AF;margin-bottom:8px;} .meta b{color:" + accentHex + ";}"
            + "video{width:100%;max-height:280px;background:#000;border-radius:14px;display:block;margin-bottom:8px;}"
            + ".bar{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:8px;}"
            + "button{background:#232830;color:#E6EDF3;border:1px solid #353C47;border-radius:99px;padding:5px 10px;font-size:11px;cursor:pointer;}"
            + "canvas{width:100%;height:auto;border-radius:12px;border:1px solid #2B313B;display:none;margin-top:6px;}"
            + "</style></head><body>"
            + "<div class='meta'><b>" + titleEsc + "</b> · " + escapeHtml(mimeType) + " · " + escapeHtml(sizeEsc) + "</div>"
            + "<video id='vd' controls playsinline crossorigin='anonymous' src='" + mediaUrl + "'></video>"
            + "<div class='bar'>"
            + "<button onclick='vd.playbackRate=0.5'>0.5×</button><button onclick='vd.playbackRate=1'>1×</button>"
            + "<button onclick='vd.playbackRate=1.5'>1.5×</button><button onclick='vd.playbackRate=2'>2×</button>"
            + "<button onclick='grab()' style='background:" + accentHex + ";color:#0E1114;font-weight:700;'>📸 Grab Frame to Canvas</button></div>"
            + "<canvas id='snap'></canvas>"
            + "<script>const vd=document.getElementById('vd'),sn=document.getElementById('snap');"
            + "function grab(){if(!vd.videoWidth)return;sn.width=vd.videoWidth;sn.height=vd.videoHeight;sn.getContext('2d').drawImage(vd,0,0);sn.style.display='block';}</script>"
            + "</body></html>";
    }

    private static String buildInteractiveJsonHtml(String raw, String accentHex) {
        String safeJson = raw.replace("</", "<\\/");
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>"
            + "body{background:#121417;color:#E6EDF3;font-family:monospace;font-size:13px;margin:0;padding:14px;line-height:1.55;}"
            + ".bar{display:flex;gap:8px;margin-bottom:10px;font-family:system-ui,sans-serif;}"
            + "button{background:#232830;color:#E6EDF3;border:1px solid #353C47;border-radius:99px;padding:4px 10px;font-size:11px;cursor:pointer;}"
            + ".k{color:#7CC8FF;}.s{color:#A5E6A1;}.n{color:#F0B36B;}.b{color:#D4A5FF;}.null{color:#8B949E;}"
            + "details{margin-left:14px;}summary{cursor:pointer;color:" + accentHex + ";outline:none;user-select:none;}"
            + ".leaf{margin-left:18px;}"
            + "table{width:100%;border-collapse:collapse;font-size:12px;background:#181C22;border-radius:10px;overflow:hidden;}"
            + "th{background:#1F242D;color:" + accentHex + ";text-align:left;padding:7px 9px;border-bottom:1px solid #2B313B;}"
            + "td{padding:6px 9px;border-bottom:1px solid #232831;}"
            + "</style></head><body>"
            + "<div class='bar'><button onclick='showTree()'>Tree View</button><button onclick='showTable()'>Table Grid</button></div>"
            + "<div id='app'></div>"
            + "<script id='raw-json' type='application/json'>" + safeJson + "</script>"
            + "<script>"
            + "let parsed=null;try{parsed=JSON.parse(document.getElementById('raw-json').textContent);}catch(e){}"
            + "function esc(x){return String(x).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');}"
            + "function render(v,key){"
            + "const kp=key!==undefined?'<span class=\"k\">\"'+esc(key)+'\"</span>: ':'';"
            + "if(v===null)return '<div class=\"leaf\">'+kp+'<span class=\"null\">null</span></div>';"
            + "if(typeof v==='boolean')return '<div class=\"leaf\">'+kp+'<span class=\"b\">'+v+'</span></div>';"
            + "if(typeof v==='number')return '<div class=\"leaf\">'+kp+'<span class=\"n\">'+v+'</span></div>';"
            + "if(typeof v==='string')return '<div class=\"leaf\">'+kp+'<span class=\"s\">\"'+esc(v)+'\"</span></div>';"
            + "if(Array.isArray(v)){"
            + "if(!v.length)return '<div class=\"leaf\">'+kp+'[]</div>';"
            + "return '<details open><summary>'+kp+'Array('+v.length+')</summary>'+v.map((x,i)=>render(x,i)).join('')+'</details>';"
            + "}"
            + "const ks=Object.keys(v);"
            + "if(!ks.length)return '<div class=\"leaf\">'+kp+'{}</div>';"
            + "return '<details open><summary>'+kp+'Object{'+ks.length+'}</summary>'+ks.map(k=>render(v[k],k)).join('')+'</details>';"
            + "}"
            + "function showTree(){document.getElementById('app').innerHTML=parsed!==null?render(parsed):esc(document.getElementById('raw-json').textContent);}"
            + "function showTable(){if(!parsed)return showTree();const rows=Array.isArray(parsed)?parsed:Object.entries(parsed).map(([k,v])=>({key:k,value:typeof v==='object'?JSON.stringify(v):v}));"
            + "if(!rows.length||typeof rows[0]!=='object')return showTree();const cols=Array.from(new Set(rows.flatMap(r=>r&&typeof r==='object'?Object.keys(r):['value'])));"
            + "document.getElementById('app').innerHTML='<div style=\"overflow-x:auto\"><table><thead><tr>'+cols.map(c=>'<th>'+esc(c)+'</th>').join('')+'</tr></thead><tbody>'+rows.slice(0,250).map(r=>'<tr>'+cols.map(c=>'<td>'+esc(r&&r[c]!==undefined?(typeof r[c]==='object'?JSON.stringify(r[c]):r[c]):'')+'</td>').join('')+'</tr>').join('')+'</tbody></table></div>';}"
            + "showTree();"
            + "</script></body></html>";
    }

    private static String renderMarkdownToHtml(String md) {
        StringBuilder out = new StringBuilder();
        String[] lines = md.replace("\r\n", "\n").split("\n", -1);
        boolean inCode = false;
        boolean inList = false;
        boolean inTable = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                if (inList) { out.append("</ul>"); inList = false; }
                if (inTable) { out.append("</tbody></table>"); inTable = false; }
                if (!inCode) {
                    out.append("<pre><code>");
                    inCode = true;
                } else {
                    out.append("</code></pre>");
                    inCode = false;
                }
                continue;
            }
            if (inCode) {
                out.append(escapeHtml(line)).append("\n");
                continue;
            }
            // GFM Table rows
            if (trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.length() > 2) {
                if (inList) { out.append("</ul>"); inList = false; }
                String[] cells = trimmed.substring(1, trimmed.length() - 1).split("\\|");
                if (!inTable) {
                    out.append("<table><thead><tr>");
                    for (String c : cells) out.append("<th>").append(inlineMd(c.trim())).append("</th>");
                    out.append("</tr></thead><tbody>");
                    inTable = true;
                    // Skip separator line |---|---|
                    if (i + 1 < lines.length && lines[i + 1].trim().matches("^\\|[\\s:\\-|]+\\|$")) {
                        i++;
                    }
                } else {
                    out.append("<tr>");
                    for (String c : cells) out.append("<td>").append(inlineMd(c.trim())).append("</td>");
                    out.append("</tr>");
                }
                continue;
            } else if (inTable) {
                out.append("</tbody></table>");
                inTable = false;
            }

            if (trimmed.isEmpty()) {
                if (inList) { out.append("</ul>"); inList = false; }
                continue;
            }
            if (trimmed.equals("---") || trimmed.equals("***")) {
                if (inList) { out.append("</ul>"); inList = false; }
                out.append("<hr/>");
                continue;
            }
            if (trimmed.startsWith("#### ")) {
                if (inList) { out.append("</ul>"); inList = false; }
                out.append("<h4>").append(inlineMd(trimmed.substring(5))).append("</h4>");
            } else if (trimmed.startsWith("### ")) {
                if (inList) { out.append("</ul>"); inList = false; }
                out.append("<h3>").append(inlineMd(trimmed.substring(4))).append("</h3>");
            } else if (trimmed.startsWith("## ")) {
                if (inList) { out.append("</ul>"); inList = false; }
                out.append("<h2>").append(inlineMd(trimmed.substring(3))).append("</h2>");
            } else if (trimmed.startsWith("# ")) {
                if (inList) { out.append("</ul>"); inList = false; }
                out.append("<h1>").append(inlineMd(trimmed.substring(2))).append("</h1>");
            } else if (trimmed.startsWith("> ")) {
                if (inList) { out.append("</ul>"); inList = false; }
                out.append("<blockquote>").append(inlineMd(trimmed.substring(2))).append("</blockquote>");
            } else if (trimmed.startsWith("- [x] ") || trimmed.startsWith("- [X] ")) {
                if (!inList) { out.append("<ul>"); inList = true; }
                out.append("<li>☑ ").append(inlineMd(trimmed.substring(6))).append("</li>");
            } else if (trimmed.startsWith("- [ ] ")) {
                if (!inList) { out.append("<ul>"); inList = true; }
                out.append("<li>☐ ").append(inlineMd(trimmed.substring(6))).append("</li>");
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                if (!inList) { out.append("<ul>"); inList = true; }
                out.append("<li>").append(inlineMd(trimmed.substring(2))).append("</li>");
            } else {
                if (inList) { out.append("</ul>"); inList = false; }
                out.append("<p>").append(inlineMd(trimmed)).append("</p>");
            }
        }
        if (inCode) out.append("</code></pre>");
        if (inList) out.append("</ul>");
        if (inTable) out.append("</tbody></table>");
        return out.toString();
    }

    private static String inlineMd(String s) {
        String h = escapeHtml(s);
        h = h.replaceAll("`([^`]+)`", "<code>$1</code>");
        h = h.replaceAll("\\*\\*([^*]+)\\*\\*", "<strong>$1</strong>");
        h = h.replaceAll("\\*([^*]+)\\*", "<em>$1</em>");
        return h;
    }

    private static String highlightXmlAsHtml(String xml) {
        String esc = escapeHtml(xml);
        esc = esc.replaceAll("(&lt;!--[\\s\\S]*?--&gt;)", "<span class='c'>$1</span>");
        esc = esc.replaceAll("(&lt;/?[A-Za-z0-9_:\\-]+)", "<span class='t'>$1</span>");
        esc = esc.replaceAll("(&quot;[^&]*?&quot;)", "<span class='s'>$1</span>");
        return esc;
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;");
    }

    private static String formatForPureView(CodeType type, String raw) {
        if (type == CodeType.JSON) {
            try {
                String trimmed = raw.trim();
                if (trimmed.startsWith("{")) return new JSONObject(trimmed).toString(2);
                if (trimmed.startsWith("[")) return new JSONArray(trimmed).toString(2);
            } catch (Throwable ignored) {}
        }
        return raw;
    }

    private static final Pattern PAT_HTML_COMMENT = Pattern.compile("<!--[\\s\\S]*?-->");
    private static final Pattern PAT_HTML_TAG = Pattern.compile("</?[A-Za-z!][A-Za-z0-9:\\-]*|/?>");
    private static final Pattern PAT_ATTR = Pattern.compile("\\s([A-Za-z_:][A-Za-z0-9_:\\-]*)=");
    private static final Pattern PAT_STRING = Pattern.compile("\"([^\"\\\\]|\\\\.)*\"|'([^'\\\\]|\\\\.)*'");
    private static final Pattern PAT_JSON_KEY = Pattern.compile("\"([^\"\\\\]|\\\\.)*\"(?=\\s*:)");
    private static final Pattern PAT_NUMBER = Pattern.compile("\\b-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?\\b");
    private static final Pattern PAT_BOOL_NULL = Pattern.compile("\\b(true|false|null|None|True|False|undefined)\\b");
    private static final Pattern PAT_KEYWORD = Pattern.compile(
        "\\b(function|const|let|var|return|if|else|for|while|switch|case|break|class|extends|import|from|export|async|await|def|elif|try|except|finally|public|private|protected|static|final|void|int|long|boolean|new|package|fn|struct|impl|pub|use|go|func)\\b");
    private static final Pattern PAT_LINE_COMMENT = Pattern.compile("(?m)(//.*$|#.*$)");

    private static Spannable highlightCode(CodeType type, String text) {
        SpannableStringBuilder ssb = new SpannableStringBuilder(text);
        if (text.length() > 160_000) return ssb;
        if (type == CodeType.HTML || type == CodeType.SVG || type == CodeType.XML || type == CodeType.CANVAS) {
            applyColor(ssb, PAT_HTML_TAG, 0xFF7CC8FF);
            applyColor(ssb, PAT_ATTR, 0xFFF0B36B);
            applyColor(ssb, PAT_STRING, 0xFFA5E6A1);
            applyColor(ssb, PAT_HTML_COMMENT, 0xFF7A828E);
        } else if (type == CodeType.JSON) {
            applyColor(ssb, PAT_STRING, 0xFFA5E6A1);
            applyColor(ssb, PAT_JSON_KEY, 0xFF7CC8FF);
            applyColor(ssb, PAT_NUMBER, 0xFFF0B36B);
            applyColor(ssb, PAT_BOOL_NULL, 0xFFD4A5FF);
        } else if (type == CodeType.MARKDOWN) {
            applyColor(ssb, Pattern.compile("(?m)^.*#{1,6}\\s+.*$"), 0xFF7CC8FF);
            applyColor(ssb, Pattern.compile("`[^`]+`"), 0xFFA5E6A1);
            applyColor(ssb, Pattern.compile("\\*\\*[^*]+\\*\\*"), 0xFFF0B36B);
        } else {
            applyColor(ssb, PAT_KEYWORD, 0xFF7CC8FF);
            applyColor(ssb, PAT_STRING, 0xFFA5E6A1);
            applyColor(ssb, PAT_NUMBER, 0xFFF0B36B);
            applyColor(ssb, PAT_BOOL_NULL, 0xFFD4A5FF);
            applyColor(ssb, PAT_LINE_COMMENT, 0xFF7A828E);
        }
        return ssb;
    }

    private static void applyColor(SpannableStringBuilder ssb, Pattern pattern, int color) {
        Matcher m = pattern.matcher(ssb);
        while (m.find()) {
            ssb.setSpan(new ForegroundColorSpan(color), m.start(), m.end(),
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }
}
