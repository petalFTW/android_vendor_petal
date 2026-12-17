/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import android.graphics.Bitmap;

/**
 * Gentle, halo-free sharpening on brightness only.
 *
 * A small-radius unsharp mask on luma, with three guards that keep it from
 * looking "phone sharpened":
 *  - tiny differences (sensor noise) are left alone,
 *  - the result is clamped to the 3x3 neighbourhood's own min/max, so an
 *    edge can get crisper but never grows a bright or dark halo,
 *  - colour is untouched, so no coloured fringes.
 * Works in row strips, so a 50 MP frame never needs a second full buffer.
 */
public final class DetailSharpen {

    private static final int STRIP = 64;
    private static final int NOISE_FLOOR = 2;

    private DetailSharpen() {
    }

    /** Sharpens {@code bmp} in place (it must be mutable). amount ~0.2-0.5. */
    public static void apply(Bitmap bmp, float amount) {
        if (amount <= 0f || !bmp.isMutable()) {
            return;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w < 3 || h < 3) {
            return;
        }
        int[] buf = new int[w * (STRIP + 2)];
        int[] out = new int[w * STRIP];
        int[] lumaBuf = new int[w * (STRIP + 2)];
        int[] prevOrigRow = new int[w];
        int[] lastOrigRow = new int[w];
        boolean havePrev = false;

        for (int s = 0; s < h; s += STRIP) {
            int e = Math.min(h, s + STRIP); // exclusive
            int rows = e - s;
            int top = Math.max(0, s - 1);
            int bottom = Math.min(h - 1, e); // inclusive pad row
            int padRows = bottom - top + 1;
            bmp.getPixels(buf, 0, w, 0, top, w, padRows);
            // the row above this strip was already rewritten, use its original
            if (s > 0 && havePrev) {
                System.arraycopy(prevOrigRow, 0, buf, 0, w);
            }
            int off = s - top; // 0 on the first strip, else 1
            for (int i = 0; i < padRows * w; i++) {
                int c = buf[i];
                lumaBuf[i] = (((c >> 16) & 255) * 77 + ((c >> 8) & 255) * 150
                        + (c & 255) * 29) >> 8;
            }
            for (int r = 0; r < rows; r++) {
                int ry = r + off;
                int up = Math.max(0, ry - 1);
                int dn = Math.min(padRows - 1, ry + 1);
                for (int x = 0; x < w; x++) {
                    int xl = x > 0 ? x - 1 : 0;
                    int xr = x < w - 1 ? x + 1 : w - 1;
                    int c0 = ry * w;
                    int cu = up * w;
                    int cd = dn * w;
                    int yc = lumaBuf[c0 + x];
                    int v1 = lumaBuf[cu + xl], v2 = lumaBuf[cu + x], v3 = lumaBuf[cu + xr];
                    int v4 = lumaBuf[c0 + xl], v6 = lumaBuf[c0 + xr];
                    int v7 = lumaBuf[cd + xl], v8 = lumaBuf[cd + x], v9 = lumaBuf[cd + xr];
                    int mn = Math.min(Math.min(Math.min(v1, v2), Math.min(v3, v4)),
                            Math.min(Math.min(v6, v7), Math.min(Math.min(v8, v9), yc)));
                    int mx = Math.max(Math.max(Math.max(v1, v2), Math.max(v3, v4)),
                            Math.max(Math.max(v6, v7), Math.max(Math.max(v8, v9), yc)));
                    int blur = (v1 + v2 + v3 + v4 + yc + v6 + v7 + v8 + v9) / 9;
                    int diff = yc - blur;
                    int pixel = buf[c0 + x];
                    if (Math.abs(diff) <= NOISE_FLOOR) {
                        out[r * w + x] = pixel;
                        continue;
                    }
                    int target = Math.round(yc + amount * diff);
                    target = Math.max(mn, Math.min(mx, target));
                    int d = target - yc;
                    int rr = clamp(((pixel >> 16) & 255) + d);
                    int gg = clamp(((pixel >> 8) & 255) + d);
                    int bb = clamp((pixel & 255) + d);
                    out[r * w + x] = (pixel & 0xFF000000) | (rr << 16) | (gg << 8) | bb;
                }
            }
            // remember this strip's last original row for the next strip
            System.arraycopy(buf, (rows - 1 + off) * w, lastOrigRow, 0, w);
            bmp.setPixels(out, 0, w, 0, s, w, rows);
            int[] t = prevOrigRow;
            prevOrigRow = lastOrigRow;
            lastOrigRow = t;
            havePrev = true;
        }
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
