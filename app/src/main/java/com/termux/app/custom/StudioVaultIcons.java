package com.termux.app.custom;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.CornerPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Generates extra-white ({@code #FFFFFFFF}), thick-lined, simple icons with dull, curved,
 * blunted corners for {@link StudioVaultActivity}.
 */
public final class StudioVaultIcons {

    public enum Kind {
        FOLDER,
        PASSWORD,
        PIN,
        KEY,
        API_KEY,
        SCRIPT,
        FILE,
        VIEW_GRID,
        VIEW_LIST,
        VIEW_PREVIEW,
        BACKUP,
        LOCK,
        SHIELD
    }

    private static final int EXTRA_WHITE = 0xFFFFFFFF;

    private StudioVaultIcons() {}

    @NonNull
    public static Kind forEntryType(@NonNull NativeSecretSafeStore.EntryType type) {
        switch (type) {
            case PASSWORD: return Kind.PASSWORD;
            case PIN: return Kind.PIN;
            case API_KEY: return Kind.API_KEY;
            case SCRIPT: return Kind.SCRIPT;
            case FILE: return Kind.FILE;
            case KEY:
            default: return Kind.KEY;
        }
    }

    @NonNull
    public static Kind forFolder(@NonNull String folderName) {
        if (NativeSecretSafeStore.FOLDER_PASSWORDS.equalsIgnoreCase(folderName)) return Kind.PASSWORD;
        if (NativeSecretSafeStore.FOLDER_PINS.equalsIgnoreCase(folderName)) return Kind.PIN;
        if (NativeSecretSafeStore.FOLDER_KEYS.equalsIgnoreCase(folderName)) return Kind.KEY;
        if (NativeSecretSafeStore.FOLDER_API_KEYS.equalsIgnoreCase(folderName)) return Kind.API_KEY;
        if (NativeSecretSafeStore.FOLDER_SCRIPTS.equalsIgnoreCase(folderName)) return Kind.SCRIPT;
        if (NativeSecretSafeStore.FOLDER_FILES.equalsIgnoreCase(folderName)) return Kind.FILE;
        return Kind.FOLDER;
    }

    @NonNull
    public static Drawable create(@NonNull Kind kind, int tintColor, float strokeRatio) {
        return new BluntedLineDrawable(kind, tintColor, strokeRatio);
    }

    @NonNull
    public static Drawable createExtraWhite(@NonNull Kind kind) {
        return new BluntedLineDrawable(kind, EXTRA_WHITE, 0.088f);
    }

    private static final class BluntedLineDrawable extends Drawable {

        private final Kind mKind;
        private final int mColor;
        private final float mStrokeRatio;
        private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();
        private final RectF mRect = new RectF();

        BluntedLineDrawable(@NonNull Kind kind, int color, float strokeRatio) {
            mKind = kind;
            mColor = color;
            mStrokeRatio = strokeRatio;

            mStrokePaint.setStyle(Paint.Style.STROKE);
            mStrokePaint.setColor(color);
            mStrokePaint.setStrokeCap(Paint.Cap.ROUND);
            mStrokePaint.setStrokeJoin(Paint.Join.ROUND);

            mFillPaint.setStyle(Paint.Style.FILL);
            mFillPaint.setColor(color);
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            float s = Math.min(w, h);
            if (s <= 0f) return;

            float ox = b.left + (w - s) * 0.5f;
            float oy = b.top + (h - s) * 0.5f;

            float stroke = Math.max(2.2f, s * mStrokeRatio);
            float bluntCorner = s * 0.105f;
            mStrokePaint.setStrokeWidth(stroke);
            mStrokePaint.setPathEffect(new CornerPathEffect(bluntCorner));

            canvas.save();
            canvas.translate(ox, oy);

            switch (mKind) {
                case FOLDER:
                    drawFolder(canvas, s);
                    break;
                case PASSWORD:
                    drawPassword(canvas, s);
                    break;
                case PIN:
                    drawPin(canvas, s);
                    break;
                case KEY:
                    drawKey(canvas, s);
                    break;
                case API_KEY:
                    drawApiKey(canvas, s);
                    break;
                case SCRIPT:
                    drawScript(canvas, s);
                    break;
                case FILE:
                    drawLockedFile(canvas, s);
                    break;
                case VIEW_GRID:
                    drawViewGrid(canvas, s);
                    break;
                case VIEW_LIST:
                    drawViewList(canvas, s);
                    break;
                case VIEW_PREVIEW:
                    drawViewPreview(canvas, s);
                    break;
                case BACKUP:
                    drawBackup(canvas, s);
                    break;
                case LOCK:
                    drawLock(canvas, s);
                    break;
                case SHIELD:
                    drawShield(canvas, s);
                    break;
            }

            canvas.restore();
        }

        private void drawFolder(Canvas c, float s) {
            mPath.reset();
            mPath.moveTo(s * 0.12f, s * 0.24f);
            mPath.lineTo(s * 0.43f, s * 0.24f);
            mPath.lineTo(s * 0.53f, s * 0.34f);
            mPath.lineTo(s * 0.88f, s * 0.34f);
            mPath.lineTo(s * 0.88f, s * 0.80f);
            mPath.lineTo(s * 0.12f, s * 0.80f);
            mPath.close();
            c.drawPath(mPath, mStrokePaint);
        }

        private void drawPassword(Canvas c, float s) {
            // Simple blunted padlock body + curved top shackle
            mStrokePaint.setPathEffect(null);
            float r = s * 0.14f;
            mRect.set(s * 0.18f, s * 0.44f, s * 0.82f, s * 0.86f);
            c.drawRoundRect(mRect, r, r, mStrokePaint);

            mPath.reset();
            mPath.moveTo(s * 0.33f, s * 0.44f);
            mPath.lineTo(s * 0.33f, s * 0.31f);
            mRect.set(s * 0.33f, s * 0.14f, s * 0.67f, s * 0.48f);
            mPath.arcTo(mRect, 180f, 180f, false);
            mPath.lineTo(s * 0.67f, s * 0.44f);
            c.drawPath(mPath, mStrokePaint);

            // Simple blunted dots inside lock
            float dotR = s * 0.048f;
            c.drawCircle(s * 0.36f, s * 0.65f, dotR, mFillPaint);
            c.drawCircle(s * 0.50f, s * 0.65f, dotR, mFillPaint);
            c.drawCircle(s * 0.64f, s * 0.65f, dotR, mFillPaint);
        }

        private void drawPin(Canvas c, float s) {
            // Blunted square frame with 4 rounded keypad dots
            mStrokePaint.setPathEffect(null);
            float r = s * 0.18f;
            mRect.set(s * 0.14f, s * 0.14f, s * 0.86f, s * 0.86f);
            c.drawRoundRect(mRect, r, r, mStrokePaint);

            float dotR = s * 0.058f;
            c.drawCircle(s * 0.38f, s * 0.38f, dotR, mFillPaint);
            c.drawCircle(s * 0.62f, s * 0.38f, dotR, mFillPaint);
            c.drawCircle(s * 0.38f, s * 0.62f, dotR, mFillPaint);
            c.drawCircle(s * 0.62f, s * 0.62f, dotR, mFillPaint);
        }

        private void drawKey(Canvas c, float s) {
            mStrokePaint.setPathEffect(new CornerPathEffect(s * 0.06f));
            c.drawCircle(s * 0.32f, s * 0.50f, s * 0.17f, mStrokePaint);
            c.drawLine(s * 0.49f, s * 0.50f, s * 0.86f, s * 0.50f, mStrokePaint);
            c.drawLine(s * 0.72f, s * 0.50f, s * 0.72f, s * 0.66f, mStrokePaint);
            c.drawLine(s * 0.86f, s * 0.50f, s * 0.86f, s * 0.63f, mStrokePaint);
        }

        private void drawApiKey(Canvas c, float s) {
            // Simple blunted card/document with thick bracket & token dot
            mStrokePaint.setPathEffect(null);
            float r = s * 0.16f;
            mRect.set(s * 0.14f, s * 0.22f, s * 0.86f, s * 0.78f);
            c.drawRoundRect(mRect, r, r, mStrokePaint);

            mStrokePaint.setPathEffect(new CornerPathEffect(s * 0.05f));
            mPath.reset();
            mPath.moveTo(s * 0.38f, s * 0.40f);
            mPath.lineTo(s * 0.28f, s * 0.50f);
            mPath.lineTo(s * 0.38f, s * 0.60f);
            c.drawPath(mPath, mStrokePaint);

            mPath.reset();
            mPath.moveTo(s * 0.62f, s * 0.40f);
            mPath.lineTo(s * 0.72f, s * 0.50f);
            mPath.lineTo(s * 0.62f, s * 0.60f);
            c.drawPath(mPath, mStrokePaint);

            c.drawCircle(s * 0.50f, s * 0.50f, s * 0.048f, mFillPaint);
        }

        private void drawScript(Canvas c, float s) {
            // Simple blunted file sheet with terminal >_ glyph
            mPath.reset();
            mPath.moveTo(s * 0.20f, s * 0.13f);
            mPath.lineTo(s * 0.62f, s * 0.13f);
            mPath.lineTo(s * 0.80f, s * 0.31f);
            mPath.lineTo(s * 0.80f, s * 0.87f);
            mPath.lineTo(s * 0.20f, s * 0.87f);
            mPath.close();
            c.drawPath(mPath, mStrokePaint);

            mStrokePaint.setPathEffect(new CornerPathEffect(s * 0.05f));
            mPath.reset();
            mPath.moveTo(s * 0.34f, s * 0.46f);
            mPath.lineTo(s * 0.47f, s * 0.56f);
            mPath.lineTo(s * 0.34f, s * 0.66f);
            c.drawPath(mPath, mStrokePaint);

            c.drawLine(s * 0.54f, s * 0.66f, s * 0.67f, s * 0.66f, mStrokePaint);
        }

        private void drawLockedFile(Canvas c, float s) {
            // Simple blunted document with rounded lines
            mPath.reset();
            mPath.moveTo(s * 0.20f, s * 0.13f);
            mPath.lineTo(s * 0.62f, s * 0.13f);
            mPath.lineTo(s * 0.80f, s * 0.31f);
            mPath.lineTo(s * 0.80f, s * 0.87f);
            mPath.lineTo(s * 0.20f, s * 0.87f);
            mPath.close();
            c.drawPath(mPath, mStrokePaint);

            mStrokePaint.setPathEffect(null);
            c.drawLine(s * 0.34f, s * 0.47f, s * 0.66f, s * 0.47f, mStrokePaint);
            c.drawLine(s * 0.34f, s * 0.62f, s * 0.60f, s * 0.62f, mStrokePaint);
            c.drawLine(s * 0.34f, s * 0.74f, s * 0.50f, s * 0.74f, mStrokePaint);
        }

        private void drawViewGrid(Canvas c, float s) {
            mStrokePaint.setPathEffect(null);
            float r = s * 0.09f;
            mRect.set(s * 0.14f, s * 0.14f, s * 0.44f, s * 0.44f);
            c.drawRoundRect(mRect, r, r, mStrokePaint);
            mRect.set(s * 0.56f, s * 0.14f, s * 0.86f, s * 0.44f);
            c.drawRoundRect(mRect, r, r, mStrokePaint);
            mRect.set(s * 0.14f, s * 0.56f, s * 0.44f, s * 0.86f);
            c.drawRoundRect(mRect, r, r, mStrokePaint);
            mRect.set(s * 0.56f, s * 0.56f, s * 0.86f, s * 0.86f);
            c.drawRoundRect(mRect, r, r, mStrokePaint);
        }

        private void drawViewList(Canvas c, float s) {
            mStrokePaint.setPathEffect(null);
            c.drawLine(s * 0.16f, s * 0.26f, s * 0.84f, s * 0.26f, mStrokePaint);
            c.drawLine(s * 0.16f, s * 0.50f, s * 0.84f, s * 0.50f, mStrokePaint);
            c.drawLine(s * 0.16f, s * 0.74f, s * 0.84f, s * 0.74f, mStrokePaint);
        }

        private void drawViewPreview(Canvas c, float s) {
            mStrokePaint.setPathEffect(null);
            float r = s * 0.14f;
            mRect.set(s * 0.14f, s * 0.16f, s * 0.86f, s * 0.62f);
            c.drawRoundRect(mRect, r, r, mStrokePaint);
            c.drawLine(s * 0.18f, s * 0.78f, s * 0.74f, s * 0.78f, mStrokePaint);
        }

        private void drawBackup(Canvas c, float s) {
            mStrokePaint.setPathEffect(new CornerPathEffect(s * 0.08f));
            mPath.reset();
            mPath.moveTo(s * 0.18f, s * 0.62f);
            mPath.lineTo(s * 0.18f, s * 0.82f);
            mPath.lineTo(s * 0.82f, s * 0.82f);
            mPath.lineTo(s * 0.82f, s * 0.62f);
            c.drawPath(mPath, mStrokePaint);

            c.drawLine(s * 0.50f, s * 0.18f, s * 0.50f, s * 0.62f, mStrokePaint);
            mPath.reset();
            mPath.moveTo(s * 0.34f, s * 0.46f);
            mPath.lineTo(s * 0.50f, s * 0.64f);
            mPath.lineTo(s * 0.66f, s * 0.46f);
            c.drawPath(mPath, mStrokePaint);
        }

        private void drawLock(Canvas c, float s) {
            drawPassword(c, s);
        }

        private void drawShield(Canvas c, float s) {
            mPath.reset();
            mPath.moveTo(s * 0.50f, s * 0.14f);
            mPath.lineTo(s * 0.82f, s * 0.27f);
            mPath.lineTo(s * 0.80f, s * 0.56f);
            mPath.lineTo(s * 0.50f, s * 0.86f);
            mPath.lineTo(s * 0.20f, s * 0.56f);
            mPath.lineTo(s * 0.18f, s * 0.27f);
            mPath.close();
            c.drawPath(mPath, mStrokePaint);
        }

        @Override
        public void setAlpha(int alpha) {
            mStrokePaint.setAlpha(alpha);
            mFillPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(@Nullable ColorFilter colorFilter) {
            mStrokePaint.setColorFilter(colorFilter);
            mFillPaint.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
