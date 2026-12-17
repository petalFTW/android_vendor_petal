/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.ui;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.petalos.cam.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Real frosted glass for the viewfinder chrome.
 *
 * Android can't blur "whatever is behind this view", so instead the live
 * preview is read back at a tiny size (about 1/12 of the screen) a dozen
 * times a second, blurred on the CPU (three box passes, which is close to a
 * gaussian) and handed to every {@link PetalGlassLayout}, which paints its
 * slice of it underneath its tint. At that size the readback plus blur costs
 * well under a couple of milliseconds a frame.
 *
 * One sampler per activity, found through a tag on the root view.
 */
public final class BackdropSampler {

    private static final int DOWNSCALE = 12;
    private static final long FRAME_MS = 80L;
    private static final int RADIUS = 3;

    private final View mPreview;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final List<View> mClients = new ArrayList<>();
    private final Matrix mTransform = new Matrix();
    private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final int[] mTmpA = new int[2];
    private final int[] mTmpB = new int[2];

    private View mRoot;
    private Bitmap mSample;
    // the whole screen at 1/DOWNSCALE: the live frame where the preview is,
    // its edges smeared outward over the black bars, then blurred together
    private Bitmap mBlurred;
    private Canvas mFrameCanvas;
    private final Paint mExtend = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Matrix mLocal = new Matrix();
    private int[] mPx;
    private int[] mScratch;
    private boolean mRunning;
    private boolean mHasFrame;

    public BackdropSampler(@NonNull View preview) {
        mPreview = preview;
        // frosted glass reads a touch more saturated and a little darker than
        // what's behind it, which keeps white text legible on bright scenes
        ColorMatrix cm = new ColorMatrix();
        cm.setSaturation(1.25f);
        ColorMatrix dim = new ColorMatrix();
        dim.setScale(0.86f, 0.86f, 0.86f, 1f);
        cm.postConcat(dim);
        mPaint.setColorFilter(new ColorMatrixColorFilter(cm));
    }

    /** Hook this sampler up so glass views under {@code root} can find it. */
    public void install(@NonNull View root) {
        mRoot = root;
        root.setTag(R.id.petal_backdrop, this);
    }

    @Nullable
    public static BackdropSampler from(@NonNull View v) {
        View root = v.getRootView();
        Object tag = root != null ? root.getTag(R.id.petal_backdrop) : null;
        if (tag instanceof BackdropSampler) {
            return (BackdropSampler) tag;
        }
        // not attached yet, or the root is a decor view above our content
        View p = v;
        while (p != null) {
            tag = p.getTag(R.id.petal_backdrop);
            if (tag instanceof BackdropSampler) {
                return (BackdropSampler) tag;
            }
            p = p.getParent() instanceof View ? (View) p.getParent() : null;
        }
        return null;
    }

    public void register(@NonNull View client) {
        if (!mClients.contains(client)) {
            mClients.add(client);
        }
    }

    public void unregister(@NonNull View client) {
        mClients.remove(client);
    }

    public void start() {
        if (!mRunning) {
            mRunning = true;
            mHandler.post(mTick);
        }
    }

    public void stop() {
        mRunning = false;
        mHandler.removeCallbacks(mTick);
    }

    public boolean hasFrame() {
        return mHasFrame && mBlurred != null;
    }

    private final Runnable mTick = new Runnable() {
        @Override
        public void run() {
            if (!mRunning) {
                return;
            }
            if (sample()) {
                for (int i = 0; i < mClients.size(); i++) {
                    View c = mClients.get(i);
                    if (c.isShown()) {
                        c.invalidate();
                    }
                }
            }
            mHandler.postDelayed(this, FRAME_MS);
        }
    };

    @Nullable
    private TextureView texture() {
        return findTexture(mPreview);
    }

