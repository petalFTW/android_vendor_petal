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

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Multi-frame merge for daylight and dim scenes, plus handheld super-res.
 *
 * Same idea as Google's HDR+ / Super Res Zoom and Apple's Deep Fusion, sized
 * for what an app can do on JPEG frames:
 *
 *  1. Align. Every frame is registered against the base (the sharpest)
 *     frame: a coarse search on 1/8 thumbnails, then a fine search on a
 *     centre tile with a parabola fit, so shifts land to a fraction of a
 *     pixel.
 *  2. Merge robustly. Each output pixel averages the frames that agree with
 *     the base. Anything that moved (a hand, a car, leaves) differs by more
 *     than the noise and is left out, so there are no ghosts.
 *  3. Choose the scale.
 *     - sample 2 averages each 2x2 block on top of the frames. That is
 *       software pixel binning: a 50 MP frame becomes a clean 12.5 MP one.
 *       Used in dim light.
 *     - upscale > 1 rebuilds onto a finer grid. Hand shake moves every
 *       frame by a different fraction of a pixel, so together they sample
 *       the scene more densely than any one of them. Used for zoom.
 *
 * Averaging N frames cuts noise by about sqrt(N) without blurring anything,
 * so much less smoothing is needed afterwards. That is where the extra
 * detail comes from.
 *
 * Everything runs in output strips through BitmapRegionDecoder, so even
 * 50 MP frames never need more than one full-size bitmap (the output).
 */
public final class BurstMerger {

    private static final String TAG = "PetalCamMerge";

    private static final int THUMB = 8;
    private static final int COARSE_RANGE = 12;
    private static final int FINE_TILE = 384;
    private static final int FINE_RANGE = 3;
    private static final int STRIP = 96;
    // a frame whose best match is this far off (mean |luma diff|) moved too
    // much, whatever the rest of the burst looks like
    private static final float MAX_ALIGN_ERROR = 40f;
    // ...and one that matches much worse than its siblings is dropped too
    private static final float REL_ALIGN_ERROR = 1.6f;

    private BurstMerger() {
    }

