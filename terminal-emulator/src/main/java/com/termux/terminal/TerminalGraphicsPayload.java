package com.termux.terminal;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Immutable payload captured when a terminal graphics protocol sequence (Kitty Graphics,
 * iTerm2 Inline Images, or Sixel) completes inside {@link TerminalEmulator}.
 */
public final class TerminalGraphicsPayload {

    public enum Protocol {
        KITTY("Kitty Graphics"),
        ITERM2("iTerm2 Inline Image"),
        SIXEL("Sixel Graphics");

        @NonNull public final String displayName;

        Protocol(@NonNull String displayName) {
            this.displayName = displayName;
        }
    }

    @NonNull public final Protocol protocol;
    @NonNull public final byte[] rawBytes;
    @Nullable public final Bitmap decodedBitmap;
    @NonNull public final String metadata;
    public final int width;
    public final int height;
    public final int format;

    public TerminalGraphicsPayload(@NonNull Protocol protocol,
                                   @NonNull byte[] rawBytes,
                                   @Nullable Bitmap decodedBitmap,
                                   @NonNull String metadata,
                                   int width,
                                   int height,
                                   int format) {
        this.protocol = protocol;
        this.rawBytes = rawBytes;
        this.decodedBitmap = decodedBitmap;
        this.metadata = metadata;
        this.width = width;
        this.height = height;
        this.format = format;
    }
}
