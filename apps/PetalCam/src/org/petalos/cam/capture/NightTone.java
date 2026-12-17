/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import android.graphics.Bitmap;
import android.graphics.PointF;
import android.media.FaceDetector;
import android.util.Log;

/**
 * Brings a merged night stack back to the brightness you saw, and no
 * further than a believable night.
 *
 * The first version lifted the frame until its median hit a fixed target.
 * In a dark room with a lit face, the dark background dragged the median
 * down, the gain went to 4-6x and the face was pushed toward white, the
 * "lit-up angel". This version works the way the research says the eye
 * and good pipelines do:
 *
 *  - Anchored to auto exposure. Night frames are shot 0.3 EV under what auto
 *    exposure metered (to keep lights from clipping), so the base gain is
 *    exactly the inverse of that: the picture comes back to what the
 *    viewfinder showed. Natural/Smooth may add at most +2/3 EV for a truly
 *    dark scene. Pure adds nothing.
 *  - Faces cap the gain. Faces are found (android.media.FaceDetector) and
 *    the gain is limited so skin lands at a natural brightness, never
 *    pushed toward white.
 *  - Linear light. Gain is applied to linear values (sRGB decoded), the way
 *    light actually adds, then re-encoded. Gain on gamma-encoded values is
 *    what gave the glow and the colour shifts.
 *  - Max-RGB highlight roll-off. The roll-off is driven by each pixel's
 *    brightest channel, so lamps and signs keep their colour.
 *  - Shadows stay dark: black is never lifted. Only Natural/Smooth ease
 *    the colour out of the very deepest shadows, where rods would have
 *    taken over in your eye anyway (mesopic vision).
 */
public final class NightTone {

    private static final String TAG = "PetalCamNightTone";

    /** Inverse of the -0.3 EV the night burst is shot at. */
    public static final float RESTORE_GAIN = 1f / 0.8f;
    // most a dark scene may be lifted past the viewfinder (+2/3 EV)
    private static final float MAX_EXTRA = 1.59f;
    // linear mid-grey-ish level a very dark scene's median is lifted toward
    private static final float TARGET_MEDIAN_LIN = 0.05f;
    // skin should not end up brighter than this (linear ~0.33 = sRGB ~0.61)
    private static final float FACE_MAX_LIN = 0.33f;
    // roll-off starts here (linear), so near-whites compress instead of clip
    private static final float KNEE = 0.72f;
    private static final int STRIP = 128;

    private static final float[] TO_LIN = new float[256];
    private static final byte[] TO_SRGB = new byte[4096];

