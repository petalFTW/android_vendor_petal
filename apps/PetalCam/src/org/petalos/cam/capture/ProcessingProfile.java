/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.capture;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.camera2.interop.Camera2Interop;

import org.petalos.cam.PetalCamPrefs;

/**
 * What PetalCam does to a photo, in one place.
 *
 * The old pipeline ran the ML denoiser on every shot (up to full strength,
 * full res on the ultrawide) on top of the ISP's own HIGH_QUALITY noise
 * reduction and edge sharpening, then re-encoded the JPEG one or two more
 * times. Clean daylight frames came out waxy and crunchy at the same time.
 *
 * Now there are three looks:
 *
 *  NATURAL  ISP noise reduction and sharpening at their light (FAST) setting,
 *           the ML denoiser only wakes up in genuinely dim light (ISO-driven)
 *           and blends in gently. Default.
 *  SMOOTH   Fuller ISP noise reduction with sharpening switched off (no halos),
 *           plus a soft ISO-scaled ML pass. Cleanest skies and skin.
 *  PURE     Smoothing off: ISP noise reduction OFF (or MINIMAL), no
 *           sharpening, no ML, no OEM HDR. The sensor's straight JPEG, never
 *           re-encoded unless a crop/mirror/watermark has to touch pixels.
 *
 * RAW (DNG) is orthogonal: when on, an untouched DNG is written next to the
 * JPEG regardless of the look.
 */
public final class ProcessingProfile {

    private static final String TAG = "PetalCamProfile";

    public final String look;

    private ProcessingProfile(String look) {
        this.look = look;
    }

    @NonNull
    public static ProcessingProfile of(@NonNull String look) {
        return new ProcessingProfile(look);
    }

    public boolean isPure() {
        return PetalCamPrefs.LOOK_PURE.equals(look);
    }

    public boolean isSmooth() {
        return PetalCamPrefs.LOOK_SMOOTH.equals(look);
    }

    /** OEM HDR / AI pipelines repaint the frame, PURE never wants them. */
    public boolean allowsOemProcessing() {
        return !isPure();
    }

    /** Portrait blur is an explicit mode choice, it still runs unless PURE. */
    public boolean allowsPortraitBlur() {
        return !isPure();
    }

    /**
     * ML denoise strength for one shot, 0 means skip it (and skip the
     * re-encode that comes with it). Driven by the ISO the HAL reported in the
     * JPEG's Exif so a bright scene is never smeared.
     *
     * @param iso       sensor sensitivity of the shot, <= 0 when unknown
     * @param ultrawide shot on the (noisier) ultrawide
     * @param front     shot on the selfie camera
     */
    public float denoiseStrength(int iso, boolean ultrawide, boolean front) {
        if (isPure()) {
            return 0f;
        }
        float lensBoost = ultrawide ? 1.25f : (front ? 1.1f : 1f);
        if (isSmooth()) {
            // always a little, more as the light drops
            float t = ramp(iso, 200, 3200);
            return clamp((0.15f + 0.30f * t) * lensBoost, 0f, 0.5f);
        }
        // NATURAL: nothing until the scene is actually dim
        if (iso > 0 && iso < 800) {
            return 0f;
        }
        float t = iso <= 0 ? 0.3f : ramp(iso, 800, 6400);
        return clamp((0.08f + 0.17f * t) * lensBoost, 0f, 0.32f);
    }

    /**
     * Halo-free luma sharpening applied after cleanup (only on shots that are
     * re-encoded anyway). Restores the crispness the denoiser and the
     * switched-off ISP sharpening would otherwise take away.
     */
    public float sharpenAmount() {
        return isPure() ? 0f : (isSmooth() ? 0.3f : 0.4f);
    }

    /** Smooth always re-processes, so it wants an uncompressed-quality source. */
    public boolean alwaysReprocesses() {
        return isSmooth();
    }

