// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class ControlActivity extends Activity {
    @Override public void onResume() {
        super.onResume();
        LinearLayout column = Screen.column(this);
        String watch = "watch=" + getPackageManager().hasSystemFeature(PackageManager.FEATURE_WATCH);
        Screen.text(column, "Wear compatibility demo · " + watch);
        boolean linked;
        try {
            Class.forName("com.google.android.wearable.input.WearableInputDevice", false, getClassLoader());
            linked = true;
        } catch (ClassNotFoundException expected) {
            linked = false;
        }
        Log.i("PetalWearControl", watch + " undeclaredWearClass=" + linked);
        addEntry(column, "Wear timer", "org.petalos.wearfixture.timer");
        addEntry(column, "Sensor diagnostics", "org.petalos.wearfixture.sensor");
    }

    private void addEntry(LinearLayout column, String label, String pkg) {
        TextView status = Screen.text(column, "");
        Button launch = new Button(this);
        launch.setText(label);
        Intent entry = getPackageManager().getLaunchIntentForPackage(pkg);
        launch.setEnabled(entry != null);
        if (entry == null) status.setText(label + ": install the fixture APK (or check its launcher entry).");
        launch.setOnClickListener(view -> {
            try {
                startActivity(entry);
                Log.i("PetalWearControl", "launched " + pkg);
            } catch (ActivityNotFoundException | SecurityException failure) {
                status.setText(label + ": launcher entry no longer accessible.");
            }
        });
        column.addView(launch);
    }
}
