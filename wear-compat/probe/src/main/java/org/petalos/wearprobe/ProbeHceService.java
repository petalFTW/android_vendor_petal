package org.petalos.wearprobe;

import android.nfc.cardemulation.HostApduService;
import android.os.Bundle;

/** Test-only service: proves routing without handling or storing payment credentials. */
public final class ProbeHceService extends HostApduService {
    @Override public byte[] processCommandApdu(byte[] commandApdu, Bundle extras) {
        // ISO 7816 FILE_NOT_FOUND. The synthetic AID is never a payment-network AID.
        return new byte[] {(byte) 0x6A, (byte) 0x82};
    }

    @Override public void onDeactivated(int reason) { }
}
