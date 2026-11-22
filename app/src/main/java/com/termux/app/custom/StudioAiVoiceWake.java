package com.termux.app.custom;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.termux.shared.logger.Logger;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Continuous low-overhead Wake-Word listener powered by Android's native {@link SpeechRecognizer}.
 * When the user enables the microphone and speaks their configured wake word (e.g. {@code "hey atlas"}),
 * triggers the AI HUD and optionally dispatches any spoken prompt that immediately followed the wake word.
 */
public final class StudioAiVoiceWake {

    private static final String LOG_TAG = "StudioAiVoiceWake";
    public static final int REQ_RECORD_AUDIO = 9412;

    public interface WakeListener {
        void onWakeTriggered(@Nullable String trailingPrompt);
        void onListeningStateChanged(boolean listening);
    }

    private final Activity mActivity;
    private final WakeListener mListener;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    @Nullable private SpeechRecognizer mRecognizer;
    private boolean mActive = false;
    private boolean mAwaitingFollowUpPrompt = false;

    public StudioAiVoiceWake(@NonNull Activity activity, @NonNull WakeListener listener) {
        this.mActivity = activity;
        this.mListener = listener;
    }

    public boolean isActive() {
        return mActive;
    }

    public static boolean hasAudioPermission(@NonNull Activity activity) {
        return ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED;
    }

    public boolean startIfPermitted() {
        if (mActivity.isFinishing() || mActivity.isDestroyed()) return false;
        if (!hasAudioPermission(mActivity)) {
            ActivityCompat.requestPermissions(mActivity, new String[] { Manifest.permission.RECORD_AUDIO }, REQ_RECORD_AUDIO);
            return false;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(mActivity)) {
            Logger.logWarn(LOG_TAG, "SpeechRecognizer unavailable on this device");
            return false;
        }
        if (mActive) return true;
        mActive = true;
        mAwaitingFollowUpPrompt = false;
        mListener.onListeningStateChanged(true);
        startCycle();
        return true;
    }

    public void stop() {
        mActive = false;
        mAwaitingFollowUpPrompt = false;
        mHandler.removeCallbacksAndMessages(null);
        destroyRecognizer();
        mListener.onListeningStateChanged(false);
    }

    private void destroyRecognizer() {
        if (mRecognizer != null) {
            try { mRecognizer.cancel(); } catch (Throwable ignored) {}
            try { mRecognizer.destroy(); } catch (Throwable ignored) {}
            mRecognizer = null;
        }
    }

    private void startCycle() {
        if (!mActive || mActivity.isFinishing() || mActivity.isDestroyed()) return;
        mHandler.post(() -> {
            if (!mActive || mActivity.isFinishing() || mActivity.isDestroyed()) return;
            try {
                destroyRecognizer();
                mRecognizer = SpeechRecognizer.createSpeechRecognizer(mActivity);
                mRecognizer.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle params) {}
                    @Override public void onBeginningOfSpeech() {}
                    @Override public void onRmsChanged(float rmsdB) {}
                    @Override public void onBufferReceived(byte[] buffer) {}
                    @Override public void onEndOfSpeech() {}
                    @Override public void onEvent(int eventType, Bundle params) {}

                    @Override
                    public void onPartialResults(Bundle partialResults) {
                        handleCandidates(partialResults, true);
                    }

                    @Override
                    public void onResults(Bundle results) {
                        handleCandidates(results, false);
                        scheduleRestart(650L);
                    }

                    @Override
                    public void onError(int error) {
                        long delay = (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT)
                            ? 1500L : 800L;
                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            stop();
                            return;
                        }
                        scheduleRestart(delay);
                    }
                });

                Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
                intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault());
                intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
                intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
                mRecognizer.startListening(intent);
            } catch (Throwable t) {
                Logger.logWarn(LOG_TAG, "Wake listener cycle error: " + t.getMessage());
                scheduleRestart(2000L);
            }
        });
    }

    private void scheduleRestart(long delayMs) {
        if (!mActive) return;
        mHandler.removeCallbacksAndMessages(null);
        mHandler.postDelayed(this::startCycle, delayMs);
    }

    private void handleCandidates(@Nullable Bundle bundle, boolean isPartial) {
        if (bundle == null || !mActive) return;
        ArrayList<String> matches = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (matches == null || matches.isEmpty()) return;

        String wake = StudioAiConfig.getWakeWord(mActivity).toLowerCase(Locale.ROOT).trim();
        String aiName = StudioAiConfig.getAiName(mActivity).toLowerCase(Locale.ROOT).trim();
        if (wake.isEmpty()) return;

        for (String raw : matches) {
            if (raw == null || raw.trim().isEmpty()) continue;
            String lower = raw.toLowerCase(Locale.ROOT).trim();

            if (mAwaitingFollowUpPrompt && !isPartial) {
                mAwaitingFollowUpPrompt = false;
                mListener.onWakeTriggered(raw.trim());
                return;
            }

            int idx = lower.indexOf(wake);
            int matchLen = wake.length();
            if (idx < 0 && !aiName.isEmpty() && aiName.length() >= 3 && lower.startsWith("hey " + aiName)) {
                idx = 0;
                matchLen = ("hey " + aiName).length();
            }

            if (idx >= 0) {
                String trailing = raw.substring(Math.min(raw.length(), idx + matchLen)).trim();
                // Wait for final results if user is still speaking trailing command
                if (isPartial && trailing.length() < 4) {
                    continue;
                }
                if (!isPartial) {
                    if (trailing.isEmpty()) {
                        mAwaitingFollowUpPrompt = true;
                        mListener.onWakeTriggered(null);
                    } else {
                        mAwaitingFollowUpPrompt = false;
                        mListener.onWakeTriggered(trailing);
                    }
                    return;
                }
            }
        }
    }
}
