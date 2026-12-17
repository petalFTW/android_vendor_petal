/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.ui;

import android.content.Context;
import android.graphics.PorterDuff;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;

import org.petalos.cam.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Pro mode, built so the picture stays visible.
 *
 *  - A slim rail on the right edge holds one chip per control (ISO, shutter,
 *    focus, WB). Each chip shows the live value; "A" in front means the
 *    camera is choosing it, a yellow value means you fixed it.
 *  - Tap a chip to open one slider for it in a strip at the bottom of the
 *    frame, with an AUTO button. Tap the chip again (or the picture) to
 *    put the slider away.
 *
 * The container itself is see-through and never takes touches; only the
 * rail and the slider strip do.
 */
public class ProPanelView extends FrameLayout {

    /** The activity owns the values and their meaning; this view only shows them. */
    public interface Host {
        /** Slider moved by the user, progress 0..100. */
        void onProProgress(@NonNull String key, int progress);

        /** AUTO tapped for this control. */
        void onProAuto(@NonNull String key);

        /** Slider position that matches the current (manual or live auto) value. */
        int proProgress(@NonNull String key);

        /** Short value text, e.g. "800", "1/125", "∞", "Daylight". */
        @NonNull
        String proValue(@NonNull String key);

        boolean proIsAuto(@NonNull String key);

        /** One-line explanation shown above the slider. */
        @NonNull
        String proHint(@NonNull String key);
    }

    private static final class Control {
        String key;
        String label;
        TextView chipLabel;
        TextView chipValue;
        View chip;
    }

    private final List<Control> mControls = new ArrayList<>();
    private final LinearLayout mRailRows;
    private final PetalGlassLayout mRail;
    private final PetalGlassLayout mDial;
    private final TextView mDialTitle;
    private final TextView mDialValue;
    private final TextView mDialHint;
    private final TextView mDialAuto;
    private final SeekBar mDialBar;
    private final float mDp;
    private Host mHost;
    private String mOpen;
    private boolean mBinding;

    public ProPanelView(Context context) {
        this(context, null);
    }

    public ProPanelView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mDp = getResources().getDisplayMetrics().density;
        int frost = context.getColor(R.color.cam_frost_tint_strong);
        int rimTop = context.getColor(R.color.cam_frost_rim_top);
        int rimBottom = context.getColor(R.color.cam_frost_rim_bottom);

        // ---- rail
        mRail = new PetalGlassLayout(context);
        mRail.setCornerRadius(24 * mDp);
        mRail.setGlassTint(frost);
        mRail.glass().setRim(rimTop, rimBottom);
        mRail.setClickable(true);
        mRailRows = new LinearLayout(context);
        mRailRows.setOrientation(LinearLayout.VERTICAL);
        mRailRows.setPadding(dp(4), dp(6), dp(4), dp(6));
        mRail.addView(mRailRows, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LayoutParams railLp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.CENTER_VERTICAL);
        addView(mRail, railLp);

        // ---- slider strip
        mDial = new PetalGlassLayout(context);
        mDial.setCornerRadius(24 * mDp);
        mDial.setGlassTint(frost);
        mDial.glass().setRim(rimTop, rimBottom);
        mDial.setClickable(true);
        mDial.setVisibility(GONE);
        LinearLayout dialCol = new LinearLayout(context);
        dialCol.setOrientation(LinearLayout.VERTICAL);
        dialCol.setPadding(dp(16), dp(10), dp(10), dp(8));

