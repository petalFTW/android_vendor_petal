/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import android.graphics.Bitmap;

/**
 * Removes colour noise at every size and keeps shadows neutral. Brightness
 * is left alone.
 *
 * Low-light colour noise is not just pixel speckle. After demosaicing and
 * the ISP it becomes blotches 10-20 px across, so a fine-scale cleanup
 * (what the camera's own noise reduction, and our v2.9 pass, do) leaves
 * them all. The eye never sees either: it resolves colour much more
 * coarsely than brightness, and in dim light colour fades toward grey.
 *
 *  1. Split into brightness (Y) and colour (Cb, Cr).
 *  2. Build colour at three cell sizes, 4, 16 and 64 px, each smoothed once
 *     with an edge-aware pass (brightness and colour must agree).
 *  3. Measure the noise from the image itself, per brightness band (noise
 *     is much higher in the darks), as the spread between neighbouring
 *     4 px cells.
 *  4. Per pixel, rebuild colour from each size with a joint bilateral
 *     upsample (weights from brightness and colour similarity, so colour
 *     stays inside its edges), then keep the coarsest size that agrees
 *     with the finer ones within the noise. A real colour edge or small
 *     coloured detail differs by more than noise and keeps its fine
 *     colour; a blotch doesn't, and is replaced by the clean coarse colour.
 *  5. Shadows go neutral. Near black, clipped noise plus white-balance
 *     gains tint everything magenta; colour is eased out of only the
 *     darkest tones, so black stays black. That is also what the eye does.
 *  6. Y is written back untouched, so grain, texture and sharpness stay.
 */
public final class ChromaDenoise {

    private static final int B0 = 4;
    private static final int STRIP = 64;
    // colour difference (Cb/Cr units) treated as "probably a different surface"
    private static final float COLOR_SIGMA = 24f;
    private static final int BANDS = 8;

    private ChromaDenoise() {
    }

    /** A cell pyramid level: cell size and per-cell brightness and colour. */
    private static final class Level {
        int size;
        int w;
        int h;
        float[] y;
        float[] cb;
        float[] cr;
    }

    /**
     * In place on a mutable bitmap.
     *
     * @param strength 0..1 blend toward the cleaned colour
     * @param shadows  0..1 how strongly the darkest tones are neutralised
     */
    public static void apply(Bitmap bmp, float strength, float shadows) {
        if ((strength <= 0f && shadows <= 0f) || !bmp.isMutable()) {
            return;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();

        // ---- 1/2. level 0 cells straight from the pixels
        Level l0 = new Level();
        l0.size = B0;
        l0.w = (w + B0 - 1) / B0;
        l0.h = (h + B0 - 1) / B0;
        int n0 = l0.w * l0.h;
        l0.y = new float[n0];
        l0.cb = new float[n0];
        l0.cr = new float[n0];
        int[] cnt = new int[n0];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            bmp.getPixels(row, 0, w, 0, y, w, 1);
            int base = (y / B0) * l0.w;
            for (int x = 0; x < w; x++) {
                int c = row[x];
                int r = (c >> 16) & 255;
                int g = (c >> 8) & 255;
                int b = c & 255;
                int i = base + x / B0;
                l0.y[i] += 0.299f * r + 0.587f * g + 0.114f * b;
                l0.cb[i] += -0.168736f * r - 0.331264f * g + 0.5f * b;
                l0.cr[i] += 0.5f * r - 0.418688f * g - 0.081312f * b;
                cnt[i]++;
            }
        }
        for (int i = 0; i < n0; i++) {
            float k = 1f / Math.max(1, cnt[i]);
            l0.y[i] *= k;
            l0.cb[i] *= k;
            l0.cr[i] *= k;
        }

        // ---- 3. noise per brightness band, measured at blotch size: how far
        // each cell sits from the mean of its ~36 px neighbourhood
        float[] sigma = noiseByBand(l0);

        // two edge-aware passes over the cells, the second one dilated, so
        // a cell averages with same-surface cells up to ~50 px away and never
        // with cells across a colour or brightness edge
        bilateral(l0, sigma, 1);
        bilateral(l0, sigma, 3);

        // ---- 4/5/6. per pixel
        float k = Math.max(0f, Math.min(1f, strength));
        float sh = Math.max(0f, Math.min(1f, shadows));
        int[] buf = new int[w * STRIP];
        float[] c0 = new float[2];
        for (int y0 = 0; y0 < h; y0 += STRIP) {
            int rows = Math.min(STRIP, h - y0);
            bmp.getPixels(buf, 0, w, 0, y0, w, rows);
            for (int ry = 0; ry < rows; ry++) {
                int y = y0 + ry;
                for (int x = 0; x < w; x++) {
                    int c = buf[ry * w + x];
                    int r = (c >> 16) & 255;
                    int g = (c >> 8) & 255;
                    int b = c & 255;
                    float Y = 0.299f * r + 0.587f * g + 0.114f * b;
                    float Cb = -0.168736f * r - 0.331264f * g + 0.5f * b;
                    float Cr = 0.5f * r - 0.418688f * g - 0.081312f * b;
                    float nb = Cb;
                    float nr = Cr;
                    if (k > 0f) {
                        float cs = Math.max(8f, 2f * sigma[band(Y)]);
                        sampleLevel(l0, x, y, Y, Cb, Cr, cs, c0);
                        nb = Cb + (c0[0] - Cb) * k;
                        nr = Cr + (c0[1] - Cr) * k;
                    }
                    if (sh > 0f) {
                        // colour fades out of only the darkest tones
                        float t = Math.max(0f, Math.min(1f, (Y - 6f) / 42f));
                        float keep = 1f - sh * (1f - t * t * (3f - 2f * t)) * 0.9f;
                        nb *= keep;
                        nr *= keep;
                    }
                    int R = clamp(Y + 1.402f * nr);
                    int G = clamp(Y - 0.344136f * nb - 0.714136f * nr);
                    int B = clamp(Y + 1.772f * nb);
                    buf[ry * w + x] = (c & 0xFF000000) | (R << 16) | (G << 8) | B;
                }
            }
            bmp.setPixels(buf, 0, w, 0, y0, w, rows);
        }
    }

