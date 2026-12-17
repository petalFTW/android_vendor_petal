/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.Nullable;

import org.petalos.cam.capture.raw.DngFile;

/**
 * Turns a merged raw mosaic into a photo, using only the sensor's own
 * calibration from the DNG and the viewfinder frame as a brightness
 * reference:
 *
 *  1. Lens shading: the DNG's per-channel gain maps undo vignetting and
 *     colour shading.
 *  2. White balance from the as-shot neutral (the same AWB the camera used).
 *     Clipped highlights are held at white so they never go magenta.
 *  3. Demosaic with Malvar-He-Cutler gradient-corrected interpolation: sharp
 *     and free of the zipper/maze artefacts of plain bilinear.
 *  4. Colour: the sensor's forward matrices (blended between its two
 *     calibration illuminants by how close the as-shot neutral is to each)
 *     take white-balanced camera RGB to XYZ D50, then a Bradford-adapted
 *     matrix to linear sRGB. That's the colour science the sensor maker
 *     measured.
 *  5. Tone: exposure is matched to the viewfinder (what you saw), then a
 *     filmic shoulder rolls highlights off on max-RGB (hues hold), then the
 *     sRGB curve. A final gentle histogram match to the viewfinder keeps
 *     the contrast you saw.
 */
public final class RawRender {

    private static final String TAG = "PetalCamRender";
    private static final int CHUNK = 32;

    // XYZ (D50) -> linear sRGB (D65), Bradford adapted
    private static final float[] XYZ50_TO_SRGB = {
            3.1338561f, -1.6168667f, -0.4906146f,
            -0.9787684f, 1.9161415f, 0.0334540f,
            0.0719453f, -0.2289914f, 1.4052427f};

    private static final float[] TO_LIN = new float[256];
    private static final byte[] TO_SRGB = new byte[4096];

