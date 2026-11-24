package com.termux.app.custom;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public final class StudioDialogHelper {

    private StudioDialogHelper() {}

    @NonNull
    public static MaterialAlertDialogBuilder newThemedBuilder(@NonNull Context context) {
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(context);
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(context);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#161B22"));
        bg.setCornerRadius(StudioThemeEngine.dpToPx(context, 24));
        bg.setStroke(StudioThemeEngine.dpToPx(context, 1.5f), palette.primary);

        builder.setBackground(bg);
        return builder;
    }

    @NonNull
    public static AlertDialog showThemedDialog(@NonNull Context context, @NonNull MaterialAlertDialogBuilder builder) {
        AlertDialog dialog = builder.create();
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(context);

        if (dialog.getWindow() != null) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#161B22"));
            bg.setCornerRadius(StudioThemeEngine.dpToPx(context, 24));
            bg.setStroke(StudioThemeEngine.dpToPx(context, 1.5f), palette.primary);
            dialog.getWindow().setBackgroundDrawable(bg);
        }

        if (context instanceof android.app.Activity) {
            android.app.Activity act = (android.app.Activity) context;
            android.view.View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
            if (decor != null) {
                android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.hideSoftInputFromWindow(decor.getWindowToken(), 0);
                }
            }
        }

        dialog.show();

        TextView titleView = dialog.findViewById(android.R.id.title);
        if (titleView != null) {
            titleView.setTextColor(Color.parseColor("#F0F6FC"));
            StudioFontHelper.applyGlobalFont(context, titleView);
        }

        TextView messageView = dialog.findViewById(android.R.id.message);
        if (messageView != null) {
            messageView.setTextColor(Color.parseColor("#C9D1D9"));
            StudioFontHelper.applyGlobalFont(context, messageView);
        }

        if (dialog.getButton(AlertDialog.BUTTON_POSITIVE) != null) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(palette.primary);
            StudioFontHelper.applyGlobalFont(context, dialog.getButton(AlertDialog.BUTTON_POSITIVE));
        }
        if (dialog.getButton(AlertDialog.BUTTON_NEGATIVE) != null) {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(palette.primaryLight);
            StudioFontHelper.applyGlobalFont(context, dialog.getButton(AlertDialog.BUTTON_NEGATIVE));
        }
        if (dialog.getButton(AlertDialog.BUTTON_NEUTRAL) != null) {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(palette.primary);
            StudioFontHelper.applyGlobalFont(context, dialog.getButton(AlertDialog.BUTTON_NEUTRAL));
        }

        return dialog;
    }

    @NonNull
    public static AlertDialog showThemedDialog(@NonNull MaterialAlertDialogBuilder builder) {
        return showThemedDialog(builder.getContext(), builder);
    }

    @NonNull
    public static AlertDialog showThemedProgressDialog(@NonNull android.app.Activity activity, @NonNull String message) {
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        android.widget.LinearLayout root = new android.widget.LinearLayout(activity);
        root.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        int pad = StudioThemeEngine.dpToPx(activity, 24);
        root.setPadding(pad, pad, pad, pad);
        root.setGravity(android.view.Gravity.CENTER_VERTICAL);

        android.widget.ProgressBar pb = new android.widget.ProgressBar(activity);
        pb.setIndeterminate(true);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            pb.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(palette.primary));
        }
        root.addView(pb, new android.widget.LinearLayout.LayoutParams(StudioThemeEngine.dpToPx(activity, 40), StudioThemeEngine.dpToPx(activity, 40)));

        TextView tv = new TextView(activity);
        tv.setText(message);
        tv.setTextColor(Color.parseColor("#F0F6FC"));
        tv.setTextSize(15);
        tv.setPadding(StudioThemeEngine.dpToPx(activity, 20), 0, 0, 0);
        StudioFontHelper.applyGlobalFont(activity, tv);
        root.addView(tv, new android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(activity);
        builder.setView(root);
        builder.setCancelable(false);
        return showThemedDialog(activity, builder);
    }
}