    /** Back-compat: colour cleanup with the default shadow neutralisation. */
    public static void apply(Bitmap bmp, float strength) {
        apply(bmp, strength, strength);
    }

    private static int band(float y) {
        return Math.max(0, Math.min(BANDS - 1, (int) (y / (256f / BANDS))));
    }

    private static float dist(float b1, float r1, float b2, float r2) {
        float db = b1 - b2;
        float dr = r1 - r2;
        return (float) Math.sqrt(db * db + dr * dr);
    }

    /** Median deviation from the 9x9-cell mean per brightness band, as a noise sigma. */
    private static float[] noiseByBand(Level l) {
        int R = 4;
        // box means via an integral image
        int W = l.w;
        int H = l.h;
        double[] ib = new double[(W + 1) * (H + 1)];
        double[] ir = new double[(W + 1) * (H + 1)];
        for (int y = 0; y < H; y++) {
            double sb = 0;
            double sr = 0;
            for (int x = 0; x < W; x++) {
                sb += l.cb[y * W + x];
                sr += l.cr[y * W + x];
                ib[(y + 1) * (W + 1) + x + 1] = ib[y * (W + 1) + x + 1] + sb;
                ir[(y + 1) * (W + 1) + x + 1] = ir[y * (W + 1) + x + 1] + sr;
            }
        }
        int[][] hist = new int[BANDS][128];
        int[] n = new int[BANDS];
        for (int y = 0; y < H; y += 2) {
            for (int x = 0; x < W; x += 2) {
                int x0 = Math.max(0, x - R);
                int x1 = Math.min(W, x + R + 1);
                int y0 = Math.max(0, y - R);
                int y1 = Math.min(H, y + R + 1);
                double area = (x1 - x0) * (double) (y1 - y0);
                double mb = (ib[y1 * (W + 1) + x1] - ib[y0 * (W + 1) + x1]
                        - ib[y1 * (W + 1) + x0] + ib[y0 * (W + 1) + x0]) / area;
                double mr = (ir[y1 * (W + 1) + x1] - ir[y0 * (W + 1) + x1]
                        - ir[y1 * (W + 1) + x0] + ir[y0 * (W + 1) + x0]) / area;
                int i = y * W + x;
                float d = dist(l.cb[i], l.cr[i], (float) mb, (float) mr);
                int bd = band(l.y[i]);
                hist[bd][Math.min(127, Math.round(d))]++;
                n[bd]++;
            }
        }
        float[] s = new float[BANDS];
        for (int bd = 0; bd < BANDS; bd++) {
            s[bd] = -1f;
            if (n[bd] < 30) {
                continue;
            }
            int half = n[bd] / 2;
            int acc = 0;
            for (int v = 0; v < 128; v++) {
                acc += hist[bd][v];
                if (acc >= half) {
                    // median magnitude of a 2D gaussian is ~1.18 sigma
                    s[bd] = Math.max(1f, v / 1.18f);
                    break;
                }
            }
        }
        float fallback = 4f;
        for (int bd = 0; bd < BANDS; bd++) {
            if (s[bd] >= 0f) {
                fallback = s[bd];
                break;
            }
        }
        for (int bd = 0; bd < BANDS; bd++) {
            if (s[bd] < 0f) {
                s[bd] = fallback;
            } else {
                fallback = s[bd];
            }
        }
        return s;
    }