    /**
     * Colour-noise cleanup and shadow neutralising strength (0..1) for a shot
     * at this ISO, in every look: the camera's own noise reduction leaves the
     * big low-light colour blotches and magenta blacks in all of them.
     * Brightness is never touched. Below ISO 400 nothing runs.
     */
    public float chromaClean(int iso) {
        if (iso > 0 && iso < 400) {
            return 0f;
        }
        if (iso <= 0) {
            return 0.6f;
        }
        return Math.min(1f, 0.5f + 0.5f * (float) (Math.log(iso / 400.0) / Math.log(4.0)));
    }

    /** Night-stack cleanup, the burst already averaged most noise away. */
    public float nightDenoise() {
        // the tone curve lifts shadows up to 6x, so what's left of the noise
        // after merging gets lifted too and needs a real (texture-aware) pass
        return isPure() ? 0f : (isSmooth() ? 0.34f : 0.24f);
    }

    /**
     * Pushes this look's ISP noise-reduction and edge (sharpening) modes into
     * a use case builder. Every mode is checked against what the camera
     * actually advertises, so an unsupported request never fails a bind.
     */
    public void applyIsp(@NonNull Camera2Interop.Extender<?> ext,
            @Nullable CameraCharacteristics chars, boolean video) {
        int nr;
        int edge;
        // FAST/HIGH_QUALITY are not "light/heavy": FAST is the mode built for
        // the live preview (no slowdown, and in video it leans on temporal
        // averaging stills never get); HIGH_QUALITY is the mode built for
        // still photos. Stills always want HIGH_QUALITY unless Pure.
        if (isPure()) {
            // MINIMAL only removes sensor faults (hot pixels, readout
            // pattern); colour speckle is handled by our own chroma pass
            nr = pick(chars, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL,
                    CameraMetadata.NOISE_REDUCTION_MODE_OFF,
                    CameraMetadata.NOISE_REDUCTION_MODE_FAST);
            edge = pick(chars, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                    CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST);
        } else if (isSmooth()) {
            nr = pick(chars, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    video ? CameraMetadata.NOISE_REDUCTION_MODE_FAST
                            : CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                    CameraMetadata.NOISE_REDUCTION_MODE_FAST);
            edge = pick(chars, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                    CameraMetadata.EDGE_MODE_OFF, CameraMetadata.EDGE_MODE_FAST);
        } else {
            nr = pick(chars, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    video ? CameraMetadata.NOISE_REDUCTION_MODE_FAST
                            : CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                    CameraMetadata.NOISE_REDUCTION_MODE_FAST);
            edge = pick(chars, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                    CameraMetadata.EDGE_MODE_FAST, CameraMetadata.EDGE_MODE_OFF);
        }
        try {
            if (nr >= 0) {
                ext.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, nr);
            }
            if (edge >= 0) {
                ext.setCaptureRequestOption(CaptureRequest.EDGE_MODE, edge);
            }
            if (isPure()) {
                // no extra lens-shading "beautify" or hot pixel smoothing games
                int hp = pick(chars, CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES,
                        CameraMetadata.HOT_PIXEL_MODE_FAST);
                if (hp >= 0) {
                    ext.setCaptureRequestOption(CaptureRequest.HOT_PIXEL_MODE, hp);
                }
            }
            Log.i(TAG, look + (video ? " video" : " still") + ": nr=" + nr + " edge=" + edge);
        } catch (Throwable t) {
            Log.w(TAG, "ISP modes not applied", t);
        }
    }

    /** First wanted mode the camera lists, -1 when none (or unknown). */
    private static int pick(@Nullable CameraCharacteristics chars,
            CameraCharacteristics.Key<int[]> key, int... wanted) {
        if (chars == null) {
            return -1;
        }
        int[] available;
        try {
            available = chars.get(key);
        } catch (Throwable t) {
            return -1;
        }
        if (available == null) {
            return -1;
        }
        for (int w : wanted) {
            for (int a : available) {
                if (a == w) {
                    return w;
                }
            }
        }
        return -1;
    }

    private static float ramp(int v, int lo, int hi) {
        if (v <= lo) {
            return 0f;
        }
        if (v >= hi) {
            return 1f;
        }
        return (float) (Math.log(v / (double) lo) / Math.log(hi / (double) lo));
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
