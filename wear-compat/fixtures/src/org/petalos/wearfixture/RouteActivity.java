// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.petalos.wearcompat.WearRouter;

public final class RouteActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout column = Screen.column(this);
        Screen.text(column, "Wear Route Demo");
        TextView status = Screen.text(column, "Ready");
        Button send = new Button(this);
        send.setText("Increment phone counter");
        column.addView(send);
        send.setOnClickListener(v -> {
            send.setEnabled(false);
            worker.execute(() -> {
                String result = increment();
                runOnUiThread(() -> {
                    if (!isDestroyed()) {
                        status.setText(result);
                        send.setEnabled(true);
                    }
                });
            });
        });
    }

    private String increment() {
        WearRouter router = new WearRouter(this, "org.petalos.wearfixture.route.peer",
                "org.petalos.wearfixture.route.endpoint", null);
        try {
            WearRouter.Node node = router.find("phone_counter");
            if (node == null) return "No companion node";
            return "Local phone count: " + new String(node.request("/counter/increment", new byte[]{1}),
                    StandardCharsets.UTF_8);
        } catch (IOException | SecurityException e) {
            return "Companion request failed";
        }
    }

    @Override protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
