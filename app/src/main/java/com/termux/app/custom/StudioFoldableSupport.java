package com.termux.app.custom;

import android.content.Context;
import android.content.res.Configuration;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Adaptive layout &amp; continuity helpers for foldables and large-screen devices
 * (including Google Pixel 11 Pro Fold / Pixel Fold inner unfolded display &amp; cover display).
 */
public final class StudioFoldableSupport {

    /** Width breakpoint (dp) distinguishing an unfolded foldable / tablet from a phone cover screen. */
    public static final int EXPANDED_WIDTH_DP = 600;

    private StudioFoldableSupport() {}

    public static boolean isExpandedDisplay(@Nullable Configuration config) {
        return config != null && config.screenWidthDp >= EXPANDED_WIDTH_DP;
    }

    public static boolean isExpandedDisplay(@NonNull Context context) {
        return isExpandedDisplay(context.getResources().getConfiguration());
    }

    /**
     * Computes the target width (px) of the split AI sidebar:
     * <ul>
     *   <li>Folded / standard phone: 48% of width, clamped [248dp, 340dp]</li>
     *   <li>Unfolded Pixel Fold / tablet (&gt;= 600dp): 40% of width, clamped [320dp, 460dp]</li>
     * </ul>
     */
    public static int computeSidebarTargetWidthPx(int containerWidthPx, float density, boolean expanded) {
        float safeDensity = density > 0.5f ? density : 1.0f;
        int safeContainer = Math.max(1, containerWidthPx);
        if (expanded) {
            int proportional = Math.round(safeContainer * 0.40f);
            int minW = Math.round(320f * safeDensity);
            int maxW = Math.max(minW, Math.min(Math.round(460f * safeDensity), Math.round(safeContainer * 0.55f)));
            return Math.max(minW, Math.min(maxW, proportional));
        } else {
            int proportional = Math.round(safeContainer * 0.48f);
            int minW = Math.round(248f * safeDensity);
            int maxW = Math.max(minW, Math.min(Math.round(340f * safeDensity), Math.round(safeContainer * 0.68f)));
            return Math.max(minW, Math.min(maxW, proportional));
        }
    }

    /** Computes adaptive navigation drawer width (280dp on phones, 320dp on unfolded foldables). */
    public static int computeDrawerWidthPx(int screenWidthDp, float density) {
        float safeDensity = density > 0.5f ? density : 1.0f;
        int widthDp = screenWidthDp >= EXPANDED_WIDTH_DP ? 320 : 280;
        return Math.round(widthDp * safeDensity);
    }

    /** Computes adaptive Welcome HUD horizontal padding (18dp folded, 24dp unfolded). */
    public static int computeHudHorizontalPaddingPx(int screenWidthDp, float density) {
        float safeDensity = density > 0.5f ? density : 1.0f;
        int padDp = screenWidthDp >= EXPANDED_WIDTH_DP ? 24 : 18;
        return Math.round(padDp * safeDensity);
    }

    /**
     * Computes maximum dialog width on unfolded foldables / tablets so modals stay centered and
     * comfortable to read rather than stretching edge-to-edge across an 8-inch inner screen.
     * Returns {@code -1} on compact screens (use default dialog width).
     */
    public static int computeDialogMaxWidthPx(int screenWidthPx, int screenWidthDp, float density) {
        if (screenWidthDp < EXPANDED_WIDTH_DP || screenWidthPx <= 0) return -1;
        float safeDensity = density > 0.5f ? density : 1.0f;
        return Math.min(Math.round(screenWidthPx * 0.82f), Math.round(560f * safeDensity));
    }
}
