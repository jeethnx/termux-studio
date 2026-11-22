package com.termux.app.activities;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.appcompat.app.AppCompatActivity;

import com.termux.app.custom.StudioLoadingOverlay;
import com.termux.app.custom.StudioThemeEngine;
import com.termux.shared.termux.TermuxConstants;

/** Basic embedded browser for viewing help pages. */
public final class HelpActivity extends AppCompatActivity {

    WebView mWebView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        StudioThemeEngine.applyThemeOverlay(this);
        super.onCreate(savedInstanceState);
        StudioThemeEngine.applySystemBars(this, StudioThemeEngine.CHARCOAL_BG);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(StudioThemeEngine.CHARCOAL_BG);
        root.setFitsSystemWindows(true);

        mWebView = new WebView(this);
        mWebView.setBackgroundColor(StudioThemeEngine.CHARCOAL_BG);
        WebSettings settings = mWebView.getSettings();
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        root.addView(mWebView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        mWebView.clearCache(true);

        StudioLoadingOverlay.showGlobal(this, StudioLoadingOverlay.REASON_DEFAULT);

        mWebView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url.equals(TermuxConstants.TERMUX_WIKI_URL) || url.startsWith(TermuxConstants.TERMUX_WIKI_URL + "/")) {
                    StudioLoadingOverlay.showGlobal(HelpActivity.this, StudioLoadingOverlay.REASON_DEFAULT);
                    return false;
                }

                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (ActivityNotFoundException e) {
                    StudioLoadingOverlay.showGlobal(HelpActivity.this, StudioLoadingOverlay.REASON_DEFAULT);
                    return false;
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                StudioLoadingOverlay.hideGlobal(HelpActivity.this, StudioLoadingOverlay.REASON_DEFAULT);
            }
        });
        mWebView.loadUrl(TermuxConstants.TERMUX_WIKI_URL);
    }

    @Override
    public void onBackPressed() {
        if (mWebView.canGoBack()) {
            mWebView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
