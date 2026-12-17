// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;

public final class SensorActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        boolean advertised = getPackageManager().hasSystemFeature(PackageManager.FEATURE_SENSOR_HEART_RATE);
        String result = advertised
                ? "Heart-rate sensor advertised. This fixture does not request access or read data."
                : "Unavailable: android.hardware.sensor.heartrate. Use a device with a compatible sensor; "
                    + "the compatibility module cannot supply live heart-rate readings.";
        Screen.text(Screen.column(this), result);
        Log.i("PetalWearFixture", result);
    }
}
