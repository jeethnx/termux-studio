package com.termux.app.custom;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.termux.R;

import java.util.List;

/**
 * Themed (32dp, palette tinted, studio font) manager for the {@link HardwareSecretVault}: add a secret,
 * view it masked (tap to reveal / hide) and delete it. Secrets are only decrypted on demand, and
 * never written anywhere in plain text.
 */
public final class SecretVaultDialog {

    private static final String MASK = "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022";

    private SecretVaultDialog() {}

    public static void show(@NonNull Activity activity) {
        if (!HardwareSecretVault.isSupported()) {
            Toast.makeText(activity, "The hardware secret vault requires Android 6.0 or newer", Toast.LENGTH_LONG).show();
            return;
        }

        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(activity);
        final int pad = StudioThemeEngine.dpToPx(activity, 24);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad / 2, pad, pad / 2);

        TextView hint = new TextView(activity);
        hint.setText("Secrets are encrypted with a hardware-backed key and injected as environment variables "
            + "into new sessions. They are never written to disk in plain text.");
        hint.setTextColor(ContextCompat.getColor(activity, R.color.text_secondary_charcoal));
        hint.setTextSize(13f);
        root.addView(hint);

        final LinearLayout listContainer = new LinearLayout(activity);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams listParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        listParams.topMargin = StudioThemeEngine.dpToPx(activity, 12);
        root.addView(listContainer, listParams);

        final EditText nameInput = createInput(activity, "NAME (e.g. API_KEY)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        final EditText valueInput = createInput(activity, "Secret value",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        root.addView(nameInput);
        root.addView(valueInput);

        MaterialButton saveButton = StudioDialogs.pillButton(activity, "Save secret", 0);
        root.addView(saveButton);

        final Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            listContainer.removeAllViews();
            List<String> names = StudioPrefsManager.getVaultEntryNames(activity);
            if (names.isEmpty()) {
                TextView empty = new TextView(activity);
                empty.setText("No secrets stored yet.");
                empty.setTextColor(ContextCompat.getColor(activity, R.color.text_secondary_charcoal));
                empty.setPadding(0, StudioThemeEngine.dpToPx(activity, 4), 0, StudioThemeEngine.dpToPx(activity, 4));
                listContainer.addView(empty);
            }
            for (String name : names) {
                listContainer.addView(createRow(activity, palette, name, rebuild[0]));
            }
            StudioFontHelper.applyGlobalFont(activity, listContainer);
        };
        rebuild[0].run();

        saveButton.setOnClickListener(v -> {
            String name = nameInput.getText().toString().trim();
            String value = valueInput.getText().toString();
            if (!HardwareSecretVault.isValidName(name)) {
                Toast.makeText(activity, "Invalid name: use letters, digits and _ (not a reserved variable)", Toast.LENGTH_LONG).show();
                return;
            }
            if (value.isEmpty()) {
                Toast.makeText(activity, "Enter a value", Toast.LENGTH_SHORT).show();
                return;
            }
            if (HardwareSecretVault.put(activity, name, value)) {
                nameInput.setText("");
                valueInput.setText("");
                Toast.makeText(activity, "Secret saved. It applies to new sessions.", Toast.LENGTH_SHORT).show();
                rebuild[0].run();
            } else {
                Toast.makeText(activity, "Failed to store the secret", Toast.LENGTH_LONG).show();
            }
        });

        ScrollView scrollView = new ScrollView(activity);
        scrollView.addView(root);

        StudioDialogs.show(activity, StudioDialogs.builder(activity)
            .setTitle("Secret vault")
            .setView(scrollView)
            .setPositiveButton("Close", null));
    }

    @NonNull
    private static EditText createInput(@NonNull Activity activity, @NonNull String hint, int inputType) {
        EditText input = new EditText(activity);
        input.setHint(hint);
        input.setInputType(inputType);
        input.setSingleLine(true);
        input.setTextColor(ContextCompat.getColor(activity, R.color.text_primary_charcoal));
        input.setHintTextColor(ContextCompat.getColor(activity, R.color.text_secondary_charcoal));
        int h = StudioThemeEngine.dpToPx(activity, 20);
        int v = StudioThemeEngine.dpToPx(activity, 14);
        input.setPadding(h, v, h, v);
        input.setBackground(StudioDialogs.roundedSurface(activity, ContextCompat.getColor(activity, R.color.charcoal_surface_high)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = StudioThemeEngine.dpToPx(activity, 8);
        input.setLayoutParams(lp);
        return input;
    }

    @NonNull
    private static View createRow(@NonNull Activity activity, @NonNull StudioThemeEngine.Palette palette,
                                  @NonNull String name, @NonNull Runnable rebuild) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int h = StudioThemeEngine.dpToPx(activity, 20);
        int v = StudioThemeEngine.dpToPx(activity, 8);
        row.setPadding(h, v, StudioThemeEngine.dpToPx(activity, 8), v);

        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.RECTANGLE);
        background.setCornerRadius(StudioThemeEngine.dpToPx(activity, StudioDialogs.CORNER_DP));
        background.setColor(palette.container);
        row.setBackground(background);
        row.setMinimumHeight(StudioThemeEngine.dpToPx(activity, 56));

        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = StudioThemeEngine.dpToPx(activity, 4);
        rowParams.bottomMargin = StudioThemeEngine.dpToPx(activity, 4);
        row.setLayoutParams(rowParams);

        final TextView label = new TextView(activity);
        label.setTextColor(palette.onContainer);
        label.setTextSize(15f);
        label.setTypeface(label.getTypeface(), Typeface.BOLD);
        label.setText(name + "\n" + MASK);
        label.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(label);

        final boolean[] revealed = {false};
        row.setOnClickListener(view -> {
            revealed[0] = !revealed[0];
            if (revealed[0]) {
                String value = HardwareSecretVault.get(activity, name);
                label.setText(name + "\n" + (value != null ? value : "(unreadable \u2013 delete and re-add)"));
            } else {
                label.setText(name + "\n" + MASK);
            }
        });

        ImageButton delete = new ImageButton(activity);
        delete.setImageResource(R.drawable.ic_close);
        delete.setImageTintList(ColorStateList.valueOf(palette.onContainer));
        delete.setBackground(null);
        delete.setContentDescription("Delete " + name);
        int size = StudioThemeEngine.dpToPx(activity, 44);
        delete.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        delete.setOnClickListener(view -> StudioDialogs.show(activity, StudioDialogs.builder(activity)
            .setTitle("Delete " + name + "?")
            .setMessage("This secret is removed from the vault and no longer injected into new sessions.")
            .setPositiveButton("Delete", (d, which) -> {
                HardwareSecretVault.remove(activity, name);
                rebuild.run();
            })
            .setNegativeButton("Cancel", null)));
        row.addView(delete);

        return row;
    }
}
