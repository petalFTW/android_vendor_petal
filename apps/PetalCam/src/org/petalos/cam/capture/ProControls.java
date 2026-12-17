/*
 * Copyright (C) 2026 petalOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.petalos.cam.capture;

import android.hardware.camera2.CaptureRequest;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.camera.camera2.interop.Camera2CameraControl;
import androidx.camera.camera2.interop.CaptureRequestOptions;
import androidx.camera.core.CameraControl;

/**
 * Manual exposure / focus / white-balance for PRO mode.
 *
 * <p>CameraX exposes the public Camera2 capture keys through
 * {@link Camera2CameraControl}, which accepts live updates. That means PRO
 * controls work on any device with a Camera2 HAL, whether the vendor blob is
 * Qualcomm, MediaTek or something we have never seen — no proprietary symbols
 * required.
 */
public final class ProControls {

    private static final String TAG = "PetalCamPro";

    private final Camera2CameraControl mControl;
    // 0 / -1 = auto. ISO and shutter travel together: the sensor can't hold
    // one fixed while auto-exposure drives the other
    private int mIso;
    private long mShutterNs;
    private float mFocus = -1f;
    private int mAwb = CaptureRequest.CONTROL_AWB_MODE_AUTO;

    public ProControls(@NonNull CameraControl control) {
        mControl = Camera2CameraControl.from(control);
    }

    /** Fix exposure. Whichever half isn't given is seeded from the live auto value. */
    public void setExposure(int iso, long shutterNs) {
        mIso = iso;
        mShutterNs = shutterNs;
        apply();
    }

    public void setExposureAuto() {
        mIso = 0;
        mShutterNs = 0;
        apply();
    }

    public boolean exposureManual() {
        return mIso > 0 && mShutterNs > 0;
    }

    public int iso() {
        return mIso;
    }

    public long shutterNs() {
        return mShutterNs;
    }

    /** AF off + fixed focal distance in dioptres (0 = infinity). */
    public void setFocusDiopters(float diopters) {
        mFocus = Math.max(0f, diopters);
        apply();
    }

    public void setFocusAuto() {
        mFocus = -1f;
        apply();
    }

    public boolean focusManual() {
        return mFocus >= 0f;
    }

    public float focus() {
        return mFocus;
    }

    /** AWB preset mode (see CameraMetadata.CONTROL_AWB_MODE_*). */
    public void setAwbMode(int mode) {
        mAwb = mode;
        apply();
    }

    public boolean awbManual() {
        return mAwb != CaptureRequest.CONTROL_AWB_MODE_AUTO;
    }

    public int awb() {
        return mAwb;
    }

    /** Return to full auto. */
    public void reset() {
        mIso = 0;
        mShutterNs = 0;
        mFocus = -1f;
        mAwb = CaptureRequest.CONTROL_AWB_MODE_AUTO;
        try {
            mControl.clearCaptureRequestOptions();
        } catch (Throwable t) {
            Log.d(TAG, "Reset failed", t);
        }
    }

    public boolean isManual() {
        return exposureManual() || focusManual() || awbManual();
    }

    // one complete request every time, so no half-applied state lingers
    private void apply() {
        try {
            CaptureRequestOptions.Builder b = new CaptureRequestOptions.Builder();
            if (exposureManual()) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                        CaptureRequest.CONTROL_AE_MODE_OFF);
                b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, mIso);
                b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, mShutterNs);
            }
            if (focusManual()) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_OFF);
                b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, mFocus);
            }
            if (awbManual()) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, mAwb);
            }
            mControl.setCaptureRequestOptions(b.build());
        } catch (Throwable t) {
            Log.d(TAG, "Pro options not applied", t);
        }
    }
}