        LinearLayout head = new LinearLayout(context);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        mDialTitle = text(12, 0xCCFFFFFF, false);
        mDialTitle.setLetterSpacing(0.1f);
        head.addView(mDialTitle);
        mDialValue = text(16, 0xFFFFFFFF, true);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        vlp.setMarginStart(dp(10));
        head.addView(mDialValue, vlp);
        mDialAuto = text(12, 0xFFFFFFFF, true);
        mDialAuto.setText("AUTO");
        mDialAuto.setLetterSpacing(0.1f);
        mDialAuto.setGravity(Gravity.CENTER);
        mDialAuto.setPadding(dp(14), 0, dp(14), 0);
        mDialAuto.setMinHeight(dp(34));
        mDialAuto.setBackgroundResource(R.drawable.cam_chip_background);
        mDialAuto.setOnClickListener(v -> {
            if (mOpen != null && mHost != null) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                mHost.onProAuto(mOpen);
                refresh();
            }
        });
        head.addView(mDialAuto);
        dialCol.addView(head);

        mDialBar = new SeekBar(context);
        mDialBar.setMax(100);
        mDialBar.getThumb().setColorFilter(0xFFFFFFFF, PorterDuff.Mode.SRC_IN);
        mDialBar.setPadding(dp(8), 0, dp(8), 0);
        mDialBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && !mBinding && mOpen != null && mHost != null) {
                    mHost.onProProgress(mOpen, progress);
                    refresh();
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        dialCol.addView(mDialBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));

        mDialHint = text(11, 0x99FFFFFF, false);
        mDialHint.setPadding(0, 0, dp(6), dp(2));
        dialCol.addView(mDialHint);

        mDial.addView(dialCol, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LayoutParams dialLp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        // keep clear of the rail so neither covers the other
        dialLp.setMarginStart(dp(4));
        dialLp.setMarginEnd(dp(80));
        addView(mDial, dialLp);
    }

    public void setHost(Host host) {
        mHost = host;
    }

    public void clearControls() {
        mControls.clear();
        mRailRows.removeAllViews();
        closeDial();
    }

    public void addControl(@NonNull String key, @NonNull String label) {
        Control c = new Control();
        c.key = key;
        c.label = label;
        LinearLayout chip = new LinearLayout(getContext());
        chip.setOrientation(LinearLayout.VERTICAL);
        chip.setGravity(Gravity.CENTER);
        chip.setMinimumWidth(dp(62));
        chip.setMinimumHeight(dp(52));
        chip.setPadding(dp(6), dp(4), dp(6), dp(4));
        chip.setBackgroundResource(R.drawable.cam_pill_button);
        c.chipLabel = text(10, 0x99FFFFFF, false);
        c.chipLabel.setText(label);
        c.chipLabel.setLetterSpacing(0.1f);
        c.chipLabel.setGravity(Gravity.CENTER);
        c.chipValue = text(13, 0xFFFFFFFF, true);
        c.chipValue.setGravity(Gravity.CENTER);
        c.chipValue.setSingleLine(true);
        chip.addView(c.chipLabel);
        chip.addView(c.chipValue);
        chip.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (key.equals(mOpen)) {
                closeDial();
            } else {
                openDial(key);
            }
        });
        c.chip = chip;
        mControls.add(c);
        mRailRows.addView(chip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        refresh();
    }

    public boolean isDialOpen() {
        return mOpen != null;
    }

    public void closeDial() {
        mOpen = null;
        if (mDial.getVisibility() == VISIBLE) {
            mDial.animate().cancel();
            mDial.animate().alpha(0f).translationY(dp(12)).setDuration(160)
                    .withEndAction(() -> mDial.setVisibility(GONE)).start();
        }
        refresh();
    }

    private void openDial(String key) {
        mOpen = key;
        mDial.animate().cancel();
        if (mDial.getVisibility() != VISIBLE) {
            mDial.setVisibility(VISIBLE);
            mDial.setAlpha(0f);
            mDial.setTranslationY(dp(12));
            mDial.animate().alpha(1f).translationY(0f).setDuration(200).start();
        }
        refresh();
    }

    /** Re-reads every value from the host; cheap, call it whenever things change. */
    public void refresh() {
        if (mHost == null) {
            return;
        }
        for (Control c : mControls) {
            boolean auto = mHost.proIsAuto(c.key);
            String v = mHost.proValue(c.key);
            c.chipValue.setText(auto ? "A " + v : v);
            c.chipValue.setTextColor(auto ? 0xFFFFFFFF : getContext().getColor(R.color.cam_badge_on));
            c.chip.setSelected(c.key.equals(mOpen));
            c.chip.setAlpha(mOpen == null || c.key.equals(mOpen) ? 1f : 0.7f);
            c.chip.setBackgroundResource(c.key.equals(mOpen)
                    ? R.drawable.cam_chip_background : R.drawable.cam_pill_button);
        }
        if (mOpen != null) {
            Control c = find(mOpen);
            boolean auto = mHost.proIsAuto(mOpen);
            mDialTitle.setText(c != null ? c.label : mOpen.toUpperCase());
            mDialValue.setText(mHost.proValue(mOpen));
            mDialValue.setTextColor(auto ? 0xFFFFFFFF
                    : getContext().getColor(R.color.cam_badge_on));
            mDialHint.setText(mHost.proHint(mOpen));
            mDialAuto.setAlpha(auto ? 0.45f : 1f);
            mDialAuto.setText(auto ? "AUTO ✓" : "AUTO");
            if (!mDialBar.isPressed()) {
                mBinding = true;
                mDialBar.setProgress(mHost.proProgress(mOpen));
                mBinding = false;
            }
        }
    }

    private Control find(String key) {
        for (Control c : mControls) {
            if (c.key.equals(key)) {
                return c;
            }
        }
        return null;
    }

    /** Lifts the slider strip clear of the rail's lower edge on short screens. */
    public void setDialBottomInset(int px) {
        LayoutParams lp = (LayoutParams) mDial.getLayoutParams();
        if (lp.bottomMargin != px) {
            lp.bottomMargin = px;
            mDial.setLayoutParams(lp);
        }
    }

    private TextView text(int sp, int color, boolean bold) {
        TextView t = new TextView(getContext());
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(getResources().getFont(R.font.petal_rubik),
                bold ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * mDp);
    }
}