    static {
        for (int i = 0; i < 256; i++) {
            float c = i / 255f;
            TO_LIN[i] = c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055f) / 1.055f, 2.4);
        }
        for (int i = 0; i < 4096; i++) {
            float l = i / 4095f;
            float c = l <= 0.0031308f ? l * 12.92f : (float) (1.055 * Math.pow(l, 1 / 2.4) - 0.055);
            TO_SRGB[i] = (byte) Math.round(Math.max(0f, Math.min(1f, c)) * 255f);
        }
    }

    private RawRender() {
    }

    /**
     * @param planes  merged mosaic from RawBurst
     * @param meta    the base frame (calibration)
     * @param preview the viewfinder frame at the shutter, or null
     */
    /** Above this many raw pixels, each 2x2 CFA block becomes one output pixel. */
    public static final long SUPERPIXEL_ABOVE = 20_000_000L;

    public static Bitmap render(RawBurst.Planes planes, DngFile meta, @Nullable Bitmap preview) {
        if ((long) planes.qw * planes.qh * 4 > SUPERPIXEL_ABOVE) {
            return renderSuperpixel(planes, meta, preview);
        }
        long t0 = android.os.SystemClock.uptimeMillis();
        final int W = planes.qw * 2;
        final int H = planes.qh * 2;
        final int qw = planes.qw;

        // ---- 1/2. shaded, white-balanced mosaic (float, full res)
        final float[] wb = new float[4];
        for (int p = 0; p < 4; p++) {
            int ch = meta.cfa[p];
            wb[p] = 1f / Math.max(1e-3f, meta.neutral[ch]);
        }
        final float[] mos = new float[W * H];
        final DngFile.GainMap[] maps = meta.gainMaps;
        final float[][] pl = planes.p;
        Parallel.rows(H, CHUNK, (y0, y1) -> {
            for (int y = y0; y < y1; y++) {
                double rv = (y + 0.5) / H;
                int qy = y >> 1;
                for (int x = 0; x < W; x++) {
                    int p = DngFile.pos(x, y);
                    float v = pl[p][qy * qw + (x >> 1)];
                    float shade = maps != null ? maps[p].at(rv, (x + 0.5) / W) : 1f;
                    // after white balance every channel shares one ceiling, the
                    // point where the sensor clips: a channel boosted by WB past it
                    // (red/blue near white) stops there instead of tinting
                    // clipped highlights magenta
                    float ceiling = shade;
                    float m = Math.max(0f, v) * shade * wb[p];
                    mos[y * W + x] = Math.min(m, ceiling);
                }
            }
        });
        planes.p = null;

        // ---- 4. colour matrix (camera WB'd RGB -> linear sRGB)
        final float[] cam2srgb = mul(XYZ50_TO_SRGB, cameraToXyz(meta));
        // ---- 5a. exposure from the viewfinder
        float exposure = matchExposure(mos, W, H, meta, cam2srgb, preview);
        Log.i(TAG, "exposure x" + exposure);

        // ---- 3/4/5. demosaic + colour + tone, straight into the bitmap
        final Bitmap out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        final int[] cfa = meta.cfa;
        final float ex = exposure;
        Parallel.rows(H, CHUNK, (y0, y1) -> {
            int[] row = new int[W];
            float[] rgb = new float[3];
            for (int y = y0; y < y1; y++) {
                for (int x = 0; x < W; x++) {
                    demosaic(mos, W, H, x, y, cfa, rgb);
                    float r = rgb[0];
                    float g = rgb[1];
                    float b = rgb[2];
                    float sr = (cam2srgb[0] * r + cam2srgb[1] * g + cam2srgb[2] * b) * ex;
                    float sg = (cam2srgb[3] * r + cam2srgb[4] * g + cam2srgb[5] * b) * ex;
                    float sb = (cam2srgb[6] * r + cam2srgb[7] * g + cam2srgb[8] * b) * ex;
                    sr = Math.max(0f, sr);
                    sg = Math.max(0f, sg);
                    sb = Math.max(0f, sb);
                    // filmic shoulder on the brightest channel, hue-preserving
                    float mx = Math.max(sr, Math.max(sg, sb));
                    if (mx > KNEE) {
                        float k = rolloff(mx) / mx;
                        sr *= k;
                        sg *= k;
                        sb *= k;
                    }
                    row[x] = 0xFF000000 | (enc(sr) << 16) | (enc(sg) << 8) | enc(sb);
                }
                synchronized (out) {
                    out.setPixels(row, 0, W, 0, y, W, 1);
                }
            }
        });
        // ---- 5b. keep the contrast you saw
        if (preview != null) {
            matchContrast(out, preview);
        }
        Log.i(TAG, "rendered " + W + "x" + H + " in "
                + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
        return out;
    }

    /**
     * Big sensors (a 50 MP quad-Bayer RAW): every 2x2 CFA block is already a
     * full R, G, G, B sample set, so it becomes one RGB pixel directly. That
     * gives 12.5 MP from 50 MP with no interpolation at all: fast, clean and
     * a fraction of the memory of a full-size demosaic.
     */
    private static Bitmap renderSuperpixel(RawBurst.Planes planes, DngFile meta,
            @Nullable Bitmap preview) {
        long t0 = android.os.SystemClock.uptimeMillis();
        final int qw = planes.qw;
        final int qh = planes.qh;
        final float[][] pl = planes.p;
        final int[] cfa = meta.cfa;
        final float[] wb = new float[4];
        for (int p = 0; p < 4; p++) {
            wb[p] = 1f / Math.max(1e-3f, meta.neutral[cfa[p]]);
        }
        final DngFile.GainMap[] maps = meta.gainMaps;
        final float[] cam2srgb = mul(XYZ50_TO_SRGB, cameraToXyz(meta));
        // camera RGB per quad, white-balanced and shading-corrected, into a
        // compact interleaved buffer (3 floats per output pixel)
        final float[] rgbBuf = new float[qw * qh * 3];
        Parallel.rows(qh, CHUNK, (y0, y1) -> {
            float[] c = new float[3];
            int[] n = new int[3];
            for (int qy = y0; qy < y1; qy++) {
                double rv = (qy + 0.5) / qh;
                for (int qx = 0; qx < qw; qx++) {
                    int i = qy * qw + qx;
                    c[0] = c[1] = c[2] = 0f;
                    n[0] = n[1] = n[2] = 0;
                    double rh = (qx + 0.5) / qw;
                    for (int p = 0; p < 4; p++) {
                        float shade = maps != null ? maps[p].at(rv, rh) : 1f;
                        float v = Math.max(0f, pl[p][i]) * shade * wb[p];
                        int ch = cfa[p];
                        c[ch] += Math.min(v, shade);
                        n[ch]++;
                    }
                    int o = i * 3;
                    rgbBuf[o] = c[0] / Math.max(1, n[0]);
                    rgbBuf[o + 1] = c[1] / Math.max(1, n[1]);
                    rgbBuf[o + 2] = c[2] / Math.max(1, n[2]);
                }
            }
        });
        planes.p = null;
        float exposure = matchExposureRgb(rgbBuf, cam2srgb, preview);
        final Bitmap out = Bitmap.createBitmap(qw, qh, Bitmap.Config.ARGB_8888);
        final float ex = exposure;
        Parallel.rows(qh, CHUNK, (y0, y1) -> {
            int[] row = new int[qw];
            for (int y = y0; y < y1; y++) {
                for (int x = 0; x < qw; x++) {
                    int o = (y * qw + x) * 3;
                    float r = rgbBuf[o];
                    float g = rgbBuf[o + 1];
                    float b = rgbBuf[o + 2];
                    float sr = Math.max(0f, (cam2srgb[0] * r + cam2srgb[1] * g + cam2srgb[2] * b) * ex);
                    float sg = Math.max(0f, (cam2srgb[3] * r + cam2srgb[4] * g + cam2srgb[5] * b) * ex);
                    float sb = Math.max(0f, (cam2srgb[6] * r + cam2srgb[7] * g + cam2srgb[8] * b) * ex);
                    float mx = Math.max(sr, Math.max(sg, sb));
                    if (mx > KNEE) {
                        float k = rolloff(mx) / mx;
                        sr *= k;
                        sg *= k;
                        sb *= k;
                    }
                    row[x] = 0xFF000000 | (enc(sr) << 16) | (enc(sg) << 8) | enc(sb);
                }
                synchronized (out) {
                    out.setPixels(row, 0, qw, 0, y, qw, 1);
                }
            }
        });
        if (preview != null) {
            matchContrast(out, preview);
        }
        Log.i(TAG, "superpixel render " + qw + "x" + qh + " in "
                + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
        return out;
    }

    private static float matchExposureRgb(float[] rgb, float[] m, @Nullable Bitmap preview) {
        int px = rgb.length / 3;
        int step = Math.max(1, px / 200_000);
        float[] ys = new float[px / step + 1];
        int n = 0;
        for (int i = 0; i < px; i += step) {
            int o = i * 3;
            float r = rgb[o];
            float g = rgb[o + 1];
            float b = rgb[o + 2];
            float sr = m[0] * r + m[1] * g + m[2] * b;
            float sg = m[3] * r + m[4] * g + m[5] * b;
            float sb = m[6] * r + m[7] * g + m[8] * b;
            ys[n++] = Math.max(0f, 0.2126f * sr + 0.7152f * sg + 0.0722f * sb);
        }
        float med = quantile(ys, n, 0.5f);
        float target = preview != null ? previewMedianLinear(preview) : 0.18f;
        float e = med > 1e-5f ? target / med : 1f;
        float p99 = quantile(ys, n, 0.995f);
        if (p99 > 1e-5f) {
            e = Math.min(e, 2.5f / p99);
        }
        return Math.max(0.25f, Math.min(16f, e));
    }

    // ---- demosaic: Malvar-He-Cutler 5x5 -----------------------------------

    private static float at(float[] m, int w, int h, int x, int y) {
        // mirror at the border keeps the CFA phase
        if (x < 0) x = -x;
        if (y < 0) y = -y;
        if (x >= w) x = 2 * w - 2 - x;
        if (y >= h) y = 2 * h - 2 - y;
        return m[y * w + x];
    }

    static void demosaic(float[] m, int w, int h, int x, int y, int[] cfa, float[] rgb) {
        int p = DngFile.pos(x, y);
        int c = cfa[p];
        float C, n1, s1, w1, e1, n2, s2, w2, e2, nw, ne, sw, se;
        if (x >= 2 && y >= 2 && x < w - 2 && y < h - 2) {
            // interior: plain indexing, no border mirroring (all but a 2 px frame)
            int i = y * w + x;
            C = m[i];
            n1 = m[i - w];
            s1 = m[i + w];
            w1 = m[i - 1];
            e1 = m[i + 1];
            n2 = m[i - 2 * w];
            s2 = m[i + 2 * w];
            w2 = m[i - 2];
            e2 = m[i + 2];
            nw = m[i - w - 1];
            ne = m[i - w + 1];
            sw = m[i + w - 1];
            se = m[i + w + 1];
        } else {
            C = at(m, w, h, x, y);
            n1 = at(m, w, h, x, y - 1);
            s1 = at(m, w, h, x, y + 1);
            w1 = at(m, w, h, x - 1, y);
            e1 = at(m, w, h, x + 1, y);
            n2 = at(m, w, h, x, y - 2);
            s2 = at(m, w, h, x, y + 2);
            w2 = at(m, w, h, x - 2, y);
            e2 = at(m, w, h, x + 2, y);
            nw = at(m, w, h, x - 1, y - 1);
            ne = at(m, w, h, x + 1, y - 1);
            sw = at(m, w, h, x - 1, y + 1);
            se = at(m, w, h, x + 1, y + 1);
        }
        if (c == 1) {
            // green site: which neighbours are red?
            int rowColour = cfa[DngFile.pos(x + 1, y)]; // horizontal neighbour colour
            float horiz = (5 * C + 4 * (w1 + e1) - (w2 + e2) - (nw + ne + sw + se)
                    + 0.5f * (n2 + s2)) / 8f;
            float vert = (5 * C + 4 * (n1 + s1) - (n2 + s2) - (nw + ne + sw + se)
                    + 0.5f * (w2 + e2)) / 8f;
            rgb[1] = C;
            if (rowColour == 0) {
                rgb[0] = horiz;
                rgb[2] = vert;
            } else {
                rgb[2] = horiz;
                rgb[0] = vert;
            }
        } else {
            float g = (4 * C + 2 * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) / 8f;
            float other = (6 * C + 2 * (nw + ne + sw + se) - 1.5f * (n2 + s2 + w2 + e2)) / 8f;
            rgb[1] = g;
            if (c == 0) {
                rgb[0] = C;
                rgb[2] = other;
            } else {
                rgb[2] = C;
                rgb[0] = other;
            }
        }
    }

    // ---- colour ---------------------------------------------------------

    /** White-balanced camera RGB -> XYZ D50, from the DNG's calibration. */
    static float[] cameraToXyz(DngFile d) {
        float t = illuminantBlend(d);
        float[] fm = blend(d.forwardMatrix1, d.forwardMatrix2, t);
        if (fm != null && fm.length == 9) {
            return fm;
        }
        // no forward matrix: invert the colour matrix and scale white to D50
        float[] cm = blend(d.colorMatrix1, d.colorMatrix2, t);
        if (cm == null || cm.length != 9) {
            // nothing usable: treat camera RGB as sRGB-ish
            return mul(inv(XYZ50_TO_SRGB), new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1});
        }
        float[] m = inv(cm);
        // columns scaled so the neutral (1,1,1 after WB) lands on D50 white
        float[] n = d.neutral;
        float[] wx = {m[0] * n[0] + m[1] * n[1] + m[2] * n[2],
                m[3] * n[0] + m[4] * n[1] + m[5] * n[2],
                m[6] * n[0] + m[7] * n[1] + m[8] * n[2]};
        float k = 1f / Math.max(1e-6f, wx[1]);
        float[] out = new float[9];
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                out[r * 3 + c] = m[r * 3 + c] * n[c] * k;
            }
        }
        return out;
    }

    /**
     * 0 = illuminant 1, 1 = illuminant 2: where the as-shot neutral sits
     * between the two calibration illuminants' neutrals.
     */
    private static float illuminantBlend(DngFile d) {
        if (d.colorMatrix1 == null || d.colorMatrix2 == null) {
            return 0f;
        }
        float[] n1 = neutralFor(d.colorMatrix1, d.illuminant1);
        float[] n2 = neutralFor(d.colorMatrix2, d.illuminant2);
        float[] a = d.neutral;
        // compare red/blue balance in log space
        double r1 = Math.log(n1[0] / n1[2]);
        double r2 = Math.log(n2[0] / n2[2]);
        double ra = Math.log(a[0] / a[2]);
        if (Math.abs(r2 - r1) < 1e-6) {
            return 0f;
        }
        return (float) Math.max(0, Math.min(1, (ra - r1) / (r2 - r1)));
    }

    private static float[] neutralFor(float[] cm, int illuminant) {
        float[] xyz = illuminantXyz(illuminant);
        float[] n = {cm[0] * xyz[0] + cm[1] * xyz[1] + cm[2] * xyz[2],
                cm[3] * xyz[0] + cm[4] * xyz[1] + cm[5] * xyz[2],
                cm[6] * xyz[0] + cm[7] * xyz[1] + cm[8] * xyz[2]};
        float g = Math.max(1e-6f, n[1]);
        return new float[]{Math.max(1e-4f, n[0] / g), 1f, Math.max(1e-4f, n[2] / g)};
    }

    private static float[] illuminantXyz(int ill) {
        switch (ill) {
            case 17: // Standard A
            case 3:  // tungsten
                return new float[]{1.0985f, 1f, 0.3558f};
            case 20: // D55
                return new float[]{0.9568f, 1f, 0.9215f};
            case 22: // D75
                return new float[]{0.9497f, 1f, 1.2264f};
            case 23: // D50
                return new float[]{0.9642f, 1f, 0.8251f};
            case 2:  // fluorescent
            case 14: case 15:
                return new float[]{0.9918f, 1f, 0.6739f};
            default: // D65
                return new float[]{0.9504f, 1f, 1.0888f};
        }
    }

    @Nullable
    private static float[] blend(@Nullable float[] a, @Nullable float[] b, float t) {
        if (a == null) return b;
        if (b == null || a.length != b.length) return a;
        float[] o = new float[a.length];
        for (int i = 0; i < a.length; i++) {
            o[i] = a[i] * (1 - t) + b[i] * t;
        }
        return o;
    }

    private static float[] mul(float[] a, float[] b) {
        float[] o = new float[9];
        for (int r = 0; r < 3; r++) {
            for (int c = 0; c < 3; c++) {
                o[r * 3 + c] = a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c];
            }
        }
        return o;
    }

    private static float[] inv(float[] m) {
        float a = m[0], b = m[1], c = m[2], d = m[3], e = m[4], f = m[5], g = m[6], h = m[7],
                i = m[8];
        float A = e * i - f * h, B = -(d * i - f * g), C = d * h - e * g;
        float det = a * A + b * B + c * C;
        if (Math.abs(det) < 1e-9f) {
            return new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1};
        }
        float k = 1f / det;
        return new float[]{A * k, -(b * i - c * h) * k, (b * f - c * e) * k,
                B * k, (a * i - c * g) * k, -(a * f - c * d) * k,
                C * k, -(a * h - b * g) * k, (a * e - b * d) * k};
    }

    // ---- tone -----------------------------------------------------------

    private static final float KNEE = 0.6f;

    static float rolloff(float x) {
        if (x <= KNEE) {
            return x;
        }
        float span = 1f - KNEE;
        return KNEE + span * (1f - (float) Math.exp(-(x - KNEE) / span));
    }

    private static int enc(float lin) {
        int i = (int) (Math.max(0f, Math.min(1f, lin)) * 4095f + 0.5f);
        return TO_SRGB[i] & 255;
    }

    /**
     * Exposure so the render's median brightness matches the viewfinder's,
     * i.e. what the camera's auto exposure and tone curve showed you. Without
     * a viewfinder frame, mid-grey lands at 0.18.
     */
    private static float matchExposure(float[] mos, int w, int h, DngFile meta, float[] m,
            @Nullable Bitmap preview) {
        // render luma on a sparse grid (2x2 quads -> one RGB, cheap)
        int step = Math.max(2, (int) Math.sqrt((double) w * h / 200_000.0)) & ~1;
        float[] ys = new float[(w / step + 1) * (h / step + 1)];
        int n = 0;
        int[] cfa = meta.cfa;
        for (int y = 0; y + 1 < h; y += step) {
            for (int x = 0; x + 1 < w; x += step) {
                float[] c = new float[3];
                int[] cnt = new int[3];
                for (int j = 0; j < 2; j++) {
                    for (int i = 0; i < 2; i++) {
                        int ch = cfa[DngFile.pos(x + i, y + j)];
                        c[ch] += mos[(y + j) * w + x + i];
                        cnt[ch]++;
                    }
                }
                for (int k = 0; k < 3; k++) {
                    c[k] /= Math.max(1, cnt[k]);
                }
                float sr = m[0] * c[0] + m[1] * c[1] + m[2] * c[2];
                float sg = m[3] * c[0] + m[4] * c[1] + m[5] * c[2];
                float sb = m[6] * c[0] + m[7] * c[1] + m[8] * c[2];
                ys[n++] = Math.max(0f, 0.2126f * sr + 0.7152f * sg + 0.0722f * sb);
            }
        }
        float med = quantile(ys, n, 0.5f);
        float target = 0.18f;
        if (preview != null) {
            target = previewMedianLinear(preview);
        }
        float e = med > 1e-5f ? target / med : 1f;
        // the highlights must not be pushed far past white to get there
        float p99 = quantile(ys, n, 0.995f);
        if (p99 > 1e-5f) {
            e = Math.min(e, 2.5f / p99);
        }
        return Math.max(0.25f, Math.min(16f, e));
    }

    private static float previewMedianLinear(Bitmap p) {
        int w = p.getWidth();
        int h = p.getHeight();
        int[] px = new int[w * h];
        p.getPixels(px, 0, w, 0, 0, w, h);
        float[] ys = new float[px.length];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            ys[i] = 0.2126f * TO_LIN[(c >> 16) & 255] + 0.7152f * TO_LIN[(c >> 8) & 255]
                    + 0.0722f * TO_LIN[c & 255];
        }
        return Math.max(0.002f, quantile(ys, ys.length, 0.5f));
    }

    private static float quantile(float[] a, int n, float q) {
        if (n <= 0) {
            return 0f;
        }
        float[] c = java.util.Arrays.copyOf(a, n);
        java.util.Arrays.sort(c);
        return c[Math.min(n - 1, Math.max(0, (int) (q * (n - 1))))];
    }

    /**
     * A gentle luma histogram match to the viewfinder: the photo keeps the
     * contrast you saw. Smoothed and slope-limited so it can't posterise or
     * amplify noise, and blended 60% so our own rendering still shows.
     */
    private static void matchContrast(Bitmap out, Bitmap ref) {
        int[] hr = lumaHist(ref, 1);
        int step = Math.max(1, (int) Math.sqrt((double) out.getWidth() * out.getHeight() / 300_000.0));
        int[] ho = lumaHist(out, step);
        double[] cr = cdf(hr);
        double[] co = cdf(ho);
        float[] map = new float[256];
        int j = 0;
        for (int v = 0; v < 256; v++) {
            while (j < 255 && cr[j] < co[v]) {
                j++;
            }
            map[v] = j;
        }
        // smooth, limit slope to [0.6, 1.8], blend with identity
        float[] sm = new float[256];
        for (int v = 0; v < 256; v++) {
            float s = 0;
            int c = 0;
            for (int k = -6; k <= 6; k++) {
                int i = v + k;
                if (i >= 0 && i < 256) {
                    s += map[i];
                    c++;
                }
            }
            sm[v] = s / c;
        }
        float[] lut = new float[256];
        lut[0] = 0;
        for (int v = 1; v < 256; v++) {
            float d = sm[v] - sm[v - 1];
            d = Math.max(0.6f, Math.min(1.8f, d));
            lut[v] = lut[v - 1] + d;
        }
        // re-anchor so the midpoint lands where the match wants it
        float off = sm[128] - lut[128];
        final float[] ratio = new float[256];
        for (int v = 1; v < 256; v++) {
            float t = Math.max(0f, Math.min(255f, lut[v] + off * Math.min(1f, v / 64f)));
            float target = 0.4f * v + 0.6f * t;
            ratio[v] = target / v;
        }
        final int w = out.getWidth();
        Parallel.rows(out.getHeight(), 64, (y0, y1) -> {
            int[] row = new int[w];
            for (int y = y0; y < y1; y++) {
                synchronized (out) {
                    out.getPixels(row, 0, w, 0, y, w, 1);
                }
                for (int x = 0; x < w; x++) {
                    int c = row[x];
                    int r = (c >> 16) & 255;
                    int g = (c >> 8) & 255;
                    int b = c & 255;
                    int l = (r * 77 + g * 150 + b * 29) >> 8;
                    if (l == 0) continue;
                    float k = ratio[l];
                    int mx = Math.max(r, Math.max(g, b));
                    if (mx * k > 255f) {
                        k = 255f / mx;
                    }
                    row[x] = (c & 0xFF000000) | (Math.round(r * k) << 16)
                            | (Math.round(g * k) << 8) | Math.round(b * k);
                }
                synchronized (out) {
                    out.setPixels(row, 0, w, 0, y, w, 1);
                }
            }
        });
    }

    private static int[] lumaHist(Bitmap b, int step) {
        int w = b.getWidth();
        int h = b.getHeight();
        int[] hist = new int[256];
        int[] row = new int[w];
        for (int y = 0; y < h; y += step) {
            b.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x += step) {
                int c = row[x];
                hist[(((c >> 16) & 255) * 77 + ((c >> 8) & 255) * 150 + (c & 255) * 29) >> 8]++;
            }
        }
        return hist;
    }

    private static double[] cdf(int[] h) {
        double[] c = new double[256];
        double tot = 0;
        for (int v : h) tot += v;
        double acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += h[i];
            c[i] = acc / Math.max(1, tot);
        }
        return c;
    }
}
