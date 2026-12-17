// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.wear.widget.BoxInsetLayout;

/** Demonstrates an app-bundled AndroidX Wear view with no system shared library. */
public final class AndroidxActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        boolean round = getResources().getConfiguration().isScreenRound();
        BoxInsetLayout wearLayout = new BoxInsetLayout(this);
        TextView title = new TextView(this);
        title.setText("AndroidX Wear UI · round=" + round);
        title.setGravity(Gravity.CENTER);
        title.setTextSize(20);
        wearLayout.addView(title, new BoxInsetLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER, BoxInsetLayout.LayoutParams.BOX_ALL));
        setContentView(wearLayout);
        Log.i("PetalWearFixture", "AndroidX BoxInsetLayout round=" + round);
    }
}
