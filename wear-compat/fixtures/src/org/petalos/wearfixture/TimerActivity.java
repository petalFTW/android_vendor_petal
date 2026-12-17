// SPDX-License-Identifier: Apache-2.0
package org.petalos.wearfixture;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.wearable.input.WearableInputDevice;

public final class TimerActivity extends Activity {
    private static final String TAG = "PetalWearFixture";
    private long deadline;
    private TextView timer;
    private TextView input;
    private final Handler foreground = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            long remaining = Math.max(0, deadline - SystemClock.elapsedRealtime());
            timer.setText("Timer: " + (remaining + 999) / 1000 + " s");
            if (remaining > 0) foreground.postDelayed(this, Math.min(remaining, 1000));
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        deadline = state == null ? 0 : state.getLong("deadline");
        LinearLayout column = Screen.column(this);
        Screen.text(column, "Wear timer");
        String result;
        try {
            int[] buttons = WearableInputDevice.getAvailableButtonKeyCodes(this);
            boolean primary = WearableInputDevice.getButtonInfo(this,
                    KeyEvent.KEYCODE_STEM_PRIMARY) != null;
            result = "buttons=" + (buttons == null ? "unavailable" : buttons.length)
                    + " primaryMetadata=" + primary;
            Log.i(TAG, "libraryLoader=" + WearableInputDevice.class.getClassLoader());
        } catch (LinkageError failure) {
            result = "WearableInputDevice linkage failed: " + failure.getClass().getSimpleName()
                    + ". Use a supported module version or a Wear OS device.";
        }
        Log.i(TAG, result + " restored=" + (state != null) + " deadline=" + deadline
                + " orientation=" + getResources().getConfiguration().orientation);
        Screen.text(column, result);
        timer = Screen.text(column, "");
        input = Screen.text(column, "Input: waiting for scroll");
        Button start = new Button(this);
        start.setText("Start 60 seconds");
        start.setOnClickListener(v -> {
            deadline = SystemClock.elapsedRealtime() + 60_000;
            Log.i(TAG, "started deadline=" + deadline);
            refresh();
        });
        column.addView(start);
    }

    private void refresh() {
        foreground.removeCallbacks(tick);
        tick.run();
    }

    @Override protected void onResume() {
        super.onResume();
        Log.i(TAG, "resume deadline=" + deadline);
        refresh();
    }

    @Override protected void onPause() {
        foreground.removeCallbacks(tick);
        Log.i(TAG, "pause deadline=" + deadline);
        super.onPause();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putLong("deadline", deadline);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_SCROLL) {
            String description = "Input: source=0x" + Integer.toHexString(event.getSource())
                    + " scroll=" + event.getAxisValue(MotionEvent.AXIS_SCROLL)
                    + " vertical=" + event.getAxisValue(MotionEvent.AXIS_VSCROLL);
            input.setText(description);
            Log.i(TAG, description);
        }
        return super.dispatchGenericMotionEvent(event);
    }
}
