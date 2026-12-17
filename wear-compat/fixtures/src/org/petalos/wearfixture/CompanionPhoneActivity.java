// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import org.petalos.wearcompat.LocalHandoff;

public final class CompanionPhoneActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String id = LocalHandoff.receive(this, CompanionProtocol.CLIENT_PACKAGE, CompanionProtocol.REVIEW_ACTION);
        if (id == null) {
            finish();
            return;
        }
        LinearLayout column = Screen.column(this);
        Screen.text(column, "Phone-side test activity");
        Screen.text(column, "Return a demo choice to the Wear test app.");
        addChoice(column, "Accept test request", id, LocalHandoff.Decision.ACCEPTED);
        addChoice(column, "Decline test request", id, LocalHandoff.Decision.DECLINED);
    }

    private void addChoice(LinearLayout column, String label, String id, LocalHandoff.Decision decision) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(view -> LocalHandoff.complete(this, id, decision));
        column.addView(button);
    }
}