    /**
     * Edge-aware 9x9 pass over the cells (step = dilation). A neighbour counts
     * only as much as its brightness and colour agree with the centre within
     * the measured noise, so blotches average away and edges stay put.
     */
    private static void bilateral(Level l, float[] sigma, int step) {
        int W = l.w;
        int H = l.h;
        float[] ob = new float[l.cb.length];
        float[] or = new float[l.cr.length];
        int R = 4;
        float[] spatial = new float[(2 * R + 1) * (2 * R + 1)];
        for (int dy = -R; dy <= R; dy++) {
            for (int dx = -R; dx <= R; dx++) {
                spatial[(dy + R) * (2 * R + 1) + dx + R] =
                        (float) Math.exp(-(dx * dx + dy * dy) / (2.0 * 3.0 * 3.0));
            }
        }
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int i = y * W + x;
                float cy = l.y[i];
                float cb = l.cb[i];
                float cr = l.cr[i];
                float s = 2.2f * sigma[band(cy)] + 3f;
                float inv2s2 = 1f / (2f * s * s);
                float sw = 0;
                float sb = 0;
                float sr = 0;
                for (int dy = -R; dy <= R; dy++) {
                    int yy = y + dy * step;
                    if (yy < 0 || yy >= H) continue;
                    for (int dx = -R; dx <= R; dx++) {
                        int xx = x + dx * step;
                        if (xx < 0 || xx >= W) continue;
                        int j = yy * W + xx;
                        float dY = l.y[j] - cy;
                        float db = l.cb[j] - cb;
                        float dr = l.cr[j] - cr;
                        float wc = fastGauss((db * db + dr * dr) * inv2s2);
                        float wgt = spatial[(dy + R) * (2 * R + 1) + dx + R] * wc
                                / (1f + dY * dY / 64f);
                        sw += wgt;
                        sb += wgt * l.cb[j];
                        sr += wgt * l.cr[j];
                    }
                }
                ob[i] = sb / sw;
                or[i] = sr / sw;
            }
        }
        l.cb = ob;
        l.cr = or;
    }

    /** Joint bilateral upsample of one level's colour at pixel (x, y). */
    private static void sampleLevel(Level l, int x, int y, float Y, float Cb, float Cr,
            float cs, float[] out) {
        float gx = (x + 0.5f) / l.size - 0.5f;
        float gy = (y + 0.5f) / l.size - 0.5f;
        int xA = Math.max(0, Math.min(l.w - 1, (int) Math.floor(gx)));
        int yA = Math.max(0, Math.min(l.h - 1, (int) Math.floor(gy)));
        int xB = Math.min(l.w - 1, xA + 1);
        int yB = Math.min(l.h - 1, yA + 1);
        float fx = Math.max(0f, Math.min(1f, gx - xA));
        float fy = Math.max(0f, Math.min(1f, gy - yA));
        float sw = 0;
        float sb = 0;
        float sr = 0;
        for (int q = 0; q < 4; q++) {
            int xx = (q & 1) == 0 ? xA : xB;
            int yy = (q & 2) == 0 ? yA : yB;
            float wb = ((q & 1) == 0 ? 1 - fx : fx) * ((q & 2) == 0 ? 1 - fy : fy);
            int j = yy * l.w + xx;
            float d = l.y[j] - Y;
            float db = l.cb[j] - Cb;
            float dr = l.cr[j] - Cr;
            float wgt = (wb + 1e-3f) / (1f + d * d / 100f)
                    * fastGauss((db * db + dr * dr) / (2f * cs * cs));
            sw += wgt;
            sb += wgt * l.cb[j];
            sr += wgt * l.cr[j];
        }
        out[0] = sb / sw;
        out[1] = sr / sw;
    }

    /** exp(-q) for q >= 0, close enough for weights and ~20x cheaper. */
    private static float fastGauss(float q) {
        if (q > 12f) {
            return 0f;
        }
        float t = 1f + q * (1f / 8f);
        t *= t;
        t *= t;
        t *= t; // (1 + q/8)^8 ~ e^q
        return 1f / t;
    }

    private static int clamp(float v) {
        int i = Math.round(v);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }
}