    /**
     * @param jpegs   the burst, all the same size
     * @param base    index of the reference frame (pick the sharpest)
     * @param sample  1 = full res, 2 = 2x2 software binning
     * @param upscale output grid scale on top of sample (1 = none, 1.5 = super-res)
     * @param quality JPEG quality of the merged result
     * @return merged JPEG, or null to fall back to the base frame
     */
    @Nullable
    public static byte[] merge(List<byte[]> jpegs, int base, int sample, float upscale,
            int quality) {
        long t0 = android.os.SystemClock.uptimeMillis();
        List<BitmapRegionDecoder> decoders = new ArrayList<>();
        Bitmap out = null;
        try {
            for (byte[] j : jpegs) {
                decoders.add(BitmapRegionDecoder.newInstance(j, 0, j.length));
            }
            BitmapRegionDecoder baseDec = decoders.get(base);
            int fullW = baseDec.getWidth();
            int fullH = baseDec.getHeight();

            // ---- 1. alignment, in full-res pixels (frame = base + shift)
            int[] baseThumb = thumbLuma(jpegs.get(base));
            int tw = thumbW(jpegs.get(base));
            List<Integer> candIdx = new ArrayList<>();
            List<float[]> candShift = new ArrayList<>();
            for (int i = 0; i < jpegs.size(); i++) {
                if (i == base) {
                    continue;
                }
                BitmapRegionDecoder d = decoders.get(i);
                if (d.getWidth() != fullW || d.getHeight() != fullH) {
                    continue;
                }
                int[] thumb = thumbLuma(jpegs.get(i));
                if (thumb == null || baseThumb == null || thumb.length != baseThumb.length) {
                    continue;
                }
                int[] coarse = coarseShift(baseThumb, thumb, tw, baseThumb.length / tw);
                float[] fine = fineShift(baseDec, d, fullW, fullH,
                        coarse[0] * THUMB, coarse[1] * THUMB);
                if (fine == null) {
                    Log.d(TAG, "frame " + i + " dropped, moved too much");
                    continue;
                }
                candIdx.add(i);
                candShift.add(fine);
                Log.d(TAG, "frame " + i + " shift " + fine[0] + "," + fine[1]
                        + " residual " + fine[2]);
            }
            if (candIdx.isEmpty()) {
                return null;
            }
            float[] res = new float[candShift.size()];
            for (int k = 0; k < res.length; k++) {
                res[k] = candShift.get(k)[2];
            }
            float[] sorted = res.clone();
            java.util.Arrays.sort(sorted);
            float median = sorted[sorted.length / 2];
            List<Integer> used = new ArrayList<>();
            List<float[]> shifts = new ArrayList<>();
            used.add(base);
            shifts.add(new float[]{0f, 0f, median});
            for (int k = 0; k < candIdx.size(); k++) {
                if (res[k] > median * REL_ALIGN_ERROR && res[k] > sorted[0] * REL_ALIGN_ERROR) {
                    Log.d(TAG, "frame " + candIdx.get(k) + " dropped, poor match");
                    continue;
                }
                used.add(candIdx.get(k));
                shifts.add(candShift.get(k));
            }
            if (used.size() < 2) {
                return null;
            }
            // ---- 1b. local alignment: a moving body and a still background
            // need different shifts, so every 32 px patch finds its own
            int dW0 = fullW / sample;
            int dH0 = fullH / sample;
            int lscale = Math.max(2, sample * 2);
            while ((long) (fullW / lscale) * (fullH / lscale) > 4_000_000L) {
                lscale *= 2;
            }
            int[] lwh = new int[2];
            byte[] baseL = lumaAt(baseDec, fullW, fullH, lscale, lwh);
            if (baseL == null) {
                return null;
            }
            float sigmaL = noiseSigma(baseL, lwh[0], lwh[1]);
            float perD = lscale / (float) sample; // d-space px per luma px
            float sigmaD = sigmaL * perD;
            // hard per-pixel test: a frame either matches the base within the
            // noise or it is out for that pixel. No partial blending, which is
            // what bled the background into edges as white outlines
            float noiseTol = Math.max(6f, Math.min(48f, 4.2f * sigmaD));
            Log.i(TAG, "noise sigma " + sigmaD + " -> tol " + noiseTol);
            List<Integer> keep = new ArrayList<>();
            List<float[]> keepShift = new ArrayList<>();
            List<Flow> flows = new ArrayList<>();
            keep.add(base);
            keepShift.add(shifts.get(0));
            flows.add(null);
            for (int k = 1; k < used.size(); k++) {
                int idx = used.get(k);
                byte[] fl = lumaAt(decoders.get(idx), fullW, fullH, lscale, lwh);
                if (fl == null) {
                    continue;
                }
                Flow f = localFlow(baseL, fl, lwh[0], lwh[1], shifts.get(k), lscale, perD,
                        sigmaL);
                Log.d(TAG, "frame " + idx + " moving patches " + Math.round(f.badShare * 100)
                        + "%");
                // too much of it moved: averaging it would smear, leave it out
                if (f.badShare > MAX_MOVING_SHARE) {
                    Log.d(TAG, "frame " + idx + " dropped, scene moved");
                    continue;
                }
                keep.add(idx);
                keepShift.add(shifts.get(k));
                flows.add(f);
            }
            used = keep;
            shifts = keepShift;
            if (used.size() < 2) {
                Log.i(TAG, "nothing steady enough to merge, keeping the base frame");
                return null;
            }

            // ---- 2/3. robust merge onto the output grid, strip by strip
            int dW = fullW / sample;
            int dH = fullH / sample;
            int outW = Math.round(dW * upscale);
            int outH = Math.round(dH * upscale);
            out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            int[] outRow = new int[outW * STRIP];
            int n = used.size();
            int[][] px = new int[n][];
            int[] regTop = new int[n];
            int[] regH = new int[n];
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;

            for (int oy0 = 0; oy0 < outH; oy0 += STRIP) {
                int rows = Math.min(STRIP, outH - oy0);
                float v0 = oy0 / upscale - 1f;
                float v1 = (oy0 + rows) / upscale + 1f;
                for (int k = 0; k < n; k++) {
                    float sy = shifts.get(k)[1] / sample;
                    // local patches may sit a few px off the global shift
                    int pad = 3 + (flows.get(k) != null ? flows.get(k).maxDev : 0);
                    int top = Math.max(0, (int) Math.floor(v0 + sy) - pad);
                    int bottom = Math.min(dH, (int) Math.ceil(v1 + sy) + pad + 1);
                    if (bottom <= top) {
                        top = Math.max(0, Math.min(dH - 1, top));
                        bottom = top + 1;
                    }
                    Rect r = new Rect(0, top * sample, dW * sample,
                            Math.min(fullH, bottom * sample));
                    Bitmap b = decoders.get(used.get(k)).decodeRegion(r, opts);
                    if (b == null) {
                        px[k] = null;
                        continue;
                    }
                    int bw = b.getWidth();
                    int bh = b.getHeight();
                    if (px[k] == null || px[k].length < bw * bh) {
                        px[k] = new int[bw * bh];
                    }
                    b.getPixels(px[k], 0, bw, 0, 0, bw, bh);
                    b.recycle();
                    regTop[k] = top;
                    regH[k] = bh;
                }
                mergeStrip(px, regTop, regH, shifts, flows, sample, upscale, dW, oy0, rows,
                        outW, outRow, noiseTol);
                out.setPixels(outRow, 0, outW, 0, oy0, outW, rows);
            }

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            Log.i(TAG, "merged " + n + "/" + jpegs.size() + " frames to " + outW + "x" + outH
                    + " (sample " + sample + ", x" + upscale + ") in "
                    + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
            return bos.toByteArray();
        } catch (Throwable t) {
            // oom on a huge burst mostly; the base frame is still a fine photo
            Log.w(TAG, "merge failed", t);
            return null;
        } finally {
            if (out != null) {
                out.recycle();
            }
            for (BitmapRegionDecoder d : decoders) {
                d.recycle();
            }
        }
    }

    private static void mergeStrip(int[][] px, int[] regTop, int[] regH, List<float[]> shifts,
            List<Flow> flows, int sample, float upscale, int dW, int oy0, int rows, int outW,
            int[] outRow, float tol) {
        int n = px.length;
        float[] sx = new float[n];
        float[] sy = new float[n];
        for (int k = 0; k < n; k++) {
            sx[k] = shifts.get(k)[0] / sample;
            sy[k] = shifts.get(k)[1] / sample;
        }
        int[] rgb = new int[3];
        float[] loc = new float[3];
        for (int r = 0; r < rows; r++) {
            float v = (oy0 + r + 0.5f) / upscale - 0.5f;
            for (int ox = 0; ox < outW; ox++) {
                float u = (ox + 0.5f) / upscale - 0.5f;
                // base first: the reference every other frame is checked against
                if (px[0] == null || !sample(px[0], dW, regTop[0], regH[0], u, v, rgb)) {
                    outRow[r * outW + ox] = 0xFF000000;
                    continue;
                }
                float br = rgb[0];
                float bg = rgb[1];
                float bb = rgb[2];
                float by = 0.299f * br + 0.587f * bg + 0.114f * bb;
                float sr = br;
                float sg = bg;
                float sb = bb;
                float ws = 1f;
                for (int k = 1; k < n; k++) {
                    if (px[k] == null) {
                        continue;
                    }
                    float fx = sx[k];
                    float fy = sy[k];
                    float trust = 1f;
                    Flow f = flows.get(k);
                    if (f != null) {
                        f.at(u, v, loc);
                        fx = loc[0];
                        fy = loc[1];
                        trust = loc[2];
                        if (trust < 0.5f) {
                            continue;
                        }
                    }
                    if (!sample(px[k], dW, regTop[k], regH[k], u + fx, v + fy, rgb)) {
                        continue;
                    }
                    float ly = 0.299f * rgb[0] + 0.587f * rgb[1] + 0.114f * rgb[2];
                    // hard test on brightness and on each colour
                    if (Math.abs(ly - by) > tol
                            || Math.abs(rgb[0] - br) > 1.5f * tol
                            || Math.abs(rgb[2] - bb) > 1.5f * tol) {
                        continue;
                    }
                    sr += rgb[0];
                    sg += rgb[1];
                    sb += rgb[2];
                    ws += 1f;
                }
                int ir = Math.min(255, Math.round(sr / ws));
                int ig = Math.min(255, Math.round(sg / ws));
                int ib = Math.min(255, Math.round(sb / ws));
                outRow[r * outW + ox] = 0xFF000000 | (ir << 16) | (ig << 8) | ib;
            }
        }
    }

    // ---- local alignment -----------------------------------------------

    private static final int TILE = 32;        // luma px
    private static final int TILE_SEARCH = 3;  // luma px each way
    // a frame with more than this share of moving patches is left out
    static final float MAX_MOVING_SHARE = 0.35f;

    /** Per-patch absolute shifts in decoded space, interpolated per pixel. */
    static final class Flow {
        int tx;
        int ty;
        float tileD;       // patch size in decoded px
        float[] dx;
        float[] dy;
        float[] ok;        // 1 = trust this patch, 0 = it moved
        float badShare;
        int maxDev;        // largest |local - global| in decoded px, for padding

        void at(float u, float v, float[] out) {
            float gx = u / tileD - 0.5f;
            float gy = v / tileD - 0.5f;
            int x0 = (int) Math.floor(gx);
            int y0 = (int) Math.floor(gy);
            float fx = gx - x0;
            float fy = gy - y0;
            float sdx = 0;
            float sdy = 0;
            float sok = 0;
            float sw = 0;
            for (int j = 0; j <= 1; j++) {
                int yy = Math.max(0, Math.min(ty - 1, y0 + j));
                float wy = j == 0 ? 1 - fy : fy;
                for (int i = 0; i <= 1; i++) {
                    int xx = Math.max(0, Math.min(tx - 1, x0 + i));
                    float w = wy * (i == 0 ? 1 - fx : fx);
                    int t = yy * tx + xx;
                    sdx += w * dx[t];
                    sdy += w * dy[t];
                    sok += w * ok[t];
                    sw += w;
                }
            }
            out[0] = sdx / sw;
            out[1] = sdy / sw;
            out[2] = sok / sw;
        }
    }

    static Flow localFlow(byte[] a, byte[] b, int w, int h, float[] global, int lscale,
            float perD, float sigmaL) {
        Flow f = new Flow();
        f.tx = Math.max(1, w / TILE);
        f.ty = Math.max(1, h / TILE);
        f.tileD = TILE * perD;
        int nt = f.tx * f.ty;
        f.dx = new float[nt];
        f.dy = new float[nt];
        f.ok = new float[nt];
        float gx = global[0] / lscale;
        float gy = global[1] / lscale;
        int gxi = Math.round(gx);
        int gyi = Math.round(gy);
        // SAD per pixel when perfectly aligned is ~1.6 sigma; allow for
        // resampling and JPEG on top before calling a patch "moved"
        float limit = 2.2f * 1.6f * sigmaL + 4f;
        float flatStd = 1.5f * sigmaL + 1.5f;
        int span = 2 * TILE_SEARCH + 1;
        long[] cost = new long[span * span];
        int bad = 0;
        int textured = 0;
        float maxDev = 0f;
        for (int ty = 0; ty < f.ty; ty++) {
            for (int tx = 0; tx < f.tx; tx++) {
                int t = ty * f.tx + tx;
                int x0 = tx * TILE;
                int y0 = ty * TILE;
                f.dx[t] = gx * perD;
                f.dy[t] = gy * perD;
                f.ok[t] = 1f;
                // flat patch (wall, sky): nothing to lock onto, the global
                // shift is as good as it gets and misalignment can't show
                double mean = 0;
                double sq = 0;
                for (int y = 0; y < TILE; y += 2) {
                    int row = (y0 + y) * w + x0;
                    for (int x = 0; x < TILE; x += 2) {
                        int v = a[row + x] & 255;
                        mean += v;
                        sq += v * v;
                    }
                }
                int cnt = (TILE / 2) * (TILE / 2);
                mean /= cnt;
                double std = Math.sqrt(Math.max(0, sq / cnt - mean * mean));
                if (std < flatStd) {
                    continue;
                }
                textured++;
                long best = Long.MAX_VALUE;
                int bi = TILE_SEARCH;
                int bj = TILE_SEARCH;
                boolean inside = true;
                for (int j = 0; j < span && inside; j++) {
                    for (int i = 0; i < span; i++) {
                        int ox = gxi + i - TILE_SEARCH;
                        int oy = gyi + j - TILE_SEARCH;
                        if (x0 + ox < 0 || y0 + oy < 0 || x0 + ox + TILE > w
                                || y0 + oy + TILE > h) {
                            inside = false;
                            break;
                        }
                        long c = 0;
                        for (int y = 0; y < TILE; y += 2) {
                            int ra = (y0 + y) * w + x0;
                            int rb = (y0 + y + oy) * w + x0 + ox;
                            for (int x = 0; x < TILE; x += 2) {
                                c += Math.abs((a[ra + x] & 255) - (b[rb + x] & 255));
                            }
                        }
                        cost[j * span + i] = c;
                        if (c < best) {
                            best = c;
                            bi = i;
                            bj = j;
                        }
                    }
                }
                if (!inside) {
                    continue;
                }
                if (best / (float) cnt > limit) {
                    f.ok[t] = 0f;
                    bad++;
                    continue;
                }
                float subX = 0f;
                float subY = 0f;
                if (bi > 0 && bi < span - 1) {
                    subX = parabola(cost[bj * span + bi - 1], cost[bj * span + bi],
                            cost[bj * span + bi + 1]);
                }
                if (bj > 0 && bj < span - 1) {
                    subY = parabola(cost[(bj - 1) * span + bi], cost[bj * span + bi],
                            cost[(bj + 1) * span + bi]);
                }
                float lx = gxi + bi - TILE_SEARCH + subX;
                float ly = gyi + bj - TILE_SEARCH + subY;
                f.dx[t] = lx * perD;
                f.dy[t] = ly * perD;
                maxDev = Math.max(maxDev, Math.max(Math.abs(lx - gx), Math.abs(ly - gy)) * perD);
            }
        }
        f.badShare = textured > 0 ? bad / (float) textured : 0f;
        f.maxDev = (int) Math.ceil(maxDev) + 1;
        return f;
    }

    /** Whole frame as luma bytes at 1/lscale, wh receives the size. */
    @Nullable
    private static byte[] lumaAt(BitmapRegionDecoder d, int fullW, int fullH, int lscale,
            int[] wh) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = lscale;
        Bitmap b = d.decodeRegion(new Rect(0, 0, fullW, fullH), o);
        if (b == null) {
            return null;
        }
        int w = b.getWidth();
        int h = b.getHeight();
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        b.recycle();
        byte[] out = new byte[w * h];
        for (int i = 0; i < px.length; i++) {
            out[i] = (byte) luma(px[i]);
        }
        wh[0] = w;
        wh[1] = h;
        return out;
    }

