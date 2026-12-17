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

package org.petalos.cam;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import java.util.List;

import androidx.preference.PreferenceManager;

/** Typed access to PetalCam's preferences, backed by the shared preference file. */
public final class PetalCamPrefs {

    public static final String KEY_SHUTTER_SOUND = "shutter_sound";
    public static final String KEY_WATERMARK = "watermark";
    public static final String KEY_LOCATION = "location";
    public static final String KEY_AUTO_ROTATE = "auto_rotate";
    public static final String KEY_VOLUME_SHUTTER = "volume_shutter";
    public static final String KEY_ASPECT_RATIO = "aspect_ratio";
    public static final String KEY_PHOTO_QUALITY = "photo_quality";
    public static final String KEY_VIDEO_QUALITY = "video_quality";
    public static final String KEY_PROCESSING = "processing";
    public static final String KEY_RAW = "raw_capture";
    public static final String KEY_MAX_RES = "max_resolution";
    public static final String KEY_HDR = "oem_hdr";
    public static final String KEY_PETAL_NIGHT = "petal_night";
    public static final String KEY_VIDEO_FPS = "video_fps";
    public static final String KEY_VIDEO_HDR = "video_hdr";
    public static final String KEY_VIDEO_STAB = "video_stabilization";
    public static final String KEY_VIDEO_BITRATE = "video_bitrate";
    public static final String KEY_GRID = "grid_mode";
    public static final String KEY_TIMER = "timer";
    public static final String KEY_STEADY = "steady_shot";
    public static final String KEY_ENGINE = "engine";
    public static final String KEY_RES_MODE = "resolution_mode";
    public static final String KEY_DETAIL_MERGE = "detail_merge";
    public static final String KEY_SUPER_RES = "super_res";

    /** Resolution modes. */
    public static final String RES_AUTO = "auto";
    public static final String RES_FULL = "full";
    public static final String RES_BINNED = "binned";

    /** Processing looks. See capture/ProcessingProfile for what each one does. */
    public static final String LOOK_NATURAL = "natural";
    public static final String LOOK_SMOOTH = "smooth";
    public static final String LOOK_PURE = "pure";

    private PetalCamPrefs() {
    }

    private static SharedPreferences prefs(Context c) {
        return PreferenceManager.getDefaultSharedPreferences(c);
    }

    // two crashes in a row on this build and we leave the oem stack alone for one launch.
    // force-stops and quick exits used to count here, and FINGERPRINT never changes on us
    public static boolean engineStruckOut(Context c) {
        List<android.app.ApplicationExitInfo> exits = c.getSystemService(android.app.ActivityManager.class)
                .getHistoricalProcessExitReasons(null, 0, 2);
        if (exits.size() < 2) {
            return false;
        }
        for (android.app.ApplicationExitInfo exit : exits) {
            int reason = exit.getReason();
            boolean crashed = reason == android.app.ApplicationExitInfo.REASON_CRASH
                    || reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE;
            if (!crashed || exit.getTimestamp() < android.os.Build.TIME) {
                return false;
            }
        }
        return true;
    }

    // selfies are always saved the way the preview looked, no toggle for this
    public static boolean mirrorFront(Context c) {
        return true;
    }

    public static boolean shutterSound(Context c) {
        return prefs(c).getBoolean(KEY_SHUTTER_SOUND, true);
    }

    /** Vol-up as a shutter. On unless the user turns it off. */
    public static boolean volumeShutter(Context c) {
        return prefs(c).getBoolean(KEY_VOLUME_SHUTTER, true);
    }

    public static boolean watermark(Context c) {
        return prefs(c).getBoolean(KEY_WATERMARK, false);
    }

    public static boolean location(Context c) {
        return prefs(c).getBoolean(KEY_LOCATION, false);
    }

    /** Whether the viewfinder follows the device orientation. Off by default. */
    public static boolean autoRotate(Context c) {
        return prefs(c).getBoolean(KEY_AUTO_ROTATE, false);
    }

