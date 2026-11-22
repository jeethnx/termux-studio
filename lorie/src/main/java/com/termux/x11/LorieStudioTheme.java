package com.termux.x11;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.widget.ImageViewCompat;

/**
 * Adapts the embedded Native X11 ("Not connected" screen &amp; X11 Preferences) to Termux Studio's
 * Charcoal Material 3 surface tokens and the user's chosen accent palette &amp; font from
 * {@code termux_studio_v3_prefs}.
 */
public final class LorieStudioTheme {

    private static final String STUDIO_PREFS_NAME = "termux_studio_v3_prefs";
    private static final String KEY_ACCENT_PALETTE = "studio_accent_palette";
    private static final String KEY_UI_FONT = "studio_ui_font";

    public static final int CHARCOAL_BG = 0xFF121417;
    public static final int CHARCOAL_SURFACE = 0xFF1B1E23;
    public static final int CHARCOAL_SURFACE_HIGH = 0xFF252A30;
    public static final int CHARCOAL_OUTLINE = 0xFF2C323B;
    public static final int TEXT_PRIMARY = 0xFFECEFF1;
    public static final int TEXT_SECONDARY = 0xFF9AA4B2;

    public static final class Palette {
        public final int primary;
        public final int container;
        public final int onContainer;
        public final int overlayStyleRes;

        Palette(int primary, int container, int onContainer, int overlayStyleRes) {
            this.primary = primary;
            this.container = container;
            this.onContainer = onContainer;
            this.overlayStyleRes = overlayStyleRes;
        }
    }

    private static final Palette TEAL = new Palette(
            0xFF26A69A, 0xFF004D40, 0xFFA7FFEB, R.style.ThemeOverlay_Lorie_Accent_Teal);
    private static final Palette BURNT_RED = new Palette(
            0xFFE5533D, 0xFF5C1910, 0xFFFFDAD4, R.style.ThemeOverlay_Lorie_Accent_BurntRed);
    private static final Palette ROYAL_BLUE = new Palette(
            0xFF3D7EFF, 0xFF0D2B6B, 0xFFD6E3FF, R.style.ThemeOverlay_Lorie_Accent_RoyalBlue);
    private static final Palette MUSTARD_YELLOW = new Palette(
            0xFFE0B020, 0xFF4D3B00, 0xFFFFECB3, R.style.ThemeOverlay_Lorie_Accent_MustardYellow);
    private static final Palette DUSTY_PINK = new Palette(
            0xFFE091A3, 0xFF592633, 0xFFFFD9E1, R.style.ThemeOverlay_Lorie_Accent_DustyPink);
    private static final Palette SAGE_GREEN = new Palette(
            0xFF66BB6A, 0xFF1B4D20, 0xFFC8E6C9, R.style.ThemeOverlay_Lorie_Accent_SageGreen);
    private static final Palette LAVENDER = new Palette(
            0xFF9D84E8, 0xFF31225E, 0xFFEADDFF, R.style.ThemeOverlay_Lorie_Accent_Lavender);

    private LorieStudioTheme() {}

    @NonNull
    public static Palette getActivePalette(@NonNull Context context) {
        String name = "teal";
        try {
            SharedPreferences sp = context.getApplicationContext()
                    .getSharedPreferences(STUDIO_PREFS_NAME, Context.MODE_PRIVATE);
            Object val = sp.getAll().get(KEY_ACCENT_PALETTE);
            if (val != null) name = String.valueOf(val).trim().toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable ignored) {}

        switch (name) {
            case "burnt_red":
                return BURNT_RED;
            case "royal_blue":
                return ROYAL_BLUE;
            case "mustard_yellow":
                return MUSTARD_YELLOW;
            case "dusty_pink":
                return DUSTY_PINK;
            case "sage_green":
                return SAGE_GREEN;
            case "lavender":
                return LAVENDER;
            case "teal":
            default:
                return TEAL;
        }
    }

    @NonNull
    public static Typeface getTypeface(@NonNull Context context, int style) {
        String font = "rounded";
        try {
            SharedPreferences sp = context.getApplicationContext()
                    .getSharedPreferences(STUDIO_PREFS_NAME, Context.MODE_PRIVATE);
            Object val = sp.getAll().get(KEY_UI_FONT);
            if (val != null) font = String.valueOf(val).trim().toLowerCase(java.util.Locale.ROOT);
        } catch (Throwable ignored) {}

        switch (font) {
            case "geometric":
                return Typeface.create("sans-serif", style);
            case "monospace":
                return Typeface.create(Typeface.MONOSPACE, style);
            case "system":
                return Typeface.create(Typeface.DEFAULT, style);
            case "rounded":
            default:
                return Typeface.create("sans-serif-rounded", style);
        }
    }

