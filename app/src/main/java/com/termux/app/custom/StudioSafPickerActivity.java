package com.termux.app.custom;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lightweight translucent Activity used by built-in {@code termux-storage-get} to invoke Android's
 * Storage Access Framework document picker and return the selected {@link Uri} synchronously to
 * {@link StudioTermuxApiServer}. Works identically on Samsung One UI and Pixel Android 7–16+.
 */
public final class StudioSafPickerActivity extends Activity {

    private static final int REQ_OPEN_DOCUMENT = 4109;
    private static final String EXTRA_TOKEN = "studio_saf_picker_token";
    private static final AtomicInteger sNextToken = new AtomicInteger(1);

    private static final class PendingPick {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Uri> resultUri = new AtomicReference<>();
    }

    private static final ConcurrentHashMap<Integer, PendingPick> sPending = new ConcurrentHashMap<>();
    private int mToken = -1;

    @Nullable
    public static Uri pickDocumentBlocking(@NonNull android.content.Context context, long timeoutSeconds) {
        int token = sNextToken.getAndIncrement();
        PendingPick pick = new PendingPick();
        sPending.put(token, pick);
        try {
            Intent intent = new Intent(context, StudioSafPickerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            intent.putExtra(EXTRA_TOKEN, token);
            context.startActivity(intent);
            boolean done = pick.latch.await(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
            return done ? pick.resultUri.get() : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            sPending.remove(token);
        }
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mToken = getIntent() != null ? getIntent().getIntExtra(EXTRA_TOKEN, -1) : -1;
        if (mToken < 0) {
            finish();
            return;
        }
        try {
            Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            open.addCategory(Intent.CATEGORY_OPENABLE);
            open.setType("*/*");
            startActivityForResult(open, REQ_OPEN_DOCUMENT);
        } catch (Throwable ignored) {
            complete(null);
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OPEN_DOCUMENT) {
            Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
            complete(uri);
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        complete(null);
    }

    private void complete(@Nullable Uri uri) {
        if (mToken < 0) return;
        PendingPick pick = sPending.remove(mToken);
        if (pick != null) {
            if (uri != null) pick.resultUri.set(uri);
            pick.latch.countDown();
        }
    }
}
