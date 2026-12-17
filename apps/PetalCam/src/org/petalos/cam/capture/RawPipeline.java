/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.exifinterface.media.ExifInterface;

import org.petalos.cam.capture.raw.DngFile;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The RAW engine end to end: DNG burst -> raw merge -> render -> finish ->
 * gallery. Runs on one worker thread (the heavy steps fan out across cores
 * through Parallel) and always cleans up its temp files.
 */
public final class RawPipeline {

    private static final String TAG = "PetalCamRawPipe";

    private static volatile String sLastError;
    private static volatile String sLastReport = "no RAW engine shot yet";

    /** One line about the last run (size, frames, timings or the error). */
    public static String lastReport() {
        return sLastReport;
    }

    public static synchronized void note(Context context, String message) {
        android.content.SharedPreferences p=context.getSharedPreferences("shot_history",0);
        String history=message+"\n"+p.getString("events","");
        p.edit().putString("events",history.substring(0,Math.min(3500,history.length()))).apply();
        Log.i(TAG,message);
    }
    private RawPipeline() {
    }

    /** Short reason the last run failed, for the on-screen message; null if it worked. */
    @Nullable
    public static String lastError() {
        return sLastError;
    }

    @NonNull
    public static MediaSaver.Result process(@NonNull Context context, @NonNull List<File> files,
            @Nullable Bitmap preview, int rotationDegrees, boolean mirror, boolean watermark,
            @Nullable Double lat, @Nullable Double lon, @NonNull String aspectRatio,
            int jpegQuality, @NonNull ProcessingProfile profile, boolean night,
            boolean keepDng, @NonNull MediaSaver.Meta meta,
            @Nullable android.net.Uri placeholder) {
        long t0 = android.os.SystemClock.uptimeMillis();
        boolean published=false;
        sLastError = null;
        List<DngFile> dngs = new ArrayList<>();
        List<File> opened = new ArrayList<>();
        try {
            for (File f : files) {
                try {
                    dngs.add(DngFile.open(f));
                    opened.add(f);
                } catch (Throwable t) {
                    Log.w(TAG, "unreadable DNG " + f.getName(), t);
                }
            }
            if (dngs.isEmpty()) {
                sLastError = files.isEmpty() ? "no frames arrived" : "unreadable RAW files";
                sLastReport = "FAILED: " + sLastError;
                return new MediaSaver.Result(null, false);
            }
            long tOpen = android.os.SystemClock.uptimeMillis();
            // big sensors: three frames already do most of the cleaning
            if ((long) dngs.get(0).width * dngs.get(0).height > RawRender.SUPERPIXEL_ABOVE
                    && dngs.size() > 3) {
                dngs = new ArrayList<>(dngs.subList(0, 3));
            }
            // protected native pipeline first (the valuable algorithm lives
            // only in the encrypted blob); Java render is the compatibility
            // fallback when native is unavailable
            long tMerge0 = android.os.SystemClock.uptimeMillis();
            Bitmap rendered = org.petalos.cam.capture.raw.NativeHdr.render(context, opened.subList(0,dngs.size()), preview,
                    (night ? org.petalos.cam.capture.raw.NativeHdr.FLAG_NIGHT : 0) | (profile.isPure()?2:profile.isSmooth()?4:0));
            boolean nativeUsed = rendered != null;
            int base = nativeUsed ? org.petalos.cam.capture.raw.NativeHdr.sLastStats[6]
                    : (dngs.size()>1 ? RawBurst.sharpest(dngs) : 0);
            DngFile b=dngs.get(base);
            long tMerge = android.os.SystemClock.uptimeMillis();
            RawBurst.Planes planes;
            if (nativeUsed) {
                planes = new RawBurst.Planes();
                int[] st = org.petalos.cam.capture.raw.NativeHdr.sLastStats;
                planes.frames = st[0] > 0 ? st[0] : Math.min(files.size(), dngs.size());
            } else if (tMerge0 - t0 > 20_000L) {
                planes = RawBurst.merge(dngs.subList(base, base + 1), 0);
                rendered = RawRender.render(planes, b, night ? null : preview);
            } else {
                planes = RawBurst.merge(dngs, base);
                rendered = RawRender.render(planes, b, night ? null : preview);
            }
            long tRender = android.os.SystemClock.uptimeMillis();

            // finishing, sized to what's left after the merge
            int iso = b.iso;
            // A global frame count cannot guarantee local coverage in moving regions.
            meta.chromaNr = profile.chromaClean(iso) * (planes.frames >= 3 ? 0.45f : 1f);
            if (profile.isPure()) {
                meta.sharpen = 0f;
            } else if (profile.isSmooth()) {
                meta.sharpen = 0.15f;
            } else {
                // merged raw is clean; dim single frames get less
                meta.sharpen = iso >= 1600 ? 0.12f : iso >= 800 ? 0.18f : 0.28f;
            }
            if (night) {
                meta.sharpen = Math.min(meta.sharpen, 0.2f);
            }
            // The native renderer now finishes luma and chroma in one parallel pass.
            if (!nativeUsed && night && !profile.isPure()) { meta.chromaNr=0.9f; meta.sharpen=0f; }
            if(nativeUsed) { meta.chromaNr=0f; meta.sharpen=0f; }
            meta.mode = meta.mode + (nativeUsed ? "+NRAW" : "+RAW") + planes.frames;
            meta.sourceExif = shotExif(b);
            MediaSaver.Result r = MediaSaver.saveRendered(context, rendered, rotationDegrees,
                    mirror, watermark, lat, lon, aspectRatio, jpegQuality, meta, placeholder);
            published=r.ok;
            if (keepDng && r.ok && meta.baseName != null) {
                MediaSaver.saveDng(context, opened.get(base), meta.baseName);
            }
            if (!r.ok) {
                sLastError = "couldn't write to the gallery";
            }
            long tEnd = android.os.SystemClock.uptimeMillis();
            int[] st = org.petalos.cam.capture.raw.NativeHdr.sLastStats;
            String nat = nativeUsed ? String.format(Locale.US,
                    " · %d dropped blurred · align+merge %.1fs · tone %.1fs · viewfinder colour %s",
                    st[1], st[2] / 1000f, st[3] / 1000f,
                    st[4]==-1 ? "bounded preview tone" : st.length > 5 && st[5] > 0 ? st[5] + "% (fit " + st[4] + "%)"
                            : "off" + (st.length > 4 && st[4] != 0 ? " (fit " + st[4] + "%)" : "")) : "";
            sLastReport = (night ? "Night · " : "Photo · ") + String.format(Locale.US,
                    "%s · RAW %dx%d · %d/%d frames merged · read %.1fs · merge %.1fs · "
                            + "render %.1fs · finish %.1fs · total %.1fs · ISO %d · "
                            + "shading %s",
                    (r.ok ? "OK" : "FAILED") + (nativeUsed ? " native" : " java"),
                    b.width, b.height, planes.frames, files.size(),
                    (tOpen - t0) / 1000f, (tMerge - tMerge0) / 1000f,
                    (tRender - tMerge) / 1000f, (tEnd - tRender) / 1000f,
                    (tEnd - t0) / 1000f, b.iso, b.gainMaps != null ? "yes" : "no") + nat + (nativeUsed ? "" : " · fallback: " + org.petalos.cam.capture.raw.NativeHdr.reason)
                    + String.format(Locale.US, " · %.3fs/frame", b.exposureS);
            Log.i(TAG, "raw engine done in " + (android.os.SystemClock.uptimeMillis() - t0)
                    + "ms");
            return r;
        } catch (Throwable t) {
            Log.e(TAG, "raw engine failed", t);
            sLastError = t instanceof OutOfMemoryError ? "out of memory"
                    : t.getClass().getSimpleName()
                            + (t.getMessage() != null ? " " + t.getMessage() : "");
            sLastReport = "FAILED after "
                    + (android.os.SystemClock.uptimeMillis() - t0) / 1000f + "s, "
                    + files.size() + " frames: " + sLastError;
            return new MediaSaver.Result(null, false);
        } finally {
            File rescue=null;
            if (!published && !opened.isEmpty()) {
                File candidate=opened.get(0);
                try {
                    if (MediaSaver.saveDng(context,candidate,meta.baseName+"_Recovery")!=null)
                        sLastError += " · recovery DNG saved";
                    else rescue=candidate;
                } catch(Throwable ignored) { rescue=candidate; }
                if(rescue!=null) sLastError += " · DNG retained in cache";
                sLastReport += " · "+sLastError;
            }
            for (File f : files) {
                if (f.equals(rescue)) continue;
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private static Map<String, String> shotExif(DngFile d) {
        Map<String, String> m = new HashMap<>();
        if (d.iso > 0) {
            m.put(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, String.valueOf(d.iso));
        }
        if (d.exposureS > 0) {
            m.put(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", d.exposureS));
        }
        if (d.fNumber > 0) {
            m.put(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.1f", d.fNumber));
        }
        return m;
    }
}
