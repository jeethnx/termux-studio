package com.termux.app.custom;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.shape.MaterialShapeDrawable;
import com.google.android.material.shape.ShapeAppearanceModel;
import com.termux.R;

/**
 * Shared builders so every dialog / sheet / control in the app is a 32dp Material 3 surface,
 * tinted from {@link StudioThemeEngine#getActivePalette(Context)} and rendered in the studio font.
 */
public final class StudioDialogs {

    public static final float CORNER_DP = 32f;

    private StudioDialogs() {}

    /** A {@link MaterialAlertDialogBuilder} whose container is a #1B1E23 surface with 32dp corners. */
    @NonNull
    public static MaterialAlertDialogBuilder builder(@NonNull Context context) {
        MaterialShapeDrawable background = new MaterialShapeDrawable(ShapeAppearanceModel.builder()
            .setAllCornerSizes(StudioThemeEngine.dpToPx(context, CORNER_DP)).build());
        background.setFillColor(ColorStateList.valueOf(ContextCompat.getColor(context, R.color.charcoal_surface)));
        return new MaterialAlertDialogBuilder(context).setBackground(background);
    }

    /** Show a dialog built with {@link #builder(Context)}, then apply the studio font and palette button tint. */
    @NonNull
    public static androidx.appcompat.app.AlertDialog show(@NonNull Context context,
                                                          @NonNull MaterialAlertDialogBuilder builder) {
        androidx.appcompat.app.AlertDialog dialog = builder.show();
        style(context, dialog);
        return dialog;
    }

    /** Apply studio font + palette button colors to an already shown dialog. */
    public static void style(@NonNull Context context, @Nullable Dialog dialog) {
        if (dialog == null) return;
        StudioFontHelper.applyToDialog(context, dialog);
        if (dialog instanceof androidx.appcompat.app.AlertDialog) {
            int primary = StudioThemeEngine.getActivePalette(context).primary;
            androidx.appcompat.app.AlertDialog alert = (androidx.appcompat.app.AlertDialog) dialog;
            int[] which = {Dialog.BUTTON_POSITIVE, Dialog.BUTTON_NEGATIVE, Dialog.BUTTON_NEUTRAL};
            for (int w : which) {
                android.widget.Button b = alert.getButton(w);
                if (b != null) b.setTextColor(primary);
            }
        }
    }

    /**
     * Extra-rounded tonal pill button (64dp tall, 32dp corners) filled with the palette container and
     * labelled with the palette on-container color.
     */
    @NonNull
    public static MaterialButton pillButton(@NonNull Context context, @NonNull CharSequence text,
                                            @DrawableRes int iconRes) {
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(context);
        MaterialButton button = new MaterialButton(context);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextSize(15f);
        button.setMinHeight(StudioThemeEngine.dpToPx(context, 64));
        button.setMinimumHeight(StudioThemeEngine.dpToPx(context, 64));
        button.setCornerRadius(StudioThemeEngine.dpToPx(context, CORNER_DP));
        button.setBackgroundTintList(ColorStateList.valueOf(palette.container));
        button.setTextColor(palette.onContainer);
        button.setRippleColor(ColorStateList.valueOf((palette.onContainer & 0x00FFFFFF) | 0x33000000));
        if (iconRes != 0) {
            button.setIconResource(iconRes);
            button.setIconTint(ColorStateList.valueOf(palette.onContainer));
            button.setIconPadding(StudioThemeEngine.dpToPx(context, 8));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        int margin = StudioThemeEngine.dpToPx(context, 6);
        lp.setMargins(0, margin, 0, margin);
        button.setLayoutParams(lp);
        return button;
    }

    /** A flat 32dp-rounded #1B1E23 drawable, for cards / sheets built in code. */
    @NonNull
    public static GradientDrawable roundedSurface(@NonNull Context context, int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(StudioThemeEngine.dpToPx(context, CORNER_DP));
        drawable.setColor(color);
        drawable.setStroke(0, Color.TRANSPARENT);
        return drawable;
    }
}