    public static void setAutoRotate(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_AUTO_ROTATE, enabled).apply();
    }

    public static String aspectRatio(Context c) {
        String value = prefs(c).getString(KEY_ASPECT_RATIO, "4:3");
        return "1:1".equals(value) || "16:9".equals(value) ? value : "4:3";
    }

    public static void setAspectRatio(Context c, String ratio) {
        prefs(c).edit().putString(KEY_ASPECT_RATIO, ratio).apply();
    }

    public static int photoJpegQuality(Context c) {
        switch (prefs(c).getString(KEY_PHOTO_QUALITY, "high")) {
            case "max": return 100;
            case "standard": return 85;
            case "saver": return 70;
            default: return 96;
        }
    }

    public static String videoQuality(Context c) {
        return prefs(c).getString(KEY_VIDEO_QUALITY, "fhd");
    }

    /** Natural (default), Smooth or Pure. Anything unknown falls back to Natural. */
    // one look, tuned once: no Natural/Smooth/Pure choice any more
    public static String processing(Context c) {
        return LOOK_NATURAL;
    }

    public static void setProcessing(Context c, String look) {
        prefs(c).edit().putString(KEY_PROCESSING, look).apply();
    }

    /** Save a DNG next to every photo (photo + pro modes, when the lens can). */
    public static boolean raw(Context c) {
        return prefs(c).getBoolean(KEY_RAW, false);
    }

    public static void setRaw(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEY_RAW, on).apply();
    }

    /** Ask for the sensor's biggest output instead of a stream-friendly size. */
    public static boolean maxResolution(Context c) {
        return !RES_BINNED.equals(resolutionMode(c));
    }

    /**
     * auto: full sensor size in good light, a clean merged 12.5 MP-class
     * shot in dim light. full: always the biggest output. binned: always
     * the sensor's own binned size (best in the dark, smallest files).
     */
    public static String resolutionMode(Context c) {
        SharedPreferences p = prefs(c);
        String v = p.getString(KEY_RES_MODE, null);
        if (v == null) {
            // carry over the old on/off switch
            return p.getBoolean(KEY_MAX_RES, true) ? RES_AUTO : RES_BINNED;
        }
        return RES_FULL.equals(v) || RES_BINNED.equals(v) ? v : RES_AUTO;
    }

    /** Merge a short burst in dim light instead of smoothing one frame. */
    public static boolean detailMerge(Context c) {
        return prefs(c).getBoolean(KEY_DETAIL_MERGE, true);
    }

    /** Rebuild zoomed shots from hand-shake shifts across a burst. */
    public static boolean superRes(Context c) {
        return prefs(c).getBoolean(KEY_SUPER_RES, true);
    }

    /** OEM HDR extension in photo mode, when the device ships one. */
    public static boolean hdr(Context c) {
        return prefs(c).getBoolean(KEY_HDR, true);
    }

    public static void setHdr(Context c, boolean on) {
        prefs(c).edit().putBoolean(KEY_HDR, on).apply();
    }

    public static int videoFps(Context c) {
        String v = prefs(c).getString(KEY_VIDEO_FPS, "30");
        return "60".equals(v) ? 60 : "24".equals(v) ? 24 : 30;
    }

    public static void setVideoFps(Context c, int fps) {
        prefs(c).edit().putString(KEY_VIDEO_FPS, String.valueOf(fps)).apply();
    }

    public static boolean videoHdr(Context c) {
        return prefs(c).getBoolean(KEY_VIDEO_HDR, false);
    }

    public static boolean videoStabilization(Context c) {
        return prefs(c).getBoolean(KEY_VIDEO_STAB, true);
    }

    public static boolean videoHighBitrate(Context c) {
        return "high".equals(prefs(c).getString(KEY_VIDEO_BITRATE, "high"));
    }

    /**
     * PetalCam's own RAW engine (burst merged on raw sensor data, rendered
     * with the sensor's calibration) instead of the camera's JPEGs, where the
     * lens hands out RAW. On by default.
     */
    public static boolean autoNight(Context c) {
        return prefs(c).getBoolean("auto_night",true);
    }

    public static boolean rawEngine(Context c) {
        return prefs(c).getBoolean("photo_raw_stack_v41", false);
    }

    /** Night mode on PetalCam's own RAW stack (true) or the phone's night extension. */
    public static boolean petalNight(Context c) {
        return prefs(c).getBoolean(KEY_PETAL_NIGHT, true);
    }

    /** Shaky hands get a short burst and the crispest frame is kept. */
    public static boolean steadyShot(Context c) {
        return prefs(c).getBoolean(KEY_STEADY, true);
    }

    /** Timer seconds: 0, 3 or 10. */
    public static int timer(Context c) {
        int t = prefs(c).getInt(KEY_TIMER, 0);
        return t == 3 || t == 10 ? t : 0;
    }

    public static void setTimer(Context c, int seconds) {
        prefs(c).edit().putInt(KEY_TIMER, seconds).apply();
    }

    // grid lived in Settings.System, which only a platform-signed build may
    // write; app prefs work for the ROM build and a sideloaded one alike
    public static int gridMode(Context c) {
        int fallback = 1;
        try {
            fallback = Settings.System.getInt(c.getContentResolver(), "petal_cam_grid", 1);
        } catch (Throwable ignored) {
        }
        return prefs(c).getInt(KEY_GRID, fallback);
    }

    public static void setGridMode(Context c, int mode) {
        prefs(c).edit().putInt(KEY_GRID, mode).apply();
    }
}
