/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * Circular progress for a shot that's still being made.
 *
 * Determinate while frames come in (the arc fills to frames/total over the
 * first half of the ring); indeterminate while the merge develops (a soft
 * arc chasing around the rest).
 */
public class ProgressRingView extends View {

    private final Paint mTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mArc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private float mProgress = -1f;   // -1 = indeterminate
    private float mShown = 0f;
    private long mStart = SystemClock.uptimeMillis();

    public ProgressRingView(Context context) {
        this(context, null);
    }

    public ProgressRingView(Context context, AttributeSet attrs) {
        super(context, attrs);
        float dp = getResources().getDisplayMetrics().density;
        mTrack.setStyle(Paint.Style.STROKE);
        mTrack.setStrokeWidth(5 * dp);
        mTrack.setColor(0x33FFFFFF);
        mArc.setStyle(Paint.Style.STROKE);
        mArc.setStrokeWidth(5 * dp);
        mArc.setStrokeCap(Paint.Cap.ROUND);
        mArc.setColor(0xFFFFFFFF);
    }

    /** 0..1 for a known amount of work, negative for "working on it". */
    public void setProgress(float p) {
        if (p >= 0f && mProgress < 0f) {
            mShown = 0f;
        }
        if (p < 0f && mProgress >= 0f) {
            mStart = SystemClock.uptimeMillis();
        }
        mProgress = p < 0f ? -1f : Math.min(1f, p);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float sw = mTrack.getStrokeWidth();
        mRect.set(sw, sw, getWidth() - sw, getHeight() - sw);
        canvas.drawOval(mRect, mTrack);
        if (mProgress >= 0f) {
            // ease toward the target so each new frame glides in
            mShown += (mProgress - mShown) * 0.25f;
            canvas.drawArc(mRect, -90f, 360f * mShown, false, mArc);
            if (Math.abs(mProgress - mShown) > 0.002f) {
                postInvalidateOnAnimation();
            }
        } else {
            float t = (SystemClock.uptimeMillis() - mStart) / 1000f;
            float start = (t * 300f) % 360f - 90f;
            float sweep = 60f + 120f * (0.5f + 0.5f * (float) Math.sin(t * 3.2f));
            canvas.drawArc(mRect, start, sweep, false, mArc);
            postInvalidateOnAnimation();
        }
    }
}
