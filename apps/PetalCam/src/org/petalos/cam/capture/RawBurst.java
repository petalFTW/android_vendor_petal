/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import android.util.Log;

import org.petalos.cam.capture.raw.DngFile;

import java.util.List;

/**
 * HDR+-style merge on raw sensor data.
 *
 * The frames are merged before any demosaicing, denoising, sharpening or
 * tone mapping has touched them, which is the whole point: noise there is
 * still simple sensor noise with a known profile (variance = S*x + O, from
 * the DNG), so it can be averaged away cleanly. JPEG-side noise has already
 * been smeared into blotches and sharpened into grit.
 *
 *  - Alignment works on a "quad luma" plane (each 2x2 CFA block averaged,
 *    so half resolution), first globally (coarse on 1/8 thumbnails, then a
 *    sub-pixel tile match), then per 32 px patch, reusing BurstMerger's
 *    proven code.
 *  - Merging works per CFA channel on the quad grid: each frame's channel is
 *    resampled at its patch shift and added only where it agrees with the
 *    running result within 3 sigma of the sensor's own noise model. Moving
 *    things are dropped, not blended.
 *
 * Output: the merged mosaic as four channel planes on the quad grid.
 */
public final class RawBurst {

    private static final String TAG = "PetalCamRawMerge";
    private static final int CHUNK = 32;

    /** Merged result: mean normalised value per CFA position, on the quad grid. */
    public static final class Planes {
        public int qw;
        public int qh;
        public float[][] p = new float[4][];
        public int frames;
    }

    private RawBurst() {
    }

