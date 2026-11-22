package com.termux.app.custom;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.termux.app.TermuxActivity;
import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalGraphicsPayload;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Module 2: Lightweight pop-up Graphics Protocol Viewer for Kitty, iTerm2, and Sixel payloads.
 * Offers a Charcoal / Material 3 choice prompt between:
 *  - [ Render Image ] : Translucent pinch-to-zoom & pan overlay with Save & Share.
 *  - [ Dump Raw Code ] : Scrollable decoded text / hex-ASCII view with Copy & Save to Disk.
 */
public final class StudioGraphicsViewerDialog {

    private static final int MAX_DUMP_PREVIEW_CHARS = 48_000;

    private StudioGraphicsViewerDialog() {}

    public static void showChoiceDialog(@NonNull TermuxActivity activity,
                                        @NonNull TerminalGraphicsPayload payload) {
        if (activity.isFinishing() || activity.isDestroyed()) return;

        activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            float d = activity.getResources().getDisplayMetrics().density;
            StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);

            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding((int) (20 * d), (int) (18 * d), (int) (20 * d), (int) (18 * d));

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF161B22);
            bg.setCornerRadius(22f * d);
            bg.setStroke((int) (1.5f * d), palette.primary);
            root.setBackground(bg);

            // Protocol badge
            TextView badge = new TextView(activity);
            badge.setText(payload.protocol.displayName.toUpperCase(Locale.US));
            badge.setTextSize(10.5f);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setTextColor(0xFF121417);
            badge.setPadding((int) (8 * d), (int) (3 * d), (int) (8 * d), (int) (3 * d));
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setColor(palette.primary);
            badgeBg.setCornerRadius(8f * d);
            badge.setBackground(badgeBg);
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            root.addView(badge, badgeLp);

            TextView title = new TextView(activity);
            title.setText("Graphics Payload Intercepted");
            title.setTextSize(17f);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setTextColor(0xFFECEFF1);
            title.setPadding(0, (int) (10 * d), 0, (int) (4 * d));
            root.addView(title);

            String sizeLabel = formatBytes(payload.rawBytes.length);
            String dimLabel = (payload.width > 0 && payload.height > 0)
                ? (payload.width + " × " + payload.height + " px · ") : "";
            TextView meta = new TextView(activity);
            meta.setText(dimLabel + sizeLabel + "\n" + payload.metadata);
            meta.setTextSize(12f);
            meta.setTextColor(0xFF9AA7B4);
            meta.setPadding(0, 0, 0, (int) (16 * d));
            root.addView(meta);

            LinearLayout btnRow = new LinearLayout(activity);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(Gravity.END);

            Button renderBtn = makePillButton(activity, "Render Image", palette.primary, 0xFF121417, d);
            boolean hasImage = payload.decodedBitmap != null && !payload.decodedBitmap.isRecycled();
            renderBtn.setEnabled(hasImage);
            renderBtn.setAlpha(hasImage ? 1f : 0.4f);

            Button dumpBtn = makePillButton(activity, "Dump Raw Code", 0xFF262D37, 0xFFECEFF1, d);
            Button closeBtn = makePillButton(activity, "Dismiss", 0xFF1E242C, 0xFF9AA7B4, d);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) (38 * d));
            lp.setMargins((int) (6 * d), 0, 0, 0);
            btnRow.addView(closeBtn, lp);
            btnRow.addView(dumpBtn, lp);
            btnRow.addView(renderBtn, lp);
            root.addView(btnRow);

            StudioFontHelper.applyGlobalFont(activity, root);

            MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
            builder.setView(root);
            AlertDialog dialog = builder.create();
            if (dialog.getWindow() != null) {
                dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            }
            dialog.show();

            renderBtn.setOnClickListener(v -> {
                dialog.dismiss();
                showRenderOverlay(activity, payload);
            });
            dumpBtn.setOnClickListener(v -> {
                dialog.dismiss();
                showDumpDialog(activity, payload);
            });
            closeBtn.setOnClickListener(v -> dialog.dismiss());
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private static void showRenderOverlay(@NonNull TermuxActivity activity,
                                          @NonNull TerminalGraphicsPayload payload) {
        Bitmap bmp = payload.decodedBitmap;
        if (bmp == null || bmp.isRecycled()) {
            Toast.makeText(activity, "No decodable image bitmap in payload", Toast.LENGTH_SHORT).show();
            return;
        }

        float d = activity.getResources().getDisplayMetrics().density;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);

        Dialog overlay = new Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        overlay.requestWindowFeature(Window.FEATURE_NO_TITLE);

        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(0xD80D1117);

        PinchZoomImageView imageView = new PinchZoomImageView(activity);
        imageView.setImageBitmap(bmp);
        root.addView(imageView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Floating top bar with metadata + Save + Share + Close
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding((int) (14 * d), (int) (10 * d), (int) (14 * d), (int) (10 * d));
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(0xEE161B22);
        barBg.setCornerRadius(18f * d);
        barBg.setStroke((int) d, palette.primary);
        topBar.setBackground(barBg);

        TextView info = new TextView(activity);
        info.setText(payload.protocol.displayName + " · " + bmp.getWidth() + "×" + bmp.getHeight());
        info.setTextColor(0xFFECEFF1);
        info.setTextSize(12.5f);
        info.setTypeface(Typeface.DEFAULT_BOLD);
        topBar.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button saveBtn = makePillButton(activity, "Save", palette.primary, 0xFF121417, d);
        Button shareBtn = makePillButton(activity, "Share", 0xFF262D37, 0xFFECEFF1, d);
        Button closeBtn = makePillButton(activity, "✕", 0xFF2A2226, 0xFFFFB4AB, d);

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, (int) (34 * d));
        btnLp.setMargins((int) (6 * d), 0, 0, 0);
        topBar.addView(saveBtn, btnLp);
        topBar.addView(shareBtn, btnLp);
        topBar.addView(closeBtn, btnLp);

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.gravity = Gravity.TOP;
        barLp.setMargins((int) (12 * d), (int) (36 * d), (int) (12 * d), 0);
        root.addView(topBar, barLp);

        // Subtle pinch hint at bottom
        TextView hint = new TextView(activity);
        hint.setText("Pinch to zoom · Drag to pan · Double-tap to reset");
        hint.setTextColor(0xBB9AA7B4);
        hint.setTextSize(11f);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        hintLp.bottomMargin = (int) (26 * d);
        root.addView(hint, hintLp);

        StudioFontHelper.applyGlobalFont(activity, root);

        overlay.setContentView(root);
        if (overlay.getWindow() != null) {
            overlay.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            overlay.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }

        saveBtn.setOnClickListener(v -> {
            File saved = saveBitmapToHome(bmp);
            if (saved != null) {
                Toast.makeText(activity, "Saved PNG: " + saved.getAbsolutePath(), Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(activity, "Failed to save image", Toast.LENGTH_SHORT).show();
            }
        });

        shareBtn.setOnClickListener(v -> {
            File saved = saveBitmapToHome(bmp);
            if (saved == null) {
                Toast.makeText(activity, "Failed to prepare image for sharing", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                Uri contentUri = Uri.parse("content://" + activity.getPackageName() + ".files" + saved.getAbsolutePath());
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("image/png");
                share.putExtra(Intent.EXTRA_STREAM, contentUri);
                share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.startActivity(Intent.createChooser(share, "Share Terminal Image"));
            } catch (Throwable t) {
                Toast.makeText(activity, "Saved to " + saved.getName() + " (share unavailable)", Toast.LENGTH_SHORT).show();
            }
        });

        closeBtn.setOnClickListener(v -> overlay.dismiss());
        overlay.show();
    }

    private static void showDumpDialog(@NonNull TermuxActivity activity,
                                       @NonNull TerminalGraphicsPayload payload) {
        float d = activity.getResources().getDisplayMetrics().density;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);

        String dumpText = buildDumpPreview(payload.rawBytes);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding((int) (18 * d), (int) (16 * d), (int) (18 * d), (int) (16 * d));

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF161B22);
        bg.setCornerRadius(20f * d);
        bg.setStroke((int) (1.5f * d), palette.primary);
        root.setBackground(bg);

        TextView title = new TextView(activity);
        title.setText("Raw Payload Dump · " + payload.protocol.displayName);
        title.setTextSize(15.5f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(palette.primary);
        root.addView(title);

        TextView sub = new TextView(activity);
        sub.setText(formatBytes(payload.rawBytes.length) + " · " + payload.metadata);
        sub.setTextSize(11.5f);
        sub.setTextColor(0xFF8B949E);
        sub.setPadding(0, (int) (2 * d), 0, (int) (10 * d));
        root.addView(sub);

        TextView codeView = new TextView(activity);
        codeView.setText(dumpText);
        codeView.setTypeface(Typeface.MONOSPACE);
        codeView.setTextSize(10.5f);
        codeView.setTextColor(0xFFD0D7DE);
        codeView.setTextIsSelectable(true);
        codeView.setPadding((int) (10 * d), (int) (10 * d), (int) (10 * d), (int) (10 * d));
        GradientDrawable codeBg = new GradientDrawable();
        codeBg.setColor(0xFF0D1117);
        codeBg.setCornerRadius(12f * d);
        codeBg.setStroke((int) d, 0xFF2D333B);
        codeView.setBackground(codeBg);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(codeView);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, (int) (340 * d));
        root.addView(scroll, scrollLp);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END);
        btnRow.setPadding(0, (int) (12 * d), 0, 0);

        Button copyBtn = makePillButton(activity, "Copy Raw", palette.primary, 0xFF121417, d);
        Button saveBtn = makePillButton(activity, "Save to Disk", 0xFF262D37, 0xFFECEFF1, d);
        Button closeBtn = makePillButton(activity, "Close", 0xFF1E242C, 0xFF9AA7B4, d);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, (int) (36 * d));
        lp.setMargins((int) (6 * d), 0, 0, 0);
        btnRow.addView(closeBtn, lp);
        btnRow.addView(saveBtn, lp);
        btnRow.addView(copyBtn, lp);
        root.addView(btnRow);

        StudioFontHelper.applyGlobalFont(activity, root);

        MaterialAlertDialogBuilder builder = StudioDialogHelper.newThemedBuilder(activity);
        builder.setView(root);
        AlertDialog dialog = builder.create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        dialog.show();

        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Terminal Graphics Dump", dumpText));
                Toast.makeText(activity, "Raw payload copied to clipboard", Toast.LENGTH_SHORT).show();
            }
        });

        saveBtn.setOnClickListener(v -> {
            File saved = saveRawBytesToHome(payload);
            if (saved != null) {
                Toast.makeText(activity, "Saved dump: " + saved.getAbsolutePath(), Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(activity, "Failed to save raw payload", Toast.LENGTH_SHORT).show();
            }
        });

        closeBtn.setOnClickListener(v -> dialog.dismiss());
    }

    @Nullable
    private static File saveBitmapToHome(@NonNull Bitmap bmp) {
        try {
            File dir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
            if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            File outFile = new File(dir, "termux_gfx_" + System.currentTimeMillis() + ".png");
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            return outFile;
        } catch (Throwable t) {
            return null;
        }
    }

    @Nullable
    private static File saveRawBytesToHome(@NonNull TerminalGraphicsPayload payload) {
        try {
            File dir = new File(TermuxConstants.TERMUX_HOME_DIR_PATH);
            if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            String ext = payload.protocol == TerminalGraphicsPayload.Protocol.SIXEL ? "six"
                : (isMostlyPrintable(payload.rawBytes) ? "txt" : "bin");
            File outFile = new File(dir, "termux_dump_" + System.currentTimeMillis() + "." + ext);
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(payload.rawBytes);
            }
            return outFile;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String buildDumpPreview(@NonNull byte[] bytes) {
        if (bytes.length == 0) return "(empty payload)";
        if (isMostlyPrintable(bytes)) {
            int len = Math.min(bytes.length, MAX_DUMP_PREVIEW_CHARS);
            String text = new String(bytes, 0, len, StandardCharsets.UTF_8);
            if (bytes.length > len) {
                text += "\n\n... [truncated " + (bytes.length - len) + " bytes — use Save to Disk for full payload]";
            }
            return text;
        }
        // Hex + ASCII dump for binary payloads (PNG/RGB/etc.)
        int previewLen = Math.min(bytes.length, 4096);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < previewLen; i += 16) {
            sb.append(String.format(Locale.US, "%06X  ", i));
            int rowEnd = Math.min(i + 16, previewLen);
            for (int j = i; j < i + 16; j++) {
                if (j < rowEnd) sb.append(String.format(Locale.US, "%02X ", bytes[j] & 0xFF));
                else sb.append("   ");
            }
            sb.append(" ");
            for (int j = i; j < rowEnd; j++) {
                int ch = bytes[j] & 0xFF;
                sb.append((ch >= 32 && ch <= 126) ? (char) ch : '.');
            }
            sb.append('\n');
        }
        if (bytes.length > previewLen) {
            sb.append("\n... [showing first ").append(previewLen).append(" of ")
                .append(bytes.length).append(" bytes — tap Save to Disk for complete binary]");
        }
        return sb.toString();
    }

    private static boolean isMostlyPrintable(@NonNull byte[] bytes) {
        int sample = Math.min(bytes.length, 512);
        int printable = 0;
        for (int i = 0; i < sample; i++) {
            int b = bytes[i] & 0xFF;
            if ((b >= 32 && b <= 126) || b == '\n' || b == '\r' || b == '\t' || b == 27) {
                printable++;
            }
        }
        return sample > 0 && (printable * 100 / sample) >= 85;
    }

    private static String formatBytes(int len) {
        if (len >= 1024 * 1024) return String.format(Locale.US, "%.2f MB", len / (1024f * 1024f));
        if (len >= 1024) return String.format(Locale.US, "%.1f KB", len / 1024f);
        return len + " B";
    }

    private static Button makePillButton(@NonNull Context ctx, @NonNull String label,
                                         int bgColor, int textColor, float d) {
        Button btn = new Button(ctx);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(12f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setPadding((int) (13 * d), 0, (int) (13 * d), 0);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadius(18f * d);
        btn.setBackground(gd);
        return btn;
    }

    /** Lightweight pinch-to-zoom & pan ImageView for the translucent render overlay. */
    private static final class PinchZoomImageView extends androidx.appcompat.widget.AppCompatImageView {
        private final Matrix mMatrix = new Matrix();
        private final ScaleGestureDetector mScaleDetector;
        private final PointF mLastTouch = new PointF();
        private float mScale = 1f;
        private boolean mDragging = false;
        private boolean mInitialized = false;
        private long mLastTapMs = 0L;

        PinchZoomImageView(@NonNull Context context) {
            super(context);
            setScaleType(ScaleType.MATRIX);
            mScaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(@NonNull ScaleGestureDetector detector) {
                    float factor = detector.getScaleFactor();
                    float nextScale = Math.max(0.5f, Math.min(mScale * factor, 10f));
                    float delta = nextScale / mScale;
                    mScale = nextScale;
                    mMatrix.postScale(delta, delta, detector.getFocusX(), detector.getFocusY());
                    setImageMatrix(mMatrix);
                    return true;
                }
            });
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            super.onLayout(changed, left, top, right, bottom);
            if (!mInitialized) {
                resetToFit();
                mInitialized = true;
            }
        }

        private void resetToFit() {
            if (getDrawable() == null || getWidth() == 0 || getHeight() == 0) return;
            float dw = getDrawable().getIntrinsicWidth();
            float dh = getDrawable().getIntrinsicHeight();
            if (dw <= 0 || dh <= 0) return;
            float scale = Math.min((getWidth() * 0.92f) / dw, (getHeight() * 0.78f) / dh);
            mScale = 1f;
            mMatrix.reset();
            mMatrix.postScale(scale, scale);
            mMatrix.postTranslate((getWidth() - dw * scale) / 2f, (getHeight() - dh * scale) / 2f);
            setImageMatrix(mMatrix);
        }

        @SuppressLint("ClickableViewAccessibility")
        @Override
        public boolean onTouchEvent(MotionEvent event) {
            mScaleDetector.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    long now = System.currentTimeMillis();
                    if (now - mLastTapMs < 280L) {
                        resetToFit();
                    }
                    mLastTapMs = now;
                    mLastTouch.set(event.getX(), event.getY());
                    mDragging = true;
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (mDragging && !mScaleDetector.isInProgress() && event.getPointerCount() == 1) {
                        float dx = event.getX() - mLastTouch.x;
                        float dy = event.getY() - mLastTouch.y;
                        mMatrix.postTranslate(dx, dy);
                        setImageMatrix(mMatrix);
                        mLastTouch.set(event.getX(), event.getY());
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mDragging = false;
                    break;
            }
            return true;
        }
    }
}