    /**
     * Noise sigma of a luma plane from the median absolute deviation of
     * pixel minus local mean, which ignores edges and texture.
     */
    static float noiseSigma(byte[] l, int w, int h) {
        int[] hist = new int[256];
        long n = 0;
        for (int y = 1; y < h - 1; y += 2) {
            for (int x = 1; x < w - 1; x += 2) {
                int i = y * w + x;
                int c = l[i] & 255;
                int m = ((l[i - 1] & 255) + (l[i + 1] & 255) + (l[i - w] & 255)
                        + (l[i + w] & 255)) >> 2;
                hist[Math.min(255, Math.abs(c - m))]++;
                n++;
            }
        }
        long half = n / 2;
        long acc = 0;
        int med = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= half) {
                med = i;
                break;
            }
        }
        // c - mean(4 neighbours) has sigma*sqrt(1.25); MAD -> sigma is x1.4826
        return Math.max(0.5f, med * 1.4826f / 1.118f);
    }

    /** Bilinear sample at decoded-space (u, v); false when outside the region. */
    private static boolean sample(int[] p, int w, int top, int h, float u, float v, int[] rgb) {
        float lv = v - top;
        if (u < 0f || lv < 0f || u > w - 1 || lv > h - 1) {
            if (u < -0.5f || u > w - 0.5f || lv < -0.5f || lv > h - 0.5f) {
                return false;
            }
            u = Math.max(0f, Math.min(w - 1, u));
            lv = Math.max(0f, Math.min(h - 1, lv));
        }
        int x0 = (int) u;
        int y0 = (int) lv;
        int x1 = Math.min(w - 1, x0 + 1);
        int y1 = Math.min(h - 1, y0 + 1);
        float fx = u - x0;
        float fy = lv - y0;
        int c00 = p[y0 * w + x0];
        int c10 = p[y0 * w + x1];
        int c01 = p[y1 * w + x0];
        int c11 = p[y1 * w + x1];
        float w00 = (1 - fx) * (1 - fy);
        float w10 = fx * (1 - fy);
        float w01 = (1 - fx) * fy;
        float w11 = fx * fy;
        rgb[0] = Math.round(w00 * ((c00 >> 16) & 255) + w10 * ((c10 >> 16) & 255)
                + w01 * ((c01 >> 16) & 255) + w11 * ((c11 >> 16) & 255));
        rgb[1] = Math.round(w00 * ((c00 >> 8) & 255) + w10 * ((c10 >> 8) & 255)
                + w01 * ((c01 >> 8) & 255) + w11 * ((c11 >> 8) & 255));
        rgb[2] = Math.round(w00 * (c00 & 255) + w10 * (c10 & 255)
                + w01 * (c01 & 255) + w11 * (c11 & 255));
        return true;
    }

    // ---- alignment ------------------------------------------------------

    private static int thumbW(byte[] jpeg) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        o.inSampleSize = THUMB;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        return Math.max(1, o.outWidth);
    }

    @Nullable
    private static int[] thumbLuma(byte[] jpeg) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = THUMB;
        Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        if (b == null) {
            return null;
        }
        int[] px = new int[b.getWidth() * b.getHeight()];
        b.getPixels(px, 0, b.getWidth(), 0, 0, b.getWidth(), b.getHeight());
        b.recycle();
        for (int i = 0; i < px.length; i++) {
            px[i] = luma(px[i]);
        }
        return px;
    }

    /** Integer thumbnail shift (frame = base + shift) by a sum of |diff| search. */
    static int[] coarseShift(int[] a, int[] b, int w, int h) {
        int m = COARSE_RANGE;
        long best = Long.MAX_VALUE;
        int bx = 0;
        int by = 0;
        for (int oy = -m; oy <= m; oy++) {
            for (int ox = -m; ox <= m; ox++) {
                long cost = 0;
                for (int y = m; y < h - m; y += 2) {
                    int ra = y * w;
                    int rb = (y + oy) * w + ox;
                    for (int x = m; x < w - m; x += 2) {
                        cost += Math.abs(a[ra + x] - b[rb + x]);
                    }
                }
                // hand shake between burst frames is small; on repeating
                // texture (tiles, fences, fabric) prefer the nearest match
                cost = Math.round(cost * (1.0 + 0.01 * (Math.abs(ox) + Math.abs(oy))));
                if (cost < best) {
                    best = cost;
                    bx = ox;
                    by = oy;
                }
            }
        }
        return new int[]{bx, by};
    }

    /**
     * Refines a coarse full-res shift on a centre tile at full resolution,
     * then fits a parabola through the cost around the minimum for the
     * fractional part. Null when even the best match is poor.
     */
    @Nullable
    private static float[] fineShift(BitmapRegionDecoder baseDec, BitmapRegionDecoder dec,
            int w, int h, int cx, int cy) {
        // the coarse step is THUMB px, search a little more than half of it
        int range = THUMB / 2 + FINE_RANGE;
        int tile = Math.min(FINE_TILE, Math.min(w, h) / 3);
        int left = (w - tile) / 2;
        int top = (h - tile) / 2;
        int fx = left + cx - range;
        int fy = top + cy - range;
        int padded = tile + 2 * range;
        if (fx < 0 || fy < 0 || fx + padded > w || fy + padded > h) {
            return new float[]{cx, cy, 0f};
        }
        int[] a = regionLuma(baseDec, new Rect(left, top, left + tile, top + tile));
        int[] b = regionLuma(dec, new Rect(fx, fy, fx + padded, fy + padded));
        if (a == null || b == null) {
            return new float[]{cx, cy, 0f};
        }
        int span = 2 * range + 1;
        long[] cost = new long[span * span];
        long best = Long.MAX_VALUE;
        int bi = 0;
        int bj = 0;
        int samples = 0;
        for (int j = 0; j < span; j++) {
            for (int i = 0; i < span; i++) {
                long c = 0;
                int cnt = 0;
                for (int y = 0; y < tile; y += 2) {
                    int ra = y * tile;
                    int rb = (y + j) * padded + i;
                    for (int x = 0; x < tile; x += 2) {
                        c += Math.abs(a[ra + x] - b[rb + x]);
                        cnt++;
                    }
                }
                cost[j * span + i] = c;
                samples = cnt;
                if (c < best) {
                    best = c;
                    bi = i;
                    bj = j;
                }
            }
        }
        float residual = samples > 0 ? best / (float) samples : 0f;
        if (residual > MAX_ALIGN_ERROR) {
            return null;
        }
        float subX = 0f;
        float subY = 0f;
        if (bi > 0 && bi < span - 1) {
            subX = parabola(cost[bj * span + bi - 1], cost[bj * span + bi],
                    cost[bj * span + bi + 1]);
        }
        if (bj > 0 && bj < span - 1) {
            subY = parabola(cost[(bj - 1) * span + bi], cost[bj * span + bi],
                    cost[(bj + 1) * span + bi]);
        }
        return new float[]{cx + (bi - range) + subX, cy + (bj - range) + subY, residual};
    }

    /** Vertex offset (-0.5..0.5) of the parabola through three costs. */
    static float parabola(long l, long c, long r) {
        double den = l - 2.0 * c + r;
        if (den <= 0) {
            return 0f;
        }
        double off = 0.5 * (l - r) / den;
        return (float) Math.max(-0.5, Math.min(0.5, off));
    }

    @Nullable
    private static int[] regionLuma(BitmapRegionDecoder d, Rect r) {
        Bitmap b = d.decodeRegion(r, null);
        if (b == null) {
            return null;
        }
        int[] px = new int[b.getWidth() * b.getHeight()];
        b.getPixels(px, 0, b.getWidth(), 0, 0, b.getWidth(), b.getHeight());
        b.recycle();
        for (int i = 0; i < px.length; i++) {
            px[i] = luma(px[i]);
        }
        return px;
    }

    private static int luma(int c) {
        return (((c >> 16) & 255) * 77 + ((c >> 8) & 255) * 150 + (c & 255) * 29) >> 8;
    }
}