    /** Index of the frame with the most centre detail, judged on raw quad luma. */
    public static int sharpest(List<DngFile> frames) {
        int best = 0;
        double bestScore = -1;
        for (int i = 0; i < frames.size(); i++) {
            DngFile d = frames.get(i);
            int qw = d.width / 2;
            int qh = d.height / 2;
            double sum=0, noise=0;
            int n=0;
            // Estimate noise from mixed differences, insensitive to straight edges.
            for(int y=2;y<qh-2;y+=7) for(int x=2;x<qw-2;x+=7){
                double cross=quad(d,x,y)-quad(d,x+1,y)-quad(d,x,y+1)+quad(d,x+1,y+1);
                noise+=Math.min(0.025,Math.abs(cross));
                n++;
            }
            double sigma=0.627*noise/Math.max(1,n);
            n=0;
            for(int y=2;y<qh-2;y+=3) for(int x=2;x<qw-2;x+=3){
                double c=quad(d,x,y);
                double dx=quad(d,x+1,y)-quad(d,x-1,y);
                double dy=quad(d,x,y+1)-quad(d,x,y-1);
                double wideX=quad(d,x+2,y)-quad(d,x-2,y);
                double wideY=quad(d,x,y+2)-quad(d,x,y-2);
                double energy=Math.max(0.0,dx*wideX+dy*wideY-12*sigma*sigma);
                if(c<0.98) sum+=Math.min(0.04,energy);
                n++;
            }
            double score=sum/(Math.max(1,n)*(1+80*sigma));
            if (score > bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }

    private static float quad(DngFile d, int qx, int qy) {
        int x = qx * 2;
        int y = qy * 2;
        return 0.25f * (d.norm(x, y) + d.norm(x + 1, y) + d.norm(x, y + 1) + d.norm(x + 1, y + 1));
    }

    public static Planes merge(List<DngFile> frames, int base) {
        long t0 = android.os.SystemClock.uptimeMillis();
        DngFile b = frames.get(base);
        final int qw = b.width / 2;
        final int qh = b.height / 2;
        final int nq = qw * qh;
        final float[][] sum = new float[4][nq];
        final byte[] cnt = new byte[nq];

        // base frame seeds the sums (bulk row reads)
        final float[] bs = new float[4];
        final float[] bk = new float[4];
        for (int c = 0; c < 4; c++) {
            bs[c] = b.scale(c);
            bk[c] = b.black[c];
        }
        Parallel.rows(qh, CHUNK, (y0, y1) -> {
            int W = b.width;
            short[] band = new short[W * 2 * (y1 - y0)];
            b.rows(y0 * 2, 2 * (y1 - y0), band);
            for (int qy = y0; qy < y1; qy++) {
                int r0 = (qy - y0) * 2 * W;
                int r1 = r0 + W;
                for (int qx = 0; qx < qw; qx++) {
                    int i = qy * qw + qx;
                    int x = qx * 2;
                    sum[0][i] = ((band[r0 + x] & 0xFFFF) - bk[0]) * bs[0];
                    sum[1][i] = ((band[r0 + x + 1] & 0xFFFF) - bk[1]) * bs[1];
                    sum[2][i] = ((band[r1 + x] & 0xFFFF) - bk[2]) * bs[2];
                    sum[3][i] = ((band[r1 + x + 1] & 0xFFFF) - bk[3]) * bs[3];
                    cnt[i] = 1;
                }
            }
        });
        int merged = 1;
        if (frames.size() > 1) {
            // alignment planes: quad luma, gamma'd into bytes, same scale for all
            int ls = 1;
            while ((long) (qw / ls) * (qh / ls) > 4_000_000L) {
                ls *= 2;
            }
            final int lw = qw / ls;
            final int lh = qh / ls;
            float mean = meanQuad(b, qw, qh);
            float gain = Math.max(1f, Math.min(64f, 0.25f / Math.max(1e-4f, mean)));
            byte[] baseL = alignPlane(b, lw, lh, ls, gain);
            float sigmaL = BurstMerger.noiseSigma(baseL, lw, lh);
            int[] bt = thumb(baseL, lw, lh);
            int tw = lw / 8;
            int th = lh / 8;
            for (int k = 0; k < frames.size(); k++) {
                if (k == base) {
                    continue;
                }
                DngFile f = frames.get(k);
                if (f.width != b.width || f.height != b.height) {
                    continue;
                }
                byte[] fl = alignPlane(f, lw, lh, ls, gain);
                int[] ft = thumb(fl, lw, lh);
                int[] coarse = BurstMerger.coarseShift(bt, ft, tw, th);
                float[] g = fineShift(baseL, fl, lw, lh, coarse[0] * 8, coarse[1] * 8, 6);
                if (g == null) {
                    Log.d(TAG, "frame " + k + " dropped, moved too much");
                    continue;
                }
                BurstMerger.Flow flow = BurstMerger.localFlow(baseL, fl, lw, lh,
                        new float[]{g[0], g[1]}, 1, ls, sigmaL);
                if (flow.badShare > BurstMerger.MAX_MOVING_SHARE) {
                    Log.d(TAG, "frame " + k + " dropped, " + Math.round(flow.badShare * 100)
                            + "% of patches moved");
                    continue;
                }
                addFrame(f, flow, g[0] * ls, g[1] * ls, qw, qh, sum, cnt, b.noiseS, b.noiseO);
                merged++;
            }
        }
        Planes out = new Planes();
        out.qw = qw;
        out.qh = qh;
        out.frames = merged;
        Parallel.rows(qh, CHUNK, (y0, y1) -> {
            for (int i = y0 * qw; i < y1 * qw; i++) {
                float inv = 1f / Math.max(1, cnt[i] & 255);
                for (int c = 0; c < 4; c++) {
                    sum[c][i] *= inv;
                }
            }
        });
        out.p = sum;
        Log.i(TAG, "raw merge " + merged + "/" + frames.size() + " frames, " + b.width + "x"
                + b.height + " in " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
        return out;
    }

    private static void addFrame(DngFile f, BurstMerger.Flow flow, float gxq, float gyq,
            int qw, int qh, float[][] sum, byte[] cnt, float ns, float no) {
        final int W = f.width;
        final int H = f.height;
        final float[] fs = new float[4];
        final float[] fk = new float[4];
        for (int c = 0; c < 4; c++) {
            fs[c] = f.scale(c);
            fk[c] = f.black[c];
        }
        Parallel.rows(qh, CHUNK, (y0, y1) -> {
            // every raw row this chunk can touch, read once in bulk
            int pad = flow.maxDev + 3;
            int qTop = Math.max(0, (int) Math.floor(y0 + gyq) - pad);
            int qBot = Math.min(qh, (int) Math.ceil(y1 + gyq) + pad + 1);
            if (qBot <= qTop) {
                return;
            }
            int top = qTop * 2;
            int rowsN = Math.min(H, qBot * 2) - top;
            short[] band = new short[W * rowsN];
            f.rows(top, rowsN, band);
            float[] loc = new float[3];
            float[] v = new float[4];
            for (int qy = y0; qy < y1; qy++) {
                for (int qx = 0; qx < qw; qx++) {
                    flow.at(qx, qy, loc);
                    if (loc[2] < 0.5f) {
                        continue;
                    }
                    float sx = qx + loc[0];
                    float sy = qy + loc[1];
                    if (sx < 0 || sy < qTop || sx > qw - 1 || sy > qBot - 2) {
                        continue;
                    }
                    int x0 = (int) sx;
                    int yq0 = (int) sy;
                    int x1 = Math.min(qw - 1, x0 + 1);
                    int yq1 = Math.min(qBot - 1, yq0 + 1);
                    float fx = sx - x0;
                    float fy = sy - yq0;
                    float w00 = (1 - fx) * (1 - fy);
                    float w10 = fx * (1 - fy);
                    float w01 = (1 - fx) * fy;
                    float w11 = fx * fy;
                    int ra = (yq0 * 2 - top) * W;
                    int rb = (yq1 * 2 - top) * W;
                    int xa = x0 * 2;
                    int xb = x1 * 2;
                    for (int c = 0; c < 4; c++) {
                        int ox = c & 1;
                        int oy = (c >> 1) * W;
                        float a = (band[ra + oy + xa + ox] & 0xFFFF);
                        float bb = (band[ra + oy + xb + ox] & 0xFFFF);
                        float cc = (band[rb + oy + xa + ox] & 0xFFFF);
                        float dd = (band[rb + oy + xb + ox] & 0xFFFF);
                        v[c] = ((a * w00 + bb * w10 + cc * w01 + dd * w11) - fk[c]) * fs[c];
                    }
                    int i = qy * qw + qx;
                    int n = cnt[i] & 255;
                    // robust: agree with the running mean within the sensor noise
                    float inv = 1f / n;
                    float mq = 0.25f * (sum[0][i] + sum[1][i] + sum[2][i] + sum[3][i]) * inv;
                    float vq = 0.25f * (v[0] + v[1] + v[2] + v[3]);
                    float var = Math.max(1e-7f, ns * Math.max(0f, mq) + no);
                    float sq = (float) Math.sqrt(var * 0.25f * (1f + inv));
                    if (Math.abs(vq - mq) > 3f * sq + 0.004f) {
                        continue;
                    }
                    float lim = 4f * (float) Math.sqrt(var * (1f + inv)) + 0.006f;
                    if (Math.abs(v[0] - sum[0][i] * inv) > lim
                            || Math.abs(v[1] - sum[1][i] * inv) > lim
                            || Math.abs(v[2] - sum[2][i] * inv) > lim
                            || Math.abs(v[3] - sum[3][i] * inv) > lim) {
                        continue;
                    }
                    sum[0][i] += v[0];
                    sum[1][i] += v[1];
                    sum[2][i] += v[2];
                    sum[3][i] += v[3];
                    cnt[i] = (byte) (n + 1);
                }
            }
        });
    }

    private static float meanQuad(DngFile d, int qw, int qh) {
        double s = 0;
        long n = 0;
        for (int y = 0; y < qh; y += 8) {
            for (int x = 0; x < qw; x += 8) {
                s += quad(d, x, y);
                n++;
            }
        }
        return (float) (s / Math.max(1, n));
    }

    /** Quad luma at 1/ls of the quad grid, as gamma bytes for SAD alignment. */
    private static byte[] alignPlane(DngFile d, int lw, int lh, int ls, float gain) {
        byte[] out = new byte[lw * lh];
        final int W = d.width;
        final float[] sc = new float[4];
        final float[] bk = new float[4];
        for (int c = 0; c < 4; c++) {
            sc[c] = d.scale(c) * 0.25f;
            bk[c] = d.black[c];
        }
        Parallel.rows(lh, 32, (y0, y1) -> {
            int rowsPer = 2 * ls;
            short[] band = new short[W * rowsPer];
            for (int y = y0; y < y1; y++) {
                d.rows(y * rowsPer, rowsPer, band);
                for (int x = 0; x < lw; x++) {
                    float s = 0;
                    for (int j = 0; j < ls; j++) {
                        int r0 = (j * 2) * W;
                        int r1 = r0 + W;
                        for (int i = 0; i < ls; i++) {
                            int xx = (x * ls + i) * 2;
                            s += ((band[r0 + xx] & 0xFFFF) - bk[0]) * sc[0]
                                    + ((band[r0 + xx + 1] & 0xFFFF) - bk[1]) * sc[1]
                                    + ((band[r1 + xx] & 0xFFFF) - bk[2]) * sc[2]
                                    + ((band[r1 + xx + 1] & 0xFFFF) - bk[3]) * sc[3];
                        }
                    }
                    s /= ls * ls;
                    float g = (float) Math.sqrt(Math.max(0f, Math.min(1f, s * gain)));
                    out[y * lw + x] = (byte) Math.round(g * 255f);
                }
            }
        });
        return out;
    }

    private static int[] thumb(byte[] l, int w, int h) {
        int tw = w / 8;
        int th = h / 8;
        int[] t = new int[tw * th];
        for (int y = 0; y < th; y++) {
            for (int x = 0; x < tw; x++) {
                int s = 0;
                for (int j = 0; j < 8; j++) {
                    int r = (y * 8 + j) * w + x * 8;
                    for (int i = 0; i < 8; i++) {
                        s += l[r + i] & 255;
                    }
                }
                t[y * tw + x] = s >> 6;
            }
        }
        return t;
    }

    /** Sub-pixel global shift on a centre tile of two byte planes. */
    private static float[] fineShift(byte[] a, byte[] b, int w, int h, int cx, int cy,
            int range) {
        int tile = Math.min(256, Math.min(w, h) / 3);
        int left = (w - tile) / 2;
        int top = (h - tile) / 2;
        if (left + cx - range < 0 || top + cy - range < 0
                || left + cx + range + tile > w || top + cy + range + tile > h) {
            return new float[]{cx, cy};
        }
        int span = 2 * range + 1;
        long[] cost = new long[span * span];
        long best = Long.MAX_VALUE;
        int bi = range;
        int bj = range;
        int n = 0;
        for (int j = 0; j < span; j++) {
            for (int i = 0; i < span; i++) {
                int ox = cx + i - range;
                int oy = cy + j - range;
                long c = 0;
                int cntS = 0;
                for (int y = 0; y < tile; y += 2) {
                    int ra = (top + y) * w + left;
                    int rb = (top + y + oy) * w + left + ox;
                    for (int x = 0; x < tile; x += 2) {
                        c += Math.abs((a[ra + x] & 255) - (b[rb + x] & 255));
                        cntS++;
                    }
                }
                n = cntS;
                cost[j * span + i] = c;
                if (c < best) {
                    best = c;
                    bi = i;
                    bj = j;
                }
            }
        }
        if (n > 0 && best / (float) n > 40f) {
            return null;
        }
        float subX = bi > 0 && bi < span - 1 ? BurstMerger.parabola(cost[bj * span + bi - 1],
                cost[bj * span + bi], cost[bj * span + bi + 1]) : 0f;
        float subY = bj > 0 && bj < span - 1 ? BurstMerger.parabola(cost[(bj - 1) * span + bi],
                cost[bj * span + bi], cost[(bj + 1) * span + bi]) : 0f;
        return new float[]{cx + bi - range + subX, cy + bj - range + subY};
    }
}
