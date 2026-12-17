/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.settings;

import android.content.res.Resources;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import org.petalos.cam.R;

/**
 * Settings > Help > User guide. Plain sections in cards, built from the
 * guide_titles / guide_bodies arrays so the text is translatable.
 */
public class GuideActivity extends AppCompatActivity {

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Resources res = getResources();
        float dp = res.getDisplayMetrics().density;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.cam_void));
        root.setFitsSystemWindows(true);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(px(8, dp), px(6, dp), px(16, dp), px(6, dp));
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_cam_back);
        TypedValue tv = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true);
        back.setBackgroundResource(tv.resourceId);
        back.setContentDescription(getString(R.string.settings_title));
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(px(48, dp), px(48, dp)));
        TextView title = text(getString(R.string.settings_guide), 22, true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.setMarginStart(px(4, dp));
        header.addView(title, tlp);
        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(px(16, dp), px(4, dp), px(16, dp), px(32, dp));

        TextView intro = text(getString(R.string.guide_intro), 14, false);
        intro.setTextColor(getColor(R.color.cam_text_secondary));
        intro.setLineSpacing(0f, 1.25f);
        body.addView(intro, cardParams(dp, 0));

        String[] titles = res.getStringArray(R.array.guide_titles);
        String[] bodies = res.getStringArray(R.array.guide_bodies);
        int n = Math.min(titles.length, bodies.length);
        for (int i = 0; i < n; i++) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackgroundResource(R.drawable.guide_card);
            card.setPadding(px(18, dp), px(16, dp), px(18, dp), px(18, dp));
            TextView h = text(titles[i], 17, true);
            card.addView(h);
            TextView b = text(bodies[i], 14, false);
            b.setLineSpacing(0f, 1.3f);
            b.setTextColor(0xDDFFFFFF);
            b.setTextIsSelectable(true);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = px(8, dp);
            card.addView(b, blp);
            body.addView(card, cardParams(dp, 14));
        }
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    private LinearLayout.LayoutParams cardParams(float dp, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = px(topDp, dp);
        return lp;
    }

    private TextView text(String s, int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(getColor(R.color.cam_text_primary));
        t.setTypeface(getResources().getFont(R.font.petal_rubik),
                bold ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        return t;
    }

    private static int px(int v, float dp) {
        return Math.round(v * dp);
    }
}
