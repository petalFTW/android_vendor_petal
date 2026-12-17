// SPDX-License-Identifier: Apache-2.0
package com.google.android.wearable.input;

import android.content.Context;
import android.os.Bundle;

/** Compile-only API for fixtures. Never package this class in an APK. */
public final class WearableInputDevice {
    private WearableInputDevice() {}

    public static int[] getAvailableButtonKeyCodes(Context context) {
        throw new AssertionError("Compile-only stub");
    }

    public static Bundle getButtonInfo(Context context, int keycode) {
        throw new AssertionError("Compile-only stub");
    }
}
