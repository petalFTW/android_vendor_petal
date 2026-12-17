// SPDX-License-Identifier: Apache-2.0
package com.google.android.wearable.input;

import android.content.Context;
import android.os.Bundle;

/** Button metadata contract exposed to apps declaring the Wear shared library. */
public final class WearableInputDevice {
    private WearableInputDevice() {}

    public static int[] getAvailableButtonKeyCodes(Context context) {
        // No verified Wear button inventory on the phone. Do not substitute volume/power
        // keys, or report that there are zero buttons when the information is unavailable.
        return null;
    }

    public static Bundle getButtonInfo(Context context, int keycode) {
        return null;
    }
}
