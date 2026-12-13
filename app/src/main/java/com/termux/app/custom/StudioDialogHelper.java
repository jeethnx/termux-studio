package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * Unified Material 3 curved-corner dialog helper (28dp surface radius, transparent window decor
 * so square window corners never bleed through, and active palette button/list styling).
 */
public final class StudioDialogHelper {

    public static final int SURFACE_BG = 0xFF1B1E23;
    public static final int CORNER_RADIUS_DP = 28;

    private StudioDialogHelper() {}

    @NonNull
    public static GradientDrawable createDialogSurface(@NonNull Context context) {
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(context);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(SURFACE_BG);
        bg.setCornerRadius(StudioThemeEngine.dpToPx(context, CORNER_RADIUS_DP));
        bg.setStroke(StudioThemeEngine.dpToPx(context, 1f), (palette.primary & 0x00FFFFFF) | 0x48000000);
        return bg;
    }

    @NonNull
    public static MaterialAlertDialogBuilder newThemedBuilder(@NonNull Context context) {
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(context);
        builder.setBackground(createDialogSurface(context));
        int insetH = StudioThemeEngine.dpToPx(context, 18);
        int insetV = StudioThemeEngine.dpToPx(context, 20);
        builder.setBackgroundInsetStart(insetH);
        builder.setBackgroundInsetEnd(insetH);
        builder.setBackgroundInsetTop(insetV);
        builder.setBackgroundInsetBottom(insetV);
        return builder;
    }

    @NonNull
    public static AlertDialog showThemedDialog(@NonNull Context context, @NonNull MaterialAlertDialogBuilder builder) {
        AlertDialog dialog = builder.create();
        prepareDialogWindowBeforeShow(context, dialog);
        dialog.show();
        styleCreatedDialog(context, dialog);
        return dialog;
    }

    @NonNull
    public static AlertDialog showThemedDialog(@NonNull MaterialAlertDialogBuilder builder) {
        return showThemedDialog(builder.getContext(), builder);
    }

    /**
     * Ensures any {@link AlertDialog} created via {@code builder.create(); dlg.show();} receives
     * curved Material 3 corners, transparent window background, list item colors, and M3 buttons.
     */
    public static void styleCreatedDialog(@NonNull Context context, @Nullable AlertDialog dialog) {
        if (dialog == null) return;
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(context);

        Window window = dialog.getWindow();
        if (window != null) {
            // Keep outer Window transparent with an inset rounded surface so corners are always crisp 28dp curves
            GradientDrawable surface = createDialogSurface(context);
            int insetH = StudioThemeEngine.dpToPx(context, 16);
            int insetV = StudioThemeEngine.dpToPx(context, 18);
            android.graphics.drawable.InsetDrawable insetBg =
                new android.graphics.drawable.InsetDrawable(surface, insetH, insetV, insetH, insetV);
            window.setBackgroundDrawable(insetBg);

            // Cap dialog width on unfolded foldables (e.g., Pixel 11 Pro Fold) / tablets so dialogs stay crisp & centered
            android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
            int screenWidthDp = context.getResources().getConfiguration().screenWidthDp;
            int maxW = StudioFoldableSupport.computeDialogMaxWidthPx(dm.widthPixels, screenWidthDp, dm.density);
            if (maxW > 0) {
                window.setLayout(maxW, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        }

        StudioFontHelper.applyToDialog(context, dialog);

        TextView titleView = dialog.findViewById(android.R.id.title);
        if (titleView != null) {
            titleView.setTextColor(0xFFF0F6FC);
            StudioFontHelper.applyGlobalFont(context, titleView);
        }
        TextView alertTitle = dialog.findViewById(androidx.appcompat.R.id.alertTitle);
        if (alertTitle != null) {
            alertTitle.setTextColor(0xFFF0F6FC);
            StudioFontHelper.applyGlobalFont(context, alertTitle);
        }

        TextView messageView = dialog.findViewById(android.R.id.message);
        if (messageView != null) {
            messageView.setTextColor(0xFFD0D7DE);
            messageView.setLineSpacing(StudioThemeEngine.dpToPx(context, 2), 1.06f);
            StudioFontHelper.applyGlobalFont(context, messageView);
        }

        ListView listView = dialog.getListView();
        if (listView != null) {
            listView.setDivider(new ColorDrawable(0x1EFFFFFF));
            listView.setDividerHeight(StudioThemeEngine.dpToPx(context, 1));
            listView.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener() {
                @Override
                public void onChildViewAdded(View parent, View child) {
                    styleListRow(context, child);
                }

                @Override
                public void onChildViewRemoved(View parent, View child) {}
            });
            for (int i = 0; i < listView.getChildCount(); i++) {
                styleListRow(context, listView.getChildAt(i));
            }
        }

        styleDialogButton(context, dialog.getButton(AlertDialog.BUTTON_POSITIVE), palette.primary, true);
        styleDialogButton(context, dialog.getButton(AlertDialog.BUTTON_NEGATIVE), 0xFFB8C2CC, false);
        styleDialogButton(context, dialog.getButton(AlertDialog.BUTTON_NEUTRAL), palette.primaryLight, false);
    }

    private static void prepareDialogWindowBeforeShow(@NonNull Context context, @NonNull AlertDialog dialog) {
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        if (context instanceof Activity) {
            Activity act = (Activity) context;
            View decor = act.getWindow() != null ? act.getWindow().getDecorView() : null;
            if (decor != null) {
                InputMethodManager imm = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.hideSoftInputFromWindow(decor.getWindowToken(), 0);
                }
            }
        }
    }

