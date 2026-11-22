package com.termux.app.custom;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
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
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scrollable Material 3 multi-format Render Engine pop-up.
 *
 * <p>Supports toggling between <b>Assembled</b> (live render) and <b>Pure Code / Raw</b> for:</p>
 * <ul>
 *   <li><b>Code &amp; Markup</b>: HTML, SVG, Markdown, interactive JSON, XML, CSS</li>
 *   <li><b>Images &amp; Animated Media</b>: PNG, JPEG, GIF (animated), WebP, BMP (pinch-zoomable)</li>
 *   <li><b>Documents</b>: PDF rendered natively via Android {@link PdfRenderer}</li>
 * </ul>
 */
public final class StudioCodePreviewDialog {

    public enum CodeType {
        HTML("HTML", false, "text/html"),
        SVG("SVG", false, "image/svg+xml"),
        MARKDOWN("MARKDOWN", false, "text/markdown"),
        JSON("JSON", false, "application/json"),
        XML("XML", false, "application/xml"),
        CSS("CSS", false, "text/css"),
        CODE("CODE", false, "text/plain"),
        PNG("PNG", true, "image/png"),
        JPEG("JPEG", true, "image/jpeg"),
        GIF("GIF", true, "image/gif"),
        WEBP("WEBP", true, "image/webp"),
        BMP("BMP", true, "image/bmp"),
        PDF("PDF", true, "application/pdf");

        public final String label;
        public final boolean isBinary;
        public final String mimeType;

        CodeType(String label, boolean isBinary, String mimeType) {
            this.label = label;
            this.isBinary = isBinary;
            this.mimeType = mimeType;
        }

        public boolean isRasterImage() {
            return this == PNG || this == JPEG || this == GIF || this == WEBP || this == BMP;
        }
    }

    private static final int MAX_PDF_PAGES = 30;
    private static final int MAX_HEX_DUMP_BYTES = 4096;

    private final Activity mActivity;
    private final CodeType mCodeType;
    @Nullable private final String mRawCode;
    @Nullable private final byte[] mBinaryBytes;
    @Nullable private final File mSourceFile;
    @Nullable private final String mDisplayTitle;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mRenderExecutor = Executors.newSingleThreadExecutor();
    private final List<Bitmap> mPdfBitmaps = new ArrayList<>();

    private Dialog mDialog;
    private View mHeaderView;
    private View mFooterView;
    private WebView mWebView;
    private ScrollView mPdfScrollView;
    private View mPureCodeContainer;
    private TextView mTabAssembled;
    private TextView mTabPureCode;
    private TextView mWrapToggleBtn;
    private TextView mCodeTextView;
    private HorizontalScrollView mCodeHScroll;
    private File mTempPdfFile;