    static {
        for (int i = 0; i < 256; i++) {
            float c = i / 255f;
            TO_LIN[i] = c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055f) / 1.055f, 2.4);
        }
        for (int i = 0; i < 4096; i++) {
            float l = i / 4095f;
            float c = l <= 0.0031308f ? l * 12.92f
                    : (float) (1.055 * Math.pow(l, 1 / 2.4) - 0.055);
            TO_SRGB[i] = (byte) Math.round(Math.max(0f, Math.min(1f, c)) * 255f);
        }
    }

    private NightTone() {
    }

    /**
     * Tone maps an upright, mutable {@code bmp} in place.
     *
     * @param pure no lift past the viewfinder and no shadow desaturation
     * @return the linear gain used
     */
    public static float apply(Bitmap bmp, boolean pure) {
        if (!bmp.isMutable()) {
            return 1f;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();

        // ---- scene level (linear median on a sparse grid)
        int[] hist = new int[256];
        int step = Math.max(1, (int) Math.sqrt((double) w * h / 250_000.0));
        int[] row = new int[w];
        long count = 0;
        for (int y = 0; y < h; y += step) {
            bmp.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x += step) {
                hist[luma(row[x])]++;
                count++;
            }
        }
        float medianLin = TO_LIN[percentile(hist, count, 0.5f)];

        float g = RESTORE_GAIN;
        if (!pure && medianLin > 0f && medianLin < TARGET_MEDIAN_LIN) {
            g *= Math.min(MAX_EXTRA, TARGET_MEDIAN_LIN / medianLin);
        }

        // ---- faces cap it
        float faceLin = faceLevel(bmp);
        if (faceLin > 0f) {
            float cap = FACE_MAX_LIN / faceLin;
            if (cap < g) {
                Log.i(TAG, "face at " + faceLin + " caps gain " + g + " -> " + cap);
                g = Math.max(1f, cap);
            }
        }
        Log.i(TAG, "median " + medianLin + " gain " + g + (pure ? " (pure)" : ""));

        // ---- per-channel-max roll-off curve on linear light, as a LUT over
        // the brightest channel: scale = f(g*m)/m
        float[] scale = new float[256];
        float[] sat = new float[256];
        for (int i = 1; i < 256; i++) {
            float m = TO_LIN[i];
            float y = rolloff(g * m);
            scale[i] = y / m;
            float out = y;
            sat[i] = pure ? 1f : Math.min(1f, 0.6f + 0.4f * Math.min(1f, out / 0.004f));
        }

        int[] buf = new int[w * STRIP];
        for (int y0 = 0; y0 < h; y0 += STRIP) {
            int rows = Math.min(STRIP, h - y0);
            bmp.getPixels(buf, 0, w, 0, y0, w, rows);
            for (int i = 0; i < w * rows; i++) {
                int c = buf[i];
                int r8 = (c >> 16) & 255;
                int g8 = (c >> 8) & 255;
                int b8 = c & 255;
                int mx = Math.max(r8, Math.max(g8, b8));
                if (mx == 0) {
                    continue;
                }
                float k = scale[mx];
                float r = TO_LIN[r8] * k;
                float gg = TO_LIN[g8] * k;
                float b = TO_LIN[b8] * k;
                float s = sat[mx];
                if (s < 1f) {
                    float l = 0.2126f * r + 0.7152f * gg + 0.0722f * b;
                    r = l + (r - l) * s;
                    gg = l + (gg - l) * s;
                    b = l + (b - l) * s;
                }
                buf[i] = (c & 0xFF000000) | (enc(r) << 16) | (enc(gg) << 8) | enc(b);
            }
            bmp.setPixels(buf, 0, w, 0, y0, w, rows);
        }
        return g;
    }

    /** Identity below the knee, smooth exponential approach to 1 above it. */
    static float rolloff(float x) {
        if (x <= KNEE) {
            return x;
        }
        float span = 1f - KNEE;
        return KNEE + span * (1f - (float) Math.exp(-(x - KNEE) / span));
    }

    /** Mean linear luminance over the detected faces, 0 when there are none. */
    static float faceLevel(Bitmap bmp) {
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            float k = Math.min(1f, 640f / Math.max(w, h));
            int sw = Math.max(2, Math.round(w * k)) & ~1;
            int sh = Math.max(2, Math.round(h * k));
            Bitmap small = Bitmap.createScaledBitmap(bmp, sw, sh, true)
                    .copy(Bitmap.Config.RGB_565, false);
            FaceDetector.Face[] faces = new FaceDetector.Face[4];
            int n = new FaceDetector(sw, sh, faces.length).findFaces(small, faces);
            if (n <= 0) {
                small.recycle();
                return 0f;
            }
            double sum = 0;
            long cnt = 0;
            PointF mid = new PointF();
            for (int f = 0; f < n; f++) {
                if (faces[f] == null || faces[f].confidence() < 0.3f) {
                    continue;
                }
                faces[f].getMidPoint(mid);
                float eyes = faces[f].eyesDistance();
                // cheeks, nose and forehead: about 2 eye-widths wide, a bit below the eyes
                int x0 = Math.max(0, Math.round(mid.x - eyes));
                int x1 = Math.min(sw - 1, Math.round(mid.x + eyes));
                int y0 = Math.max(0, Math.round(mid.y - 0.6f * eyes));
                int y1 = Math.min(sh - 1, Math.round(mid.y + 1.4f * eyes));
                for (int y = y0; y <= y1; y++) {
                    for (int x = x0; x <= x1; x++) {
                        int c = small.getPixel(x, y);
                        sum += 0.2126 * TO_LIN[(c >> 16) & 255] + 0.7152 * TO_LIN[(c >> 8) & 255]
                                + 0.0722 * TO_LIN[c & 255];
                        cnt++;
                    }
                }
            }
            small.recycle();
            return cnt > 0 ? (float) (sum / cnt) : 0f;
        } catch (Throwable t) {
            Log.d(TAG, "face check skipped", t);
            return 0f;
        }
    }

    private static int enc(float lin) {
        int i = Math.round(Math.max(0f, Math.min(1f, lin)) * 4095f);
        return TO_SRGB[i] & 255;
    }

    private static int percentile(int[] hist, long count, float p) {
        long want = Math.max(1, (long) (count * p));
        long acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= want) {
                return i;
            }
        }
        return 255;
    }

    private static int luma(int c) {
        return (((c >> 16) & 255) * 77 + ((c >> 8) & 255) * 150 + (c & 255) * 29) >> 8;
    }
}
