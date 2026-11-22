package com.termux.terminal;

import java.nio.charset.StandardCharsets;

/** A client which receives callbacks from events triggered by feeding input to a {@link TerminalEmulator}. */
public abstract class TerminalOutput {

    /** Write a string using the UTF-8 encoding to the terminal client. */
    public final void write(String data) {
        if (data == null) return;
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        write(bytes, 0, bytes.length);
    }

    /** Write bytes to the terminal client. */
    public abstract void write(byte[] data, int offset, int count);

    /** Notify the terminal client that the terminal title has changed. */
    public abstract void titleChanged(String oldTitle, String newTitle);

    /** Notify the terminal client that text should be copied to clipboard. */
    public abstract void onCopyTextToClipboard(String text);

    /** Notify the terminal client that text should be pasted from clipboard. */
    public abstract void onPasteTextFromClipboard();

    /** Notify the terminal client that a bell character (ASCII 7, bell, BEL, \a, ^G)) has been received. */
    public abstract void onBell();

    public abstract void onColorsChanged();

    /** Notify the terminal client that a graphics protocol payload (Kitty/iTerm2/Sixel) arrived. */
    public void onGraphicsPayloadReceived(TerminalGraphicsPayload payload) {}

    /** Notify the terminal client that a Hint Mode OSC command arrived (e.g. from `hint`). */
    public void onHintModeCommand(String argument) {}

    /** Notify the terminal client that shell integration signaled prompt-ready (OSC 133;B). */
    public void onShellPromptReady() {}

    /** Notify the terminal client that shell integration signaled command execution start (OSC 133;C). */
    public void onShellCommandStarted() {}

    /** Notify the terminal client that shell integration signaled command completion (OSC 133;D[;exitCode]). */
    public void onShellCommandFinished(int exitCode) {}

}
