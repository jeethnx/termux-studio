package com.termux.app.custom;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.view.TerminalView;

/**
 * Global Accent Color Engine for Termux Studio.
 * Guarantees zero leftover hardcoded teal elements across toolbar, drawer, session pills,
 * extra keys, and terminal cursor/selection.
 */
public final class StudioThemeEngine {

    public static final String PALETTE_TEAL = "teal";
    public static final String PALETTE_BURNT_RED = "burnt_red";
    public static final String PALETTE_ROYAL_BLUE = "royal_blue";
    public static final String PALETTE_MUSTARD_YELLOW = "mustard_yellow";
    public static final String PALETTE_DUSTY_PINK = "dusty_pink";
    public static final String PALETTE_SAGE_GREEN = "sage_green";
    public static final String PALETTE_LAVENDER = "lavender";

    public static final class Palette {
        public final String name;
        public final int primary;
        public final int primaryLight;
        public final int container;
        public final int onContainer;
        public final int styleResId;

        public Palette(String name, int primary, int primaryLight, int container, int onContainer, int styleResId) {
            this.name = name;
            this.primary = primary;
            this.primaryLight = primaryLight;
            this.container = container;
            this.onContainer = onContainer;
            this.styleResId = styleResId;
        }
    }

    private static final Palette TEAL = new Palette(
        PALETTE_TEAL, 0xFF26A69A, 0xFF80CBC4, 0xFF004D40, 0xFFA7FFEB, R.style.ThemeOverlay_Termux_Accent_Teal);
    private static final Palette BURNT_RED = new Palette(
        PALETTE_BURNT_RED, 0xFFE5533D, 0xFFFF8A75, 0xFF5C1910, 0xFFFFDAD4, R.style.ThemeOverlay_Termux_Accent_BurntRed);
    private static final Palette ROYAL_BLUE = new Palette(
        PALETTE_ROYAL_BLUE, 0xFF3D7EFF, 0xFF8AB4FF, 0xFF0D2B6B, 0xFFD6E3FF, R.style.ThemeOverlay_Termux_Accent_RoyalBlue);
    private static final Palette MUSTARD_YELLOW = new Palette(
        PALETTE_MUSTARD_YELLOW, 0xFFE0B020, 0xFFFFD54F, 0xFF4D3B00, 0xFFFFECB3, R.style.ThemeOverlay_Termux_Accent_MustardYellow);
    private static final Palette DUSTY_PINK = new Palette(
        PALETTE_DUSTY_PINK, 0xFFE091A3, 0xFFF4B8C6, 0xFF592633, 0xFFFFD9E1, R.style.ThemeOverlay_Termux_Accent_DustyPink);
    private static final Palette SAGE_GREEN = new Palette(
        PALETTE_SAGE_GREEN, 0xFF66BB6A, 0xFFA5D6A7, 0xFF1B4D20, 0xFFC8E6C9, R.style.ThemeOverlay_Termux_Accent_SageGreen);
    private static final Palette LAVENDER = new Palette(
        PALETTE_LAVENDER, 0xFF9D84E8, 0xFFC5B4F5, 0xFF31225E, 0xFFEADDFF, R.style.ThemeOverlay_Termux_Accent_Lavender);

    private StudioThemeEngine() {}

    @NonNull
    public static Palette getActivePalette(@NonNull Context context) {
        String name = StudioPrefsManager.getAccentPalette(context);
        return getPaletteById(name);
    }

    @NonNull
    public static Palette getPaletteById(@Nullable String name) {
        if (name == null) return TEAL;
        switch (name.toLowerCase(java.util.Locale.ROOT)) {
            case PALETTE_BURNT_RED:
                return BURNT_RED;
            case PALETTE_ROYAL_BLUE:
                return ROYAL_BLUE;
            case PALETTE_MUSTARD_YELLOW:
                return MUSTARD_YELLOW;
            case PALETTE_DUSTY_PINK:
                return DUSTY_PINK;
            case PALETTE_SAGE_GREEN:
                return SAGE_GREEN;
            case PALETTE_LAVENDER:
            case "lilac_lavender":
                return LAVENDER;
            case PALETTE_TEAL:
            default:
                return TEAL;
        }
    }