    @Nullable
    private static TextureView findTexture(View v) {
        if (v instanceof TextureView) {
            return (TextureView) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextureView t = findTexture(g.getChildAt(i));
                if (t != null) {
                    return t;
                }
            }
        }
        return null;
    }

    private boolean sample() {
        boolean anyVisible = false;
        for (View c : mClients) {
            if (c.isShown()) {
                anyVisible = true;
                break;
            }
        }
        if (!anyVisible) {
            return false;
        }
        TextureView tv = texture();
        if (tv == null || !tv.isAvailable() || tv.getWidth() == 0 || tv.getHeight() == 0) {
            return false;
        }
        View root = mRoot != null ? mRoot : mPreview.getRootView();
        if (root == null || root.getWidth() == 0) {
            return false;
        }
        int w = Math.max(8, tv.getWidth() / DOWNSCALE);
        int h = Math.max(8, tv.getHeight() / DOWNSCALE);
        int fw = Math.max(8, root.getWidth() / DOWNSCALE);
        int fh = Math.max(8, root.getHeight() / DOWNSCALE);
        try {
            if (mSample == null || mSample.getWidth() != w || mSample.getHeight() != h) {
                mSample = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                mExtend.setShader(new android.graphics.BitmapShader(mSample,
                        android.graphics.Shader.TileMode.CLAMP,
                        android.graphics.Shader.TileMode.CLAMP));
            }
            if (mBlurred == null || mBlurred.getWidth() != fw || mBlurred.getHeight() != fh) {
                mBlurred = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888);
                mFrameCanvas = new Canvas(mBlurred);
                mPx = new int[fw * fh];
                mScratch = new int[fw * fh];
            }
            tv.getBitmap(mSample);

            // place the frame exactly where it sits on screen, in 1/DOWNSCALE
            // root space; CLAMP carries its edges out across the bars so the
            // glass is frosted everywhere, not only over the picture
            tv.getLocationInWindow(mTmpA);
            root.getLocationInWindow(mTmpB);
            tv.getTransform(mTransform);
            mLocal.reset();
            mLocal.setScale(tv.getWidth() / (float) w, tv.getHeight() / (float) h);
            mLocal.postConcat(mTransform);
            mLocal.postTranslate(mTmpA[0] - mTmpB[0], mTmpA[1] - mTmpB[1]);
            mLocal.postScale(1f / DOWNSCALE, 1f / DOWNSCALE);
            mExtend.getShader().setLocalMatrix(mLocal);
            mFrameCanvas.drawRect(0, 0, fw, fh, mExtend);

            mBlurred.getPixels(mPx, 0, fw, 0, 0, fw, fh);
            for (int pass = 0; pass < 3; pass++) {
                boxH(mPx, mScratch, fw, fh, RADIUS);
                boxV(mScratch, mPx, fw, fh, RADIUS);
            }
            mBlurred.setPixels(mPx, 0, fw, 0, 0, fw, fh);
            mHasFrame = true;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Paints the blurred viewfinder into {@code canvas}, lined up so that it
     * sits exactly under {@code target}. The caller clips to its shape.
     */
    public boolean draw(@NonNull Canvas canvas, @NonNull View target) {
        View root = mRoot != null ? mRoot : mPreview.getRootView();
        if (!hasFrame() || root == null) {
            return false;
        }
        root.getLocationInWindow(mTmpA);
        target.getLocationInWindow(mTmpB);
        canvas.save();
        // getLocationInWindow already includes the target's translation; the
        // canvas we get is in the target's own (untranslated) space
        canvas.translate(mTmpA[0] - mTmpB[0], mTmpA[1] - mTmpB[1]);
        canvas.scale(root.getWidth() / (float) mBlurred.getWidth(),
                root.getHeight() / (float) mBlurred.getHeight());
        canvas.drawBitmap(mBlurred, 0f, 0f, mPaint);
        canvas.restore();
        return true;
    }

    // ---- separable box blur on packed ARGB ------------------------------

    private static void boxH(int[] in, int[] out, int w, int h, int r) {
        int div = r * 2 + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int sr = 0;
            int sg = 0;
            int sb = 0;
            for (int i = -r; i <= r; i++) {
                int c = in[row + clamp(i, w)];
                sr += (c >> 16) & 0xFF;
                sg += (c >> 8) & 0xFF;
                sb += c & 0xFF;
            }
            for (int x = 0; x < w; x++) {
                out[row + x] = 0xFF000000 | ((sr / div) << 16) | ((sg / div) << 8) | (sb / div);
                int add = in[row + clamp(x + r + 1, w)];
                int sub = in[row + clamp(x - r, w)];
                sr += ((add >> 16) & 0xFF) - ((sub >> 16) & 0xFF);
                sg += ((add >> 8) & 0xFF) - ((sub >> 8) & 0xFF);
                sb += (add & 0xFF) - (sub & 0xFF);
            }
        }
    }

    private static void boxV(int[] in, int[] out, int w, int h, int r) {
        int div = r * 2 + 1;
        for (int x = 0; x < w; x++) {
            int sr = 0;
            int sg = 0;
            int sb = 0;
            for (int i = -r; i <= r; i++) {
                int c = in[clamp(i, h) * w + x];
                sr += (c >> 16) & 0xFF;
                sg += (c >> 8) & 0xFF;
                sb += c & 0xFF;
            }
            for (int y = 0; y < h; y++) {
                out[y * w + x] = 0xFF000000 | ((sr / div) << 16) | ((sg / div) << 8)
                        | (sb / div);
                int add = in[clamp(y + r + 1, h) * w + x];
                int sub = in[clamp(y - r, h) * w + x];
                sr += ((add >> 16) & 0xFF) - ((sub >> 16) & 0xFF);
                sg += ((add >> 8) & 0xFF) - ((sub >> 8) & 0xFF);
                sb += (add & 0xFF) - (sub & 0xFF);
            }
        }
    }

    private static int clamp(int i, int n) {
        return i < 0 ? 0 : (i >= n ? n - 1 : i);
    }
}
