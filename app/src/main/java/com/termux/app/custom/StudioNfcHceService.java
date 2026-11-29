package com.termux.app.custom;

import android.nfc.cardemulation.HostApduService;
import android.os.Bundle;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;

/**
 * Built-in Android Host Card Emulation (HCE) Service for Termux Studio.
 *
 * <p>Allows the device itself to act as a live programmable NFC Forum Type 4 Tag (NDEF)
 * or custom ISO-7816-4 APDU responder controllable from both the full-page NFC Suite UI
 * ({@link StudioNfcActivity}) and directly from the terminal via {@code nfc-bridge emu ...}
 * / {@code studio-nfc emu ...}.</p>
 */
public class StudioNfcHceService extends HostApduService {

    private static final String LOG_TAG = "StudioNfcHceService";

    private final StudioNfcHardwareEngine.HceSessionState mSessionState =
        new StudioNfcHardwareEngine.HceSessionState();

    @Override
    @NonNull
    public byte[] processCommandApdu(@Nullable byte[] commandApdu, @Nullable Bundle extras) {
        try {
            StudioNfcHardwareEngine engine = StudioNfcHardwareEngine.getInstance(getApplicationContext());
            return engine.processHceApdu(commandApdu, mSessionState);
        } catch (Throwable t) {
            Logger.logWarn(LOG_TAG, "processCommandApdu error: " + t.getMessage());
            return new byte[]{(byte) 0x6F, 0x00};
        }
    }

    @Override
    public void onDeactivated(int reason) {
        mSessionState.reset();
        try {
            String reasonLabel = (reason == DEACTIVATION_LINK_LOSS)
                ? "RF Link Lost"
                : (reason == DEACTIVATION_DESELECTED ? "AID Deselected" : ("Deactivated (" + reason + ")"));
            StudioNfcHardwareEngine.getInstance(getApplicationContext())
                .recordHceDeactivation(reasonLabel);
        } catch (Throwable ignored) {}
    }
}