    private static void styleListRow(@NonNull Context context, @Nullable View child) {
        if (child == null) return;
        if (child instanceof TextView) {
            ((TextView) child).setTextColor(0xFFECEFF1);
        } else {
            TextView tv1 = child.findViewById(android.R.id.text1);
            if (tv1 != null) tv1.setTextColor(0xFFECEFF1);
            TextView tv2 = child.findViewById(android.R.id.text2);
            if (tv2 != null) tv2.setTextColor(0xFF9BA3AF);
        }
        StudioFontHelper.applyGlobalFont(context, child);
    }

    private static void styleDialogButton(@NonNull Context context,
                                          @Nullable Button button,
                                          int textColor,
                                          boolean primaryFilled) {
        if (button == null) return;
        button.setAllCaps(false);
        StudioFontHelper.applyGlobalFont(context, button);
        if (primaryFilled) {
            GradientDrawable pill = new GradientDrawable();
            pill.setColor((textColor & 0x00FFFFFF) | 0x29000000);
            pill.setCornerRadius(StudioThemeEngine.dpToPx(context, 999));
            pill.setStroke(StudioThemeEngine.dpToPx(context, 1), (textColor & 0x00FFFFFF) | 0x66000000);
            button.setBackground(pill);
            int ph = StudioThemeEngine.dpToPx(context, 14);
            int pv = StudioThemeEngine.dpToPx(context, 6);
            button.setPadding(ph, pv, ph, pv);
            button.setMinHeight(0);
            button.setMinimumHeight(0);
        }
        button.setTextColor(textColor);
    }

    @NonNull
    public static AlertDialog showThemedProgressDialog(@NonNull Activity activity, @NonNull String message) {
        StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.HORIZONTAL);
        int pad = StudioThemeEngine.dpToPx(activity, 24);
        root.setPadding(pad, pad, pad, pad);
        root.setGravity(Gravity.CENTER_VERTICAL);

        ProgressBar pb = new ProgressBar(activity);
        pb.setIndeterminate(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pb.setIndeterminateTintList(ColorStateList.valueOf(palette.primary));
        }
        root.addView(pb, new LinearLayout.LayoutParams(
            StudioThemeEngine.dpToPx(activity, 38), StudioThemeEngine.dpToPx(activity, 38)));

        TextView tv = new TextView(activity);
        tv.setText(message);
        tv.setTextColor(0xFFF0F6FC);
        tv.setTextSize(15);
        tv.setPadding(StudioThemeEngine.dpToPx(activity, 20), 0, 0, 0);
        StudioFontHelper.applyGlobalFont(activity, tv);
        root.addView(tv, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        MaterialAlertDialogBuilder builder = newThemedBuilder(activity);
        builder.setView(root);
        builder.setCancelable(false);
        return showThemedDialog(activity, builder);
    }
}
