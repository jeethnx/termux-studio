package com.termux.app.activities;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.termux.R;
import com.termux.app.custom.StudioFontHelper;
import com.termux.app.custom.StudioThemeEngine;
import com.termux.shared.android.AndroidUtils;
import com.termux.shared.interact.ShareUtils;
import com.termux.shared.termux.TermuxUtils;

import io.noties.markwon.Markwon;

/**
 * Themed replacement for the old plain-text About report: 32dp Material 3 surfaces, the studio font
 * and palette tinted accents instead of any hardcoded accent color.
 */
public class AboutActivity extends AppCompatActivity {

    private TextView mBody;
    private volatile String mMarkdown = "";
    private volatile boolean mDestroyed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Must run before super.onCreate() so the screen inflates with the accent overlay.
        StudioThemeEngine.applyThemeOverlay(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_about);

        final StudioThemeEngine.Palette palette = StudioThemeEngine.getActivePalette(this);

        MaterialToolbar toolbar = findViewById(R.id.about_toolbar);
        toolbar.setNavigationOnClickListener(v -> finish());
        toolbar.setNavigationIconTint(palette.primary);

        // Icon badge: oval palette container with an on-container glyph.
        View iconContainer = findViewById(R.id.about_icon_container);
        GradientDrawable badge = new GradientDrawable();
        badge.setShape(GradientDrawable.OVAL);
        badge.setColor(palette.container);
        iconContainer.setBackground(badge);
        ImageView icon = findViewById(R.id.about_icon);
        icon.setImageTintList(ColorStateList.valueOf(palette.onContainer));

        // Version pill.
        TextView version = findViewById(R.id.about_version);
        GradientDrawable pill = new GradientDrawable();
        pill.setShape(GradientDrawable.RECTANGLE);
        pill.setCornerRadius(StudioThemeEngine.dpToPx(this, 999));
        pill.setColor(palette.container);
        version.setBackground(pill);
        version.setTextColor(palette.onContainer);
        version.setText(getVersionLabel(this));

        mBody = findViewById(R.id.about_body);
        mBody.setLinkTextColor(palette.primaryLight);

        MaterialButton copyButton = findViewById(R.id.about_copy_button);
        MaterialButton closeButton = findViewById(R.id.about_close_button);
        for (MaterialButton button : new MaterialButton[]{copyButton, closeButton}) {
            button.setBackgroundTintList(ColorStateList.valueOf(palette.container));
            button.setTextColor(palette.onContainer);
            button.setRippleColor(ColorStateList.valueOf((palette.onContainer & 0x00FFFFFF) | 0x33000000));
        }
        copyButton.setOnClickListener(v -> {
            if (!mMarkdown.isEmpty()) {
                ShareUtils.copyTextToClipboard(this, mMarkdown, getString(R.string.about_copied));
            }
        });
        closeButton.setOnClickListener(v -> finish());

        StudioFontHelper.applyGlobalFont(this, getWindow().getDecorView());

        loadAboutText();
    }

    private void loadAboutText() {
        final Context context = getApplicationContext();
        new Thread(() -> {
            StringBuilder markdown = new StringBuilder();
            String appInfo = TermuxUtils.getAppInfoMarkdownString(context, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES);
            if (appInfo != null) markdown.append(appInfo);
            String deviceInfo = AndroidUtils.getDeviceInfoMarkdownString(context, true);
            if (deviceInfo != null) markdown.append("\n\n").append(deviceInfo);
            String links = TermuxUtils.getImportantLinksMarkdownString(context);
            if (links != null) markdown.append("\n\n").append(links);
            final String result = markdown.toString();
            mMarkdown = result;

            runOnUiThread(() -> {
                if (mDestroyed || isFinishing()) return;
                Markwon.create(this).setMarkdown(mBody, result);
                StudioFontHelper.applyGlobalFont(this, mBody);
            });
        }, "about-loader").start();
    }

    @NonNull
    private static String getVersionLabel(@NonNull Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return "v" + info.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    protected void onDestroy() {
        mDestroyed = true;
        super.onDestroy();
    }
}
