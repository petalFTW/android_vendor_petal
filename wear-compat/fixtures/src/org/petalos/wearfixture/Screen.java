// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Activity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

final class Screen {
    static LinearLayout column(Activity activity) {
        ScrollView scroll = new ScrollView(activity);
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        column.setPadding(pad, pad, pad, pad);
        scroll.addView(column);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars()
                            | android.view.WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return insets;
        });
        activity.setContentView(scroll);
        return column;
    }

    static TextView text(LinearLayout column, String text) {
        TextView view = new TextView(column.getContext());
        view.setTextSize(18);
        view.setText(text);
        column.addView(view);
        return view;
    }
}
