/*
 * Copyright (C) 2026 petalOS
 * SPDX-License-Identifier: Apache-2.0
 */

package org.petalos.cam.settings;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import java.util.Arrays;
import java.util.Locale;

/**
 * Settings > Help > Camera info: exactly what this phone hands to apps, per
 * camera. Answers "is 50 MP even available to me?" without guessing.
 */
public final class CameraInfoDialog {

    private static final int CAP_ULTRA_HIGH_RES = 16; // REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR

    private CameraInfoDialog() {
    }

    public static void show(Context ctx) {
        String report = build(ctx);
        TextView tv = new TextView(ctx);
        tv.setText(report);
        tv.setTextIsSelectable(true);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextSize(11f);
        int pad = Math.round(20 * ctx.getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad / 2, pad, pad / 2);
        ScrollView sv = new ScrollView(ctx);
        sv.addView(tv);
        new AlertDialog.Builder(ctx)
                .setTitle("Camera info")
                .setView(sv)
                .setPositiveButton("Copy", (d, w) -> {
                    android.content.ClipboardManager cm =
                            ctx.getSystemService(android.content.ClipboardManager.class);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("camera info",
                                report));
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    static String build(Context ctx) {
        StringBuilder sb = new StringBuilder();
        if (!org.petalos.cam.capture.RawPipeline.lastReport().startsWith("no RAW"))
            sb.append("Last RAW engine shot:\n  ")
                .append(org.petalos.cam.capture.RawPipeline.lastReport()).append("\n\n");
        sb.append("Recent RAW shots (newest first)\n").append(ctx.getSharedPreferences("shot_history",0)
                .getString("events","")).append("\n");
        CameraManager cm = ctx.getSystemService(CameraManager.class);
        try {
            for (String id : cm.getCameraIdList()) {
                describe(cm, id, "", sb);
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                for (String pid : c.getPhysicalCameraIds()) {
                    describe(cm, pid, "  physical ", sb);
                }
            }
        } catch (Throwable t) {
            sb.append("could not read cameras: ").append(t.getMessage());
        }
        return sb.toString();
    }

    private static void describe(CameraManager cm, String id, String prefix, StringBuilder sb) {
        try {
            CameraCharacteristics c = cm.getCameraCharacteristics(id);
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            Size pixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            SizeF phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            boolean uhr = false;
            boolean raw = false;
            if (caps != null) {
                for (int cap : caps) {
                    uhr |= cap == CAP_ULTRA_HIGH_RES;
                    raw |= cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW;
                }
            }
            sb.append(prefix).append("camera ").append(id).append(" · ")
                    .append(facing == null ? "?" : facing == 0 ? "front"
                            : facing == 1 ? "back" : "external")
                    .append(focal != null ? " · " + Arrays.toString(focal) + " mm" : "")
                    .append('\n');
            sb.append(prefix).append("  sensor ")
                    .append(pixels != null ? pixels.getWidth() + "x" + pixels.getHeight()
                            + " (" + mp(pixels) + ")" : "?")
                    .append(phys != null ? String.format(Locale.US, " %.1fx%.1f mm",
                            phys.getWidth(), phys.getHeight()) : "")
                    .append('\n');
            StreamConfigurationMap map = c.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map != null) {
                sb.append(prefix).append("  JPEG max ").append(maxOf(
                        map.getOutputSizes(ImageFormat.JPEG))).append('\n');
                sb.append(prefix).append("  JPEG high-res (slow) ").append(maxOf(
                        map.getHighResolutionOutputSizes(ImageFormat.JPEG))).append('\n');
            }
            sb.append(prefix).append("  ultra-high-res sensor mode: ")
                    .append(uhr ? "YES" : "no");
            StreamConfigurationMap maxMap = c.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION);
            if (maxMap != null) {
                sb.append(", JPEG ").append(maxOf(maxMap.getOutputSizes(ImageFormat.JPEG)))
                        .append(", RAW ").append(maxOf(
                                maxMap.getOutputSizes(ImageFormat.RAW_SENSOR)));
            }
            sb.append('\n');
            sb.append(prefix).append("  RAW: ").append(raw ? "yes" : "no");
            Integer level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
            sb.append(" · level ").append(level == null ? "?" : level == 0 ? "LIMITED"
                    : level == 1 ? "FULL" : level == 2 ? "LEGACY" : level == 3 ? "LEVEL_3"
                    : level == 4 ? "EXTERNAL" : String.valueOf(level)).append('\n');
            int[] nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
            int[] edge = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES);
            sb.append(prefix).append("  NR modes ").append(Arrays.toString(nr))
                    .append(" · edge ").append(Arrays.toString(edge)).append('\n');
            Range<Integer>[] fps = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            sb.append(prefix).append("  fps ").append(Arrays.toString(fps)).append("\n\n");
        } catch (Throwable t) {
            sb.append(prefix).append("camera ").append(id).append(": ").append(t.getMessage())
                    .append("\n\n");
        }
    }

    private static String maxOf(Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            return "none";
        }
        Size best = sizes[0];
        for (Size s : sizes) {
            if ((long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) {
                best = s;
            }
        }
        return best.getWidth() + "x" + best.getHeight() + " (" + mp(best) + ")";
    }

    private static String mp(Size s) {
        return String.format(Locale.US, "%.1f MP", s.getWidth() * (double) s.getHeight() / 1e6);
    }
}
