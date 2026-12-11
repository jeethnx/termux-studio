package com.termux.app.custom;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Typeface;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.RecyclerView;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceGroup;
import androidx.preference.PreferenceScreen;

import com.termux.shared.termux.TermuxConstants;
import com.termux.view.TerminalView;

import java.io.File;

/**
 * Applies the {@link StudioPrefsManager#KEY_STUDIO_UI_FONT} typeface to already-inflated views,
 * lazily-bound {@link RecyclerView} rows, dialogs and the {@link TerminalView} canvas renderer.
 * <p>
 * Every {@link TextView} subclass is covered ({@code Button}, {@code MaterialButton}, {@code Chip},
 * {@code EditText}, {@code MaterialTextView}, ...). Existing bold / italic styles are preserved.
 */
public final class StudioFontHelper {

    private StudioFontHelper() {}

    /** Resolve the active UI typeface from {@code studio_ui_font}. */
    @NonNull
    public static Typeface resolveTypeface(@NonNull Context context) {
        return StudioPrefsManager.getUiTypeface(context);
    }

    /** Recursively apply the active UI typeface to every text view inside {@code rootView}. */
    public static void applyGlobalFont(@NonNull Context context, @Nullable View rootView) {
        if (rootView == null) return;
        applyTypeface(rootView, resolveTypeface(context));
    }

    /** Recursively apply {@code base} to every text view inside {@code view}, preserving styles. */
    public static void applyTypeface(@Nullable View view, @NonNull Typeface base) {
        if (view == null) return;
        if (view instanceof TextView) {
            TextView textView = (TextView) view;
            Typeface current = textView.getTypeface();
            int style = current != null ? current.getStyle() : Typeface.NORMAL;
            boolean isBoldFont = StudioPrefsManager.FONT_GEOMETRIC.equals(StudioPrefsManager.getUiFont(view.getContext()));
            int targetStyle;
            if (isBoldFont) {
                targetStyle = (style == Typeface.ITALIC || style == Typeface.BOLD_ITALIC)
                    ? Typeface.BOLD_ITALIC
                    : Typeface.BOLD;
            } else if (style == Typeface.BOLD || style == Typeface.ITALIC || style == Typeface.BOLD_ITALIC) {
                targetStyle = style;
            } else {
                targetStyle = Typeface.NORMAL;
            }
            Typeface target = Typeface.create(base, targetStyle);
            if (current != target) textView.setTypeface(target);
            if (isBoldFont) {
                textView.getPaint().setFakeBoldText(true);
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                applyTypeface(group.getChildAt(i), base);
            }
        }
    }

    /** Apply the font to a dialog that has already been shown (its views exist after show()). */
    public static void applyToDialog(@NonNull Context context, @Nullable Dialog dialog) {
        if (dialog == null) return;
        Window window = dialog.getWindow();
        if (window != null) applyGlobalFont(context, window.getDecorView());
    }

    /**
     * Apply the font to every row of a {@link RecyclerView} as soon as it is attached, so lazily
     * bound items (e.g. PreferenceFragmentCompat titles and summaries) always use the chosen font.
     */
    public static void attachToRecyclerView(@NonNull Context context, @Nullable RecyclerView recyclerView) {
        if (recyclerView == null) return;
        final Context appContext = context.getApplicationContext();
        recyclerView.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                applyGlobalFont(appContext, view);
            }

            @Override
            public void onChildViewDetachedFromWindow(@NonNull View view) {}
        });
        // Rows that are already attached.
        applyGlobalFont(appContext, recyclerView);
    }

    /**
     * Full styling for a preference screen: applies the studio font to every bound row and tints every
     * {@link PreferenceCategory} title ({@code android.R.id.title}) with the active palette primary, so
     * the category headers can never fall back to a static accent.
     */
    public static void attachPreferenceStyling(@NonNull Context context, @NonNull PreferenceFragmentCompat fragment) {
        final RecyclerView recyclerView = fragment.getListView();
        if (recyclerView == null) return;
        final Context appContext = context.getApplicationContext();
        final PreferenceFragmentCompat owner = fragment;

        recyclerView.addOnChildAttachStateChangeListener(new RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(@NonNull View view) {
                stylePreferenceRow(appContext, owner, view);
            }

            @Override
            public void onChildViewDetachedFromWindow(@NonNull View view) {}
        });

        for (int i = 0; i < recyclerView.getChildCount(); i++) {
            stylePreferenceRow(appContext, owner, recyclerView.getChildAt(i));
        }
    }

    private static void stylePreferenceRow(@NonNull Context context, @NonNull PreferenceFragmentCompat fragment, @NonNull View row) {
        applyGlobalFont(context, row);

        TextView title = row.findViewById(android.R.id.title);
        if (title == null || title.getText() == null) return;
        PreferenceScreen screen = fragment.getPreferenceScreen();
        if (screen == null) return;
        if (isCategoryTitle(screen, title.getText().toString())) {
            title.setTextColor(StudioThemeEngine.getActivePalette(context).primary);
        }
    }

    private static boolean isCategoryTitle(@NonNull PreferenceGroup group, @NonNull String text) {
        for (int i = 0; i < group.getPreferenceCount(); i++) {
            Preference child = group.getPreference(i);
            if (child instanceof PreferenceCategory) {
                CharSequence categoryTitle = child.getTitle();
                if (categoryTitle != null && text.contentEquals(categoryTitle)) return true;
            }
            if (child instanceof PreferenceGroup && isCategoryTitle((PreferenceGroup) child, text)) return true;
        }
        return false;
    }

    /**
     * Resolve the typeface used by the terminal canvas. The {@code monospace} choice honours a custom
     * {@code ~/.termux/font.ttf} if present; every other choice renders the terminal in the UI font.
     */
    @NonNull
    public static Typeface resolveTerminalTypeface(@NonNull Context context) {
        if (StudioPrefsManager.FONT_MONOSPACE.equals(StudioPrefsManager.getUiFont(context))) {
            try {
                File fontFile = TermuxConstants.TERMUX_FONT_FILE;
                if (fontFile.exists() && fontFile.length() > 0) return Typeface.createFromFile(fontFile);
            } catch (Throwable ignored) {}
            return Typeface.MONOSPACE;
        }
        return resolveTypeface(context);
    }

    /** Apply the terminal typeface to the {@link TerminalView} that renders every open session. */
    public static void applyTerminalFont(@NonNull Context context, @Nullable TerminalView terminalView) {
        if (terminalView == null) return;
        terminalView.setTypeface(resolveTerminalTypeface(context));
    }
}
