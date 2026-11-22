package com.termux.view;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import com.termux.terminal.TerminalSession;

/**
 * The interface for communication between {@link TerminalView} and its client. It allows for getting
 * various  configuration options from the client and for sending back data to the client like logs,
 * key events, both hardware and IME (which makes it different from that available with
 * {@link View#setOnKeyListener(View.OnKeyListener)}, etc. It must be set for the
 * {@link TerminalView} through {@link TerminalView#setTerminalViewClient(TerminalViewClient)}.
 */
public interface TerminalViewClient {

    /**
     * Callback function on scale events according to {@link ScaleGestureDetector#getScaleFactor()}.
     */
    float onScale(float scale);



    /**
     * On a single tap on the terminal if terminal mouse reporting not enabled.
     */
    void onSingleTapUp(MotionEvent e);

    /** Returns true if a double-tap or triple-tap action is mapped. */
    default boolean hasMultiTapActionConfigured() {
        return false;
    }

    /** Returns true if a triple-tap action is mapped (used to decide whether double-tap waits briefly). */
    default boolean hasTripleTapActionConfigured() {
        return false;
    }

    /** Called when a double-tap gesture is confirmed on the terminal canvas. */
    default boolean onDoubleTap(MotionEvent e) {
        return false;
    }

    /** Called when a triple-tap gesture is confirmed on the terminal canvas. */
    default boolean onTripleTap(MotionEvent e) {
        return false;
    }

    /** Returns true if one-tap copy (prompt -> command+output, output -> output only) is enabled. */
    default boolean isOneTapCopyEnabled() {
        return true;
    }

    boolean shouldBackButtonBeMappedToEscape();

    boolean shouldEnforceCharBasedInput();

    boolean shouldUseCtrlSpaceWorkaround();

    boolean isTerminalViewSelected();



    void copyModeChanged(boolean copyMode);



    boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession session);

    boolean onKeyUp(int keyCode, KeyEvent e);

    boolean onLongPress(MotionEvent event);

    /**
     * Optional custom context menu handler (replaces platform ContextMenuDialog).
     * Return {@code true} if handled.
     */
    default boolean onShowContextMenu() {
        return false;
    }



    boolean readControlKey();

    boolean readAltKey();

    boolean readShiftKey();

    boolean readFnKey();



    boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession session);


    void onEmulatorSet();


    void logError(String tag, String message);

    void logWarn(String tag, String message);

    void logInfo(String tag, String message);

    void logDebug(String tag, String message);

    void logVerbose(String tag, String message);

    void logStackTraceWithMessage(String tag, String message, Exception e);

    void logStackTrace(String tag, Exception e);

}