    private boolean mWordWrap = true;
    private boolean mIsAssembledMode = true;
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
    }

    @SuppressLint("SetJavaScriptEnabled")
    public void preRenderAndShow(@Nullable Runnable onReadyToShow, @Nullable Runnable onClosed) {
        if (mActivity.isFinishing() || mActivity.isDestroyed()) {
            if (onReadyToShow != null) onReadyToShow.run();
            if (onClosed != null) onClosed.run();
            return;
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
        header.setPadding(dp(18), dp(14), dp(16), dp(12));
        header.setBackgroundColor(bgDeep);
        mHeaderView = header;

        TextView badge = new TextView(mActivity);
        badge.setText(mCodeType.label);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(0xFF0E1114);
        badge.setMaxLines(1);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(accent);
        badgeBg.setCornerRadius(dp(99));
        badge.setBackground(badgeBg);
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
        toggleLp.leftMargin = dp(8);
        toggleGroup.setLayoutParams(toggleLp);

        mTabAssembled = createSegmentButton("Assembled");
        mTabPureCode = createSegmentButton(mCodeType.isBinary ? "Raw Info" : "Pure Code");
        toggleGroup.addView(mTabAssembled);
        toggleGroup.addView(mTabPureCode);
        header.addView(toggleGroup);

        View spacer = new View(mActivity);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        if (!mCodeType.isBinary) {
            TextView copyBtn = createHeaderAction("Copy", textPrimary, 0xFF232830);
            copyBtn.setOnClickListener(v -> copyRawCode());
            header.addView(copyBtn);
        }

        TextView closeBtn = createHeaderAction("✕", textPrimary, 0xFF2A2024);
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        closeLp.leftMargin = dp(6);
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

            renderPdfPagesAsync(pagesCol, accent, dispatchReady);
        } else {
            mWebView = new WebView(mActivity);
            mWebView.setBackgroundColor(mCodeType == CodeType.HTML ? Color.WHITE : bgDeep);
            mWebView.setVerticalScrollBarEnabled(true);
            mWebView.setHorizontalScrollBarEnabled(true);
            WebSettings ws = mWebView.getSettings();
            ws.setJavaScriptEnabled(!mCodeType.isRasterImage());
            ws.setDomStorageEnabled(true);
            ws.setAllowFileAccess(false);
            ws.setAllowContentAccess(false);
            ws.setLoadWithOverviewMode(true);
            ws.setUseWideViewPort(mCodeType == CodeType.HTML || mCodeType == CodeType.SVG || mCodeType.isRasterImage());
            ws.setBuiltInZoomControls(true);
            ws.setDisplayZoomControls(false);
            ws.setSupportZoom(true);

            mWebView.setWebViewClient(new WebViewClient() {
                @Override
                public void onPageFinished(WebView view, String url) {
                    super.onPageFinished(view, url);
                    if (mCodeType.isRasterImage() && mAssembledBodyHeightPx > 0) {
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
                                            mAssembledBodyHeightPx = Math.round(cssH * density) + dp(20);
                                        }
                                    } catch (Throwable ignored) {}
                                }
                                if (mReadyDispatched && mIsAssembledMode) {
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

                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return true;
                }
            });

            body.addView(mWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        // --- Pure Code / Raw Info Container ---
        LinearLayout pureWrapper = new LinearLayout(mActivity);
        pureWrapper.setOrientation(LinearLayout.VERTICAL);
        pureWrapper.setBackgroundColor(bgDeep);
        pureWrapper.setVisibility(View.GONE);

        LinearLayout pureSubBar = new LinearLayout(mActivity);
        pureSubBar.setOrientation(LinearLayout.HORIZONTAL);
        pureSubBar.setGravity(Gravity.CENTER_VERTICAL);
        pureSubBar.setPadding(dp(14), dp(6), dp(14), dp(6));
        pureSubBar.setBackgroundColor(0xFF15181D);

        TextView pureHint = new TextView(mActivity);
        pureHint.setText(mCodeType.isBinary ? "Binary Header & Hex Inspection" : "Source View · Select or copy");
        pureHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        pureHint.setTextColor(textSecondary);
        pureSubBar.addView(pureHint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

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

        if (mCodeType.isBinary) {
            String binInfo = buildBinaryInspectionText();
            mCodeTextView.setText(binInfo);
            mPureCodeBodyHeightPx = estimateTextBodyHeightPx(binInfo);
        } else {
            String src = mRawCode != null ? mRawCode : "";
            String formatted = formatForPureView(mCodeType, src);
            mCodeTextView.setText(highlightCode(mCodeType, formatted));
            mPureCodeBodyHeightPx = estimateTextBodyHeightPx(formatted);
        }

        mCodeHScroll.addView(mCodeTextView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        codeVScroll.addView(mCodeHScroll, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pureWrapper.addView(codeVScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mPureCodeContainer = pureWrapper;
        body.addView(pureWrapper, new FrameLayout.LayoutParams(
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
        footer.setPadding(dp(18), dp(10), dp(16), dp(14));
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

        mTabAssembled.setOnClickListener(v -> setMode(true, accent, textSecondary));
        mTabPureCode.setOnClickListener(v -> setMode(false, accent, textSecondary));
        setMode(true, accent, textSecondary);

        StudioFontHelper.applyGlobalFont(mActivity, root);
        mCodeTextView.setTypeface(Typeface.MONOSPACE);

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
            if (mCodeType.isRasterImage()) {
                loadRasterImageAsync(accent, dispatchReady);
            } else {
                String htmlToRender = buildAssembledHtml(mCodeType, mRawCode != null ? mRawCode : "", accent);
                mWebView.loadDataWithBaseURL("https://localhost.studio/", htmlToRender, "text/html", "UTF-8", null);
            }
            mHandler.postDelayed(dispatchReady, 950L);
        }
    }

    private void loadRasterImageAsync(int accent, @NonNull Runnable dispatchReady) {
        mRenderExecutor.execute(() -> {
            try {
                byte[] bytes = readPayloadBytes(16 * 1024 * 1024);
                if (bytes == null || bytes.length == 0) {
                    mHandler.post(dispatchReady);
                    return;
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
                String dims = (opts.outWidth > 0 && opts.outHeight > 0)
                    ? (opts.outWidth + " × " + opts.outHeight + " px")
                    : mCodeType.label;

                // Size the dialog body snugly to the rendered image's natural aspect ratio
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
                    int maxContentW = Math.max(dp(220), dm.widthPixels - dp(72));
                    int displayW = Math.min(maxContentW, Math.max(dp(160), (int) (opts.outWidth * dm.density)));
                    int displayH = Math.max(dp(80), (int) ((long) displayW * opts.outHeight / opts.outWidth));
                    mAssembledBodyHeightPx = displayH + dp(78);
                }

                String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
                String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accent));
                String titleEsc = escapeHtml(mDisplayTitle != null ? mDisplayTitle : mCodeType.label);
                String html = "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=5,user-scalable=yes'>"
                    + "<style>"
                    + "html,body{margin:0;padding:14px;background:#121417;color:#E6EDF3;font-family:system-ui,sans-serif;"
                    + "display:flex;flex-direction:column;align-items:center;justify-content:center;box-sizing:border-box;}"
                    + ".meta{font-size:12px;color:#9BA3AF;margin-bottom:10px;text-align:center;}"
                    + ".meta b{color:" + accentHex + ";}"
                    + ".frame{background-image:linear-gradient(45deg,#1d2128 25%,transparent 25%),"
                    + "linear-gradient(-45deg,#1d2128 25%,transparent 25%),"
                    + "linear-gradient(45deg,transparent 75%,#1d2128 75%),"
                    + "linear-gradient(-45deg,transparent 75%,#1d2128 75%);"
                    + "background-size:16px 16px;background-position:0 0,0 8px,8px -8px,-8px 0;"
                    + "background-color:#15181d;border-radius:16px;padding:8px;box-shadow:0 8px 28px rgba(0,0,0,.5);}"
                    + "img{display:block;max-width:100%;height:auto;border-radius:10px;}"
                    + "</style></head><body>"
                    + "<div class='meta'><b>" + titleEsc + "</b> · " + escapeHtml(dims) + " · " + formatBytes(bytes.length) + "</div>"
                    + "<div class='frame'><img src='data:" + mCodeType.mimeType + ";base64," + b64 + "' alt='" + titleEsc + "'/></div>"
                    + "</body></html>";

                mHandler.post(() -> {
                    if (mDismissed || mWebView == null) return;
                    mWebView.loadDataWithBaseURL("https://localhost.studio/", html, "text/html", "UTF-8", null);
                });
            } catch (Throwable t) {
                mHandler.post(dispatchReady);
            }
        });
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
                        } else if (mReadyDispatched && mIsAssembledMode) {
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
        sb.append("Format: ").append(mCodeType.label).append(" (").append(mCodeType.mimeType).append(")\n");
        if (mDisplayTitle != null && !mDisplayTitle.isEmpty()) {
            sb.append("Source: ").append(mDisplayTitle).append('\n');
        }
        long size = getPayloadByteCount();
        sb.append("Size:   ").append(formatBytes(size)).append(" (").append(size).append(" bytes)\n");

        byte[] sample = readPayloadBytes(MAX_HEX_DUMP_BYTES);
        if (sample != null && sample.length > 0) {
            if (mCodeType.isRasterImage()) {
                byte[] full = mSourceFile != null && mSourceFile.isFile() ? null : mBinaryBytes;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                if (mSourceFile != null && mSourceFile.isFile()) {
                    BitmapFactory.decodeFile(mSourceFile.getAbsolutePath(), opts);
                } else if (full != null) {
                    BitmapFactory.decodeByteArray(full, 0, full.length, opts);
                }
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    sb.append("Pixels: ").append(opts.outWidth).append(" × ").append(opts.outHeight).append('\n');
                }
            }
            sb.append("\n--- Header Hex / ASCII (first ").append(sample.length).append(" bytes) ---\n\n");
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
        if (mCodeType.isBinary) {
            String name = mDisplayTitle != null ? (mDisplayTitle + " · ") : "";
            return name + sizeLabel + " · Close to return to ~ $";
        }
        int lineCount = countLines(mRawCode != null ? mRawCode : "");
        return lineCount + " lines · " + sizeLabel + " · Close to return to ~ $";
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
        int lines = Math.max(4, countLines(text != null ? text : ""));
        return lines * dp(18) + dp(88);
    }

    private int measureChromeHeightPx() {
        int h = 0;
        if (mHeaderView != null && mHeaderView.getHeight() > 0) h += mHeaderView.getHeight();
        else h += dp(58);
        if (mFooterView != null && mFooterView.getHeight() > 0) h += mFooterView.getHeight();
        else h += dp(52);
        return h + dp(4);
    }

    private void applyDialogWindowBounds() {
        if (mDialog == null || mDialog.getWindow() == null) return;
        Window window = mDialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        DisplayMetrics dm = mActivity.getResources().getDisplayMetrics();
        int width = Math.max(dp(300), dm.widthPixels - dp(24));
        int maxHeight = Math.max(dp(320), (int) (dm.heightPixels * 0.82f));
        int minHeight = dp(220);

        int desiredBodyPx = mIsAssembledMode ? mAssembledBodyHeightPx : mPureCodeBodyHeightPx;
        int height;
        if (desiredBodyPx > 0) {
            height = Math.max(minHeight, Math.min(maxHeight, measureChromeHeightPx() + desiredBodyPx));
        } else {
            height = Math.max(minHeight, (int) (dm.heightPixels * 0.52f));
        }

        WindowManager.LayoutParams lp = window.getAttributes();
        lp.width = width;
        lp.height = height;
        lp.gravity = Gravity.CENTER;
        lp.dimAmount = 0.72f;
        window.setAttributes(lp);
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
    }

    private void setMode(boolean assembled, int accent, int mutedText) {
        mIsAssembledMode = assembled;
        if (mWebView != null) mWebView.setVisibility(assembled ? View.VISIBLE : View.GONE);
        if (mPdfScrollView != null) mPdfScrollView.setVisibility(assembled ? View.VISIBLE : View.GONE);
        if (mPureCodeContainer != null) mPureCodeContainer.setVisibility(assembled ? View.GONE : View.VISIBLE);

        applySegmentStyle(mTabAssembled, assembled, accent, mutedText);
        applySegmentStyle(mTabPureCode, !assembled, accent, mutedText);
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

    private void copyRawCode() {
        if (mRawCode == null) return;
        try {
            ClipboardManager cm = (ClipboardManager) mActivity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Termux Studio Code", mRawCode));
                Toast.makeText(mActivity, "Copied " + mCodeType.label + " code", Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {}
    }

    private TextView createSegmentButton(String label) {
        TextView tv = new TextView(mActivity);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setMaxLines(1);
        tv.setPadding(dp(10), dp(5), dp(10), dp(5));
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
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        tv.setTextColor(textColor);
        tv.setPadding(dp(10), dp(5), dp(10), dp(5));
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
    /* Assembled HTML builders for text/markup types                                                */
    /* -------------------------------------------------------------------------------------------- */

    @NonNull
    static String buildAssembledHtml(@NonNull CodeType type, @NonNull String raw, int accentColor) {
        String accentHex = String.format(Locale.US, "#%06X", (0xFFFFFF & accentColor));
        switch (type) {
            case HTML: {
                String lower = raw.toLowerCase(Locale.ROOT);
                if (lower.contains("<html") || lower.contains("<!doctype")) {
                    return raw;
                }
                return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<style>body{font-family:system-ui,-apple-system,sans-serif;background:#121417;color:#E6EDF3;margin:16px;line-height:1.55;}a{color:" + accentHex + ";}</style>"
                    + "</head><body>" + raw + "</body></html>";
            }
            case SVG:
                return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<style>html,body{margin:0;padding:18px;background:#121417;color:#E6EDF3;display:flex;align-items:center;justify-content:center;box-sizing:border-box;}"
                    + "svg{max-width:100%;height:auto;border-radius:14px;background:#181B20;padding:12px;box-shadow:0 6px 24px rgba(0,0,0,.45);}</style>"
                    + "</head><body>" + raw + "</body></html>";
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
                    + "ul,ol{padding-left:22px;}li{margin:4px 0;}a{color:" + accentHex + ";}"
                    + "hr{border:none;border-top:1px solid #2B313B;margin:16px 0;}"
                    + "</style></head><body>" + renderMarkdownToHtml(raw) + "</body></html>";
            case JSON:
                return buildInteractiveJsonHtml(raw, accentHex);
            case XML:
                return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<style>body{background:#121417;color:#E6EDF3;font-family:monospace;font-size:13px;padding:14px;margin:0;white-space:pre-wrap;line-height:1.5;}"
                    + ".t{color:#7CC8FF;font-weight:600;}.a{color:#F0B36B;}.s{color:#A5E6A1;}.c{color:#7D8590;font-style:italic;}</style>"
                    + "</head><body>" + highlightXmlAsHtml(raw) + "</body></html>";
            default:
                return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<style>body{background:#121417;color:#E6EDF3;font-family:monospace;font-size:13px;padding:14px;margin:0;white-space:pre-wrap;line-height:1.55;}</style>"
                    + "</head><body>" + escapeHtml(raw) + "</body></html>";
        }
    }

    private static String buildInteractiveJsonHtml(String raw, String accentHex) {
        String safeJson = raw.replace("</", "<\\/");
        return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
            + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
            + "<style>"
            + "body{background:#121417;color:#E6EDF3;font-family:monospace;font-size:13px;margin:0;padding:14px;line-height:1.55;}"
            + ".k{color:#7CC8FF;}.s{color:#A5E6A1;}.n{color:#F0B36B;}.b{color:#D4A5FF;}.null{color:#8B949E;}"
            + "details{margin-left:14px;}summary{cursor:pointer;color:" + accentHex + ";outline:none;user-select:none;}"
            + ".leaf{margin-left:18px;}"
            + "</style></head><body><div id='app'></div>"
            + "<script id='raw-json' type='application/json'>" + safeJson + "</script>"
            + "<script>"
            + "try{"
            + "const data=JSON.parse(document.getElementById('raw-json').textContent);"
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
            + "document.getElementById('app').innerHTML=render(data);"
            + "}catch(e){document.getElementById('app').textContent=document.getElementById('raw-json').textContent;}"
            + "</script></body></html>";
    }

    private static String renderMarkdownToHtml(String md) {
        StringBuilder out = new StringBuilder();
        String[] lines = md.replace("\r\n", "\n").split("\n", -1);
        boolean inCode = false;
        boolean inList = false;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                if (inList) { out.append("</ul>"); inList = false; }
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
                if (trimmed.startsWith("{")) return new org.json.JSONObject(trimmed).toString(2);
                if (trimmed.startsWith("[")) return new org.json.JSONArray(trimmed).toString(2);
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
    private static final Pattern PAT_BOOL_NULL = Pattern.compile("\\b(true|false|null)\\b");

    private static Spannable highlightCode(CodeType type, String text) {
        SpannableStringBuilder ssb = new SpannableStringBuilder(text);
        if (text.length() > 160_000) return ssb;
        if (type == CodeType.HTML || type == CodeType.SVG || type == CodeType.XML) {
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
            applyColor(ssb, Pattern.compile("(?m)^#{1,6}\\s+.*$"), 0xFF7CC8FF);
            applyColor(ssb, Pattern.compile("`[^`]+`"), 0xFFA5E6A1);
            applyColor(ssb, Pattern.compile("\\*\\*[^*]+\\*\\*"), 0xFFF0B36B);
        } else {
            applyColor(ssb, PAT_STRING, 0xFFA5E6A1);
            applyColor(ssb, PAT_NUMBER, 0xFFF0B36B);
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
