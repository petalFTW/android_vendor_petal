/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture.raw;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.graphics.Bitmap;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.List;

/**
 * Java side of the protected HDR pipeline.
 *
 * The valuable algorithm lives only in the encrypted native blob
 * (assets/petalhdr.bin), decrypted and run by the stub (libpetalcam.so).
 * This class just feeds it the burst and the viewfinder reference and wraps
 * the result in a Bitmap. Everything is best-effort: if the library is
 * missing, the blob won't decrypt, or the call returns null, {@link #render}
 * returns null and the caller uses the phone's own JPEG path.
 */
public final class NativeHdr {

    private static final String TAG = "PetalNativeHdr";
    private static final String BLOB = "petalhdr.bin";

    private static boolean sLoaded, direct;
    private static native boolean linked();
    public static volatile String reason="not initialised";

    static {
        try {
            System.loadLibrary("petalcam");
            sLoaded = available();
            direct = linked();
            reason = direct ? "linked" : "asset";
        } catch (Throwable t) {
            Log.w(TAG, "native stub not loaded", t);
            reason = "load " + t;
            sLoaded = false;
        }
    }

    private static byte[] sBlob;
    private static byte[] sCertHash;
    private static boolean sBlobTried;

    private NativeHdr() {
    }

    public static boolean isAvailable() {
        return sLoaded;
    }

    /**
     * Develops a RAW burst natively. Returns null (so the caller falls back)
     * when the pipeline isn't available or anything goes wrong.
     *
     * @param dngs    temp DNG files, sharpest-first not required
     * @param preview the viewfinder frame at the shutter, or null
     */
    /** Night burst: brighter night-look target, blurred-frame rejection. */
    public static final int FLAG_NIGHT = 1;

    /**
     * Stats from the last native run: frames merged, frames dropped, merge ms,
     * render ms, viewfinder match score %, viewfinder match strength %.
     */
    public static volatile int[] sLastStats = new int[7];

    @Nullable
    public static Bitmap render(Context ctx, List<File> dngs, @Nullable Bitmap preview,
            int flags) {
        if (!sLoaded || dngs == null || dngs.isEmpty()) {
            return null;
        }
        try {
            byte[] blob = direct ? new byte[0] : blob(ctx);
            if (blob == null) {
                reason="asset missing";
                return null;
            }
            byte[] cert = direct ? new byte[0] : certHash(ctx);
            String[] paths = new String[dngs.size()];
            for (int i = 0; i < paths.length; i++) {
                paths[i] = dngs.get(i).getAbsolutePath();
            }
            byte[] prev = null;
            int pw = 0;
            int ph = 0;
            if (preview != null) {
                pw = preview.getWidth();
                ph = preview.getHeight();
                int[] px = new int[pw * ph];
                preview.getPixels(px, 0, pw, 0, 0, pw, ph);
                prev = new byte[pw * ph * 4];
                for (int i = 0; i < px.length; i++) {
                    int c = px[i];
                    prev[i * 4] = (byte) ((c >> 16) & 0xFF);
                    prev[i * 4 + 1] = (byte) ((c >> 8) & 0xFF);
                    prev[i * 4 + 2] = (byte) (c & 0xFF);
                    prev[i * 4 + 3] = (byte) 0xFF;
                }
            }
            int[] dim = new int[9];
            int[] argb = process(paths, blob, cert, prev, pw, ph, flags, dim);
            if (argb == null || dim[0] <= 0 || dim[1] <= 0) {
                reason = direct ? "linked renderer rejected input or output" : "asset render failed";
                return null;
            }
            sLastStats = new int[] {dim[2], dim[3], dim[4], dim[5], dim[6], dim[7], dim[8]};
            Bitmap out = Bitmap.createBitmap(dim[0], dim[1], Bitmap.Config.ARGB_8888);
            out.setPixels(argb, 0, dim[0], 0, 0, dim[0], dim[1]);
            return out;
        } catch (Throwable t) {
            reason = "render " + t;
            Log.w(TAG, "native render failed", t);
            return null;
        }
    }

    @Nullable
    private static synchronized byte[] blob(Context ctx) {
        if (sBlobTried) {
            return sBlob;
        }
        sBlobTried = true;
        try (InputStream in = ctx.getApplicationContext().getAssets().open(BLOB)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            sBlob = bos.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "no pipeline blob", t);
            sBlob = null;
        }
        return sBlob;
    }

    /** SHA-256 of the app's current signing certificate, cached. */
    private static synchronized byte[] certHash(Context ctx) {
        if (sCertHash != null) {
            return sCertHash;
        }
        byte[] out = new byte[0];
        try {
            Context app = ctx.getApplicationContext();
            PackageManager pm = app.getPackageManager();
            SigningInfo si = pm.getPackageInfo(app.getPackageName(),
                    PackageManager.GET_SIGNING_CERTIFICATES).signingInfo;
            Signature[] sigs = si != null
                    ? (si.hasMultipleSigners() ? si.getApkContentsSigners()
                            : si.getSigningCertificateHistory())
                    : null;
            if (sigs != null && sigs.length > 0) {
                out = MessageDigest.getInstance("SHA-256").digest(sigs[0].toByteArray());
            }
        } catch (Throwable t) {
            Log.w(TAG, "cert hash unavailable", t);
        }
        sCertHash = out;
        return out;
    }

    private static native boolean available();

    private static native int[] process(String[] dngPaths, byte[] blob, byte[] certHash,
            @Nullable byte[] preview, int pw, int ph, int flags, int[] outDim);
}