    private static int dp(@NonNull Context context, float dp) {
        return Math.round(dp * context.getResources().getDisplayMetrics().density);
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    /**
     * Paints the status bar (signal, battery, time) and navigation bar to match Charcoal #121417
     * seamlessly, including behind display cutouts so Android never renders a black band on top.
     */
    public static void applySystemBars(@NonNull Activity activity, boolean allowShortEdgesCutout) {
        Window window = activity.getWindow();
        if (window == null) return;
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setBackgroundDrawable(new ColorDrawable(CHARCOAL_BG));
        window.setStatusBarColor(CHARCOAL_BG);
        window.setNavigationBarColor(CHARCOAL_BG);

        View decor = window.getDecorView();
        decor.setBackgroundColor(CHARCOAL_BG);
        androidx.core.view.WindowInsetsControllerCompat controller =
                androidx.core.view.WindowCompat.getInsetsController(window, decor);
        if (controller != null) {
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
        }

        if (allowShortEdgesCutout && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.view.WindowManager.LayoutParams lp = window.getAttributes();
            if (lp.layoutInDisplayCutoutMode == android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                    || lp.layoutInDisplayCutoutMode == android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER) {
                lp.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                window.setAttributes(lp);
            }
        }
    }

    /** Applies Charcoal Material 3 + active accent palette to {@link MainActivity}'s stub UI. */
    public static void applyToMainActivity(@NonNull Activity activity) {
        Palette palette = getActivePalette(activity);
        applySystemBars(activity, true);

        View stub = activity.findViewById(R.id.stub);
        if (stub != null) {
            stub.setBackgroundColor(CHARCOAL_BG);
        }

        View card = activity.findViewById(R.id.x11_stub_card);
        if (card != null) {
            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setShape(GradientDrawable.RECTANGLE);
            cardBg.setCornerRadius(dp(activity, 28));
            cardBg.setColor(CHARCOAL_SURFACE);
            cardBg.setStroke(dp(activity, 1), CHARCOAL_OUTLINE);
            card.setBackground(cardBg);
        }

        View badge = activity.findViewById(R.id.x11_icon_badge);
        if (badge != null) {
            GradientDrawable badgeBg = new GradientDrawable();
            badgeBg.setShape(GradientDrawable.OVAL);
            badgeBg.setColor(palette.container);
            badgeBg.setStroke(dp(activity, 1), withAlpha(palette.primary, 0x66));
            badge.setBackground(badgeBg);
        }

        ImageView x11Image = activity.findViewById(R.id.x11_image);
        if (x11Image != null) {
            ImageViewCompat.setImageTintList(x11Image, ColorStateList.valueOf(palette.onContainer));
        }

        TextView title = activity.findViewById(R.id.textView);
        if (title != null) {
            title.setTextColor(TEXT_PRIMARY);
            title.setTypeface(getTypeface(activity, Typeface.BOLD));
        }

        TextView subtitle = activity.findViewById(R.id.x11_stub_subtitle);
        if (subtitle != null) {
            subtitle.setTextColor(TEXT_SECONDARY);
            subtitle.setTypeface(getTypeface(activity, Typeface.NORMAL));
        }

        stylePillButton(activity, activity.findViewById(R.id.preferences_button),
                palette.container, palette.onContainer, withAlpha(palette.primary, 0x55), palette.primary);
        stylePillButton(activity, activity.findViewById(R.id.displays_button),
                CHARCOAL_SURFACE_HIGH, TEXT_PRIMARY, CHARCOAL_OUTLINE, palette.primary);
        stylePillButton(activity, activity.findViewById(R.id.help_button),
                CHARCOAL_SURFACE_HIGH, TEXT_PRIMARY, CHARCOAL_OUTLINE, palette.primary);
        stylePillButton(activity, activity.findViewById(R.id.exit_button),
                CHARCOAL_SURFACE_HIGH, TEXT_PRIMARY, CHARCOAL_OUTLINE, palette.primary);

        TextView noSignal = activity.findViewById(R.id.no_server_signal);
        if (noSignal != null) {
            noSignal.setTextColor(TEXT_PRIMARY);
            noSignal.setTypeface(getTypeface(activity, Typeface.BOLD));
        }

        View toolbarPager = activity.findViewById(R.id.terminal_toolbar_view_pager);
        if (toolbarPager != null) {
            toolbarPager.setBackgroundColor(CHARCOAL_SURFACE);
        }
    }

    private static void stylePillButton(@NonNull Context context, View view,
                                        int fillColor, int iconTint, int strokeColor, int rippleBase) {
        if (!(view instanceof ImageButton)) return;
        ImageButton btn = (ImageButton) view;
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.RECTANGLE);
        shape.setCornerRadius(dp(context, 18));
        shape.setColor(fillColor);
        shape.setStroke(dp(context, 1), strokeColor);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            RippleDrawable ripple = new RippleDrawable(
                    ColorStateList.valueOf(withAlpha(rippleBase, 0x44)), shape, null);
            btn.setBackground(ripple);
        } else {
            btn.setBackground(shape);
        }
        ImageViewCompat.setImageTintList(btn, ColorStateList.valueOf(iconTint));
    }

    /** Applies the active Studio accent theme overlay to {@link LoriePreferences} before {@code super.onCreate()}. */
    public static void applyPreferencesThemeOverlay(@NonNull Activity activity) {
        Palette palette = getActivePalette(activity);
        activity.getTheme().applyStyle(palette.overlayStyleRes, true);
    }

    /** Applies Charcoal Material 3 chrome to {@link LoriePreferences} after {@code super.onCreate()}. */
    public static void applyToPreferences(@NonNull AppCompatActivity activity) {
        applySystemBars(activity, true);
        ActionBar actionBar = activity.getSupportActionBar();
        if (actionBar != null) {
            actionBar.setBackgroundDrawable(new ColorDrawable(CHARCOAL_BG));
            actionBar.setElevation(0f);
        }
    }
}
