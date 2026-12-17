/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Rect;
import android.util.Log;

import java.util.List;

/**
 * Picks the crispest frame of a short burst, the way Deep Fusion and
 * Samsung's multi-frame pipeline choose their reference: whichever frame
 * has the most fine detail (Laplacian energy) in the middle of the shot
 * was the one hand shake smeared least.
 */
public final class SharpnessPicker {

    private static final String TAG = "PetalCamSharp";

    private SharpnessPicker() {
    }

    /** Index of the sharpest JPEG, 0 when nothing can be judged. */
    public static int sharpest(List<byte[]> jpegs) {
        int best = 0;
        double bestScore = -1;
        for (int i = 0; i < jpegs.size(); i++) {
            double score = score(jpegs.get(i));
            Log.d(TAG, "frame " + i + " detail=" + Math.round(score));
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }

    /** Mean squared Laplacian of luma over the centre 40% of the frame. */
    static double score(byte[] jpeg) {
        Bitmap crop = null;
        try {
            BitmapRegionDecoder dec = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.length);
            int w = dec.getWidth();
            int h = dec.getHeight();
            Rect r = new Rect(Math.round(w * 0.3f), Math.round(h * 0.3f),
                    Math.round(w * 0.7f), Math.round(h * 0.7f));
            BitmapFactory.Options o = new BitmapFactory.Options();
            // half res still resolves hand-shake blur on a 12-50 MP frame
            o.inSampleSize = Math.max(w, h) > 6000 ? 4 : 2;
            crop = dec.decodeRegion(r, o);
            dec.recycle();
            if (crop == null) {
                return 0;
            }
            int cw = crop.getWidth();
            int ch = crop.getHeight();
            int[] px = new int[cw * ch];
            crop.getPixels(px, 0, cw, 0, 0, cw, ch);
            int[] y = new int[px.length];
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                y[i] = (((c >> 16) & 255) * 77 + ((c >> 8) & 255) * 150 + (c & 255) * 29) >> 8;
            }
            double sum = 0;
            long n = 0;
            for (int yy = 1; yy < ch - 1; yy++) {
                int row = yy * cw;
                for (int xx = 1; xx < cw - 1; xx++) {
                    int i = row + xx;
                    int lap = 4 * y[i] - y[i - 1] - y[i + 1] - y[i - cw] - y[i + cw];
                    sum += lap * (double) lap;
                    n++;
                }
            }
            return n > 0 ? sum / n : 0;
        } catch (Throwable t) {
            Log.w(TAG, "could not score frame", t);
            return 0;
        } finally {
            if (crop != null) {
                crop.recycle();
            }
        }
    }
}