    @NonNull
    public static String getPaletteDisplayName(@Nullable String name) {
        if (name == null) return "Turtle Shell";
        switch (name.toLowerCase(java.util.Locale.ROOT)) {
            case PALETTE_BURNT_RED:
                return "Burnt Red";
            case PALETTE_ROYAL_BLUE:
                return "Royal Blue";
            case PALETTE_MUSTARD_YELLOW:
                return "Mustard Yellow";
            case PALETTE_DUSTY_PINK:
                return "Dusty Pink";
            case PALETTE_SAGE_GREEN:
                return "Sage Green";
            case PALETTE_LAVENDER:
            case "lilac_lavender":
                return "Lilac Lavender";
            case PALETTE_TEAL:
            default:
                return "Turtle Shell";
        }
    }

    public static final int CHARCOAL_BG = 0xFF121417;

    public static void applyThemeOverlay(@NonNull Activity activity) {
        Palette palette = getActivePalette(activity);
        activity.setTheme(palette.styleResId);
        com.termux.terminal.TerminalColors.COLOR_SCHEME.mDefaultColors[com.termux.terminal.TextStyle.COLOR_INDEX_CURSOR] = palette.primary;
        com.termux.terminal.TerminalColors.COLOR_SCHEME.mDefaultColors[254] = palette.primary;
        StudioBootstrapProvisioner.saveThemeAccentEnv(activity);
        applySystemBars(activity, CHARCOAL_BG);
    }

