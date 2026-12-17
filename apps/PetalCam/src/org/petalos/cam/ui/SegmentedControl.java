/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;

import org.petalos.cam.R;

/**
 * A row of plain-word choices with a frosted pill sliding under the picked
 * one. Every option is visible at once, so nothing hides behind a cycle tap.
 */
public class SegmentedControl extends LinearLayout {

    public interface OnSelectedListener {
        void onSelected(int index);
    }

    private final Paint mTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mThumb = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mThumbRim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final float mDensity;

    private OnSelectedListener mListener;
    private int mSelected;
    private float mThumbLeft = -1f;
    private float mThumbRight = -1f;
    private ValueAnimator mAnim;

    public SegmentedControl(Context context) {
        this(context, null);
    }

    public SegmentedControl(Context context, AttributeSet attrs) {
        super(context, attrs);
        mDensity = getResources().getDisplayMetrics().density;
        setOrientation(HORIZONTAL);
        setWillNotDraw(false);
        int pad = Math.round(3 * mDensity);
        setPadding(pad, pad, pad, pad);
        mTrack.setColor(getContext().getColor(R.color.cam_segment_track));
        mThumb.setColor(getContext().getColor(R.color.cam_segment_thumb));
        mThumbRim.setStyle(Paint.Style.STROKE);
        mThumbRim.setStrokeWidth(mDensity);
        mThumbRim.setColor(getContext().getColor(R.color.cam_glass_rim_top));
    }

    public void setOnSelectedListener(OnSelectedListener l) {
        mListener = l;
    }

    public void setOptions(@NonNull CharSequence... labels) {
        removeAllViews();
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            TextView tv = new TextView(getContext());
            tv.setText(labels[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setTypeface(getResources().getFont(R.font.petal_rubik));
            tv.setSingleLine(true);
            tv.setMinHeight(Math.round(36 * mDensity));
            tv.setPadding(Math.round(6 * mDensity), 0, Math.round(6 * mDensity), 0);
            tv.setOnClickListener(v -> {
                if (index != mSelected) {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    setSelected(index, true);
                    if (mListener != null) {
                        mListener.onSelected(index);
                    }
                }
            });
            addView(tv, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        }
        mThumbLeft = -1f;
        refreshText();
    }

    public int getSelected() {
        return mSelected;
    }

    public void setSelected(int index, boolean animate) {
        if (index < 0 || index >= getChildCount()) {
            return;
        }
        mSelected = index;
        refreshText();
        View target = getChildAt(index);
        if (target.getWidth() == 0 || mThumbLeft < 0f || !animate) {
            mThumbLeft = -1f;
            requestLayout();
            invalidate();
            return;
        }
        final float fromL = mThumbLeft;
        final float fromR = mThumbRight;
        final float toL = target.getLeft();
        final float toR = target.getRight();
        if (mAnim != null) {
            mAnim.cancel();
        }
        mAnim = ValueAnimator.ofFloat(0f, 1f);
        mAnim.setDuration(240);
        mAnim.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
        mAnim.addUpdateListener(a -> {
            float t = (float) a.getAnimatedValue();
            mThumbLeft = fromL + (toL - fromL) * t;
            mThumbRight = fromR + (toR - fromR) * t;
            invalidate();
        });
        mAnim.start();
    }

    private void refreshText() {
        for (int i = 0; i < getChildCount(); i++) {
            TextView tv = (TextView) getChildAt(i);
            boolean on = i == mSelected;
            tv.setTextColor(getContext().getColor(
                    on ? R.color.cam_text_primary : R.color.cam_text_secondary));
            tv.setSelected(on);
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if ((mThumbLeft < 0f || changed) && mSelected < getChildCount()
                && (mAnim == null || !mAnim.isRunning())) {
            View target = getChildAt(mSelected);
            mThumbLeft = target.getLeft();
            mThumbRight = target.getRight();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float h = getHeight();
        mRect.set(0, 0, getWidth(), h);
        canvas.drawRoundRect(mRect, h / 2f, h / 2f, mTrack);
        if (mThumbLeft >= 0f && getChildCount() > 0) {
            float top = getPaddingTop();
            float bottom = h - getPaddingBottom();
            float r = (bottom - top) / 2f;
            mRect.set(mThumbLeft, top, mThumbRight, bottom);
            canvas.drawRoundRect(mRect, r, r, mThumb);
            canvas.drawRoundRect(mRect, r, r, mThumbRim);
        }
        super.onDraw(canvas);
    }
}