    /**
     * Paints the system status bar (signal, battery, time) and navigation bar to match the screen
     * background seamlessly, extending behind display cutouts so Android never renders a black band.
     */
    public static void applySystemBars(@NonNull Activity activity, int bgColor) {
        try {
            android.view.Window window = activity.getWindow();
            if (window == null) return;
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            window.setStatusBarColor(bgColor);
            window.setNavigationBarColor(bgColor);
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(bgColor));
            View decor = window.getDecorView();
            if (decor != null) {
                decor.setBackgroundColor(bgColor);
                boolean isLightBg = androidx.core.graphics.ColorUtils.calculateLuminance(bgColor) > 0.5;
                androidx.core.view.WindowInsetsControllerCompat controller =
                    androidx.core.view.WindowCompat.getInsetsController(window, decor);
                if (controller != null) {
                    controller.setAppearanceLightStatusBars(isLightBg);
                    controller.setAppearanceLightNavigationBars(isLightBg);
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                android.view.WindowManager.LayoutParams lp = window.getAttributes();
                if (lp.layoutInDisplayCutoutMode == android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                    || lp.layoutInDisplayCutoutMode == android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER) {
                    lp.layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    window.setAttributes(lp);
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void tintDynamicViews(@NonNull Activity activity) {
        Palette palette = getActivePalette(activity);

        // Info & Settings Buttons in drawer
        ImageButton quickCommandsInfoBtn = activity.findViewById(R.id.drawer_quick_commands_info_button);
        if (quickCommandsInfoBtn != null) {
            quickCommandsInfoBtn.setImageTintList(ColorStateList.valueOf(palette.primary));
        }
        ImageButton settingsBtn = activity.findViewById(R.id.settings_button);
        if (settingsBtn != null) {
            settingsBtn.setImageTintList(ColorStateList.valueOf(palette.primary));
        }

        // Split pill container in side drawer
        View splitPillContainer = activity.findViewById(R.id.drawer_split_pill_container);
        if (splitPillContainer != null) {
            GradientDrawable drawable = new GradientDrawable();
            drawable.setShape(GradientDrawable.RECTANGLE);
            drawable.setCornerRadius(dpToPx(activity, 33));
            drawable.setColor(palette.container);
            splitPillContainer.setBackground(drawable);
        }

        // Split pill icons & text
        ImageView kbIcon = activity.findViewById(R.id.iv_drawer_keyboard);
        TextView kbText = activity.findViewById(R.id.tv_drawer_keyboard);
        if (kbIcon != null) kbIcon.setImageTintList(ColorStateList.valueOf(palette.onContainer));
        if (kbText != null) kbText.setTextColor(palette.onContainer);

        ImageView addIcon = activity.findViewById(R.id.iv_drawer_new_session);
        TextView addText = activity.findViewById(R.id.tv_drawer_new_session);
        if (addIcon != null) addIcon.setImageTintList(ColorStateList.valueOf(palette.onContainer));
        if (addText != null) addText.setTextColor(palette.onContainer);

        View divider = activity.findViewById(R.id.drawer_split_pill_divider);
        if (divider != null) {
            divider.setBackgroundColor(palette.onContainer);
            divider.setAlpha(0.25f);
        }
    }

    public static void tintExtraKeysView(@NonNull Context context, @Nullable ExtraKeysView extraKeysView) {
        if (extraKeysView == null) return;
        Palette palette = getActivePalette(context);
        extraKeysView.setButtonActiveTextColor(palette.primary);
        extraKeysView.setButtonSpecialActiveBackgroundColor(palette.container);
    }

    public static int dpToPx(@NonNull Context context, float dp) {
        return Math.round(dp * context.getResources().getDisplayMetrics().density);
    }

    public static void syncTerminalThemeColors(@NonNull Context context, @Nullable java.util.List<com.termux.shared.termux.shell.command.runner.terminal.TermuxSession> termuxSessions, @Nullable TerminalView terminalView) {
        Palette palette = getActivePalette(context);
        int primary = palette.primary;

        com.termux.terminal.TerminalColors.COLOR_SCHEME.mDefaultColors[com.termux.terminal.TextStyle.COLOR_INDEX_CURSOR] = primary;
        com.termux.terminal.TerminalColors.COLOR_SCHEME.mDefaultColors[254] = primary;

        if (termuxSessions != null) {
            for (com.termux.shared.termux.shell.command.runner.terminal.TermuxSession ts : termuxSessions) {
                if (ts != null && ts.getTerminalSession() != null) {
                    com.termux.terminal.TerminalEmulator emulator = ts.getTerminalSession().getEmulator();
                    if (emulator != null && emulator.mColors != null) {
                        emulator.mColors.mCurrentColors[com.termux.terminal.TextStyle.COLOR_INDEX_CURSOR] = primary;
                        emulator.mColors.mCurrentColors[254] = primary;
                    }
                }
            }
        }

        if (terminalView != null) {
            if (terminalView.mEmulator != null && terminalView.mEmulator.mColors != null) {
                terminalView.mEmulator.mColors.mCurrentColors[com.termux.terminal.TextStyle.COLOR_INDEX_CURSOR] = primary;
                terminalView.mEmulator.mColors.mCurrentColors[254] = primary;
            }
            terminalView.invalidate();
        }

        updateColorsPropertiesFile(primary);
    }

    private static void updateColorsPropertiesFile(int primaryColor) {
        try {
            java.io.File file = com.termux.shared.termux.TermuxConstants.TERMUX_COLOR_PROPERTIES_FILE;
            java.io.File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            java.util.Properties props = new java.util.Properties();
            if (file.exists()) {
                try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                    props.load(in);
                } catch (Throwable ignored) {}
            }
            String hexColor = String.format(java.util.Locale.ROOT, "#%06X", primaryColor & 0xFFFFFF);
            props.setProperty("cursor", hexColor);
            props.setProperty("color254", hexColor);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
                props.store(out, "Termux Studio Cursor & Prompt Color Sync");
            }
        } catch (Throwable t) {
            com.termux.shared.logger.Logger.logWarn("StudioThemeEngine", "Failed to sync cursor color to colors.properties: " + t.getMessage());
        }
    }
}
