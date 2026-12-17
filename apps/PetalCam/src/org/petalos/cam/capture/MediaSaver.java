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

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.core.ImageProxy;
import androidx.exifinterface.media.ExifInterface;

import org.petalos.cam.R;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Persists captures into the shared gallery under DCIM/Camera, applying the
 * front-camera mirror and the optional petalOS watermark before writing, and
 * stamping the device, app, lens and capture info (plus GPS + orientation)
 * into Exif.
 */
public final class MediaSaver {

    private static final String TAG = "PetalCamSaver";
    public static final String ALBUM = "Camera";
    public static final String SOFTWARE = "petalOS Camera";

    /**
     * The ML stages are slow and must never block the shutter/ripple. Captures
     * land instantly; portrait (depth-of-field) then denoise run here, in
     * order, and swap the improved pixels into the file when done.
     */
    private static final ExecutorService PROCESSING_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "PetalCamProcess");
                t.setPriority(Thread.NORM_PRIORITY);
                return t;
            });

    /** Depth-of-field amount applied in PORTRAIT mode (kept subtle). */
    private static final float PORTRAIT_STRENGTH = 0.5f;

    /** Notified on the caller's executor once the ML stages are finished. */
    public interface ProcessCallback {
        void onProcessed(@Nullable Uri uri, boolean ok);
    }

    private MediaSaver() {
    }

    public static final class Result {
        public final Uri uri;
        public final boolean ok;

        public Result(Uri uri, boolean ok) {
            this.uri = uri;
            this.ok = ok;
        }
    }

    /**
     * Everything PetalCam knows about the shot that should survive in the file.
     * Written into Exif so any viewer can see which lens/app/device took it.
     */
    public static final class Meta {
        public long startedMs;
        /** "back" or "front". */
        public String lens = "back";
        /** Make of the optics, normally the phone maker. */
        public String lensMake = "";
        /** Human lens string, e.g. "back 24mm f/1.8". */
        public String lensModel = "";
        /** Capture mode, e.g. "PHOTO" / "PRO" / "VIDEO". */
        public String mode = "PHOTO";
        /** Zoom ratio applied at capture time. */
        public float zoom = 1f;
        /** Physical focal length in mm, 0 when unknown. */
        public float focalLength = 0f;
        /** 35mm equivalent focal length in mm, 0 when unknown. */
        public float focalLength35 = 0f;
        /** Lens aperture (f-number), 0 when unknown. */
        public float aperture = 0f;
        public String software = SOFTWARE;
        /** Pure: colour-only noise cleanup strength, 0 = keep the sensor JPEG. */
        public float chromaNr;
        /** Night tone: 0 = none, 1 = Natural/Smooth, anything in between = Pure. */
        public float nightTone;
        /** Halo-free sharpening after cleanup, 0 = none. */
        public float sharpen;
        /** Shared file stem so a DNG and its JPEG sort together. */
        public String baseName;
        /** Capture tags the HAL wrote (ISO, shutter, WB...), kept across re-encodes. */
        public java.util.Map<String, String> sourceExif;

        /** One-line summary stamped as the image description. */
        public String describe() {
            StringBuilder sb = new StringBuilder(software);
            if (lens != null && !lens.isEmpty()) {
                sb.append(" | ").append(lens);
            }
            if (mode != null && !mode.isEmpty()) {
                sb.append(" | ").append(mode);
            }
            sb.append(" | ").append(String.format(Locale.US, "%.1fx", zoom));
            if (focalLength > 0f) {
                sb.append(" | ").append(Math.round(focalLength)).append("mm");
            }
            if (aperture > 0f) {
                sb.append(" f/").append(String.format(Locale.US, "%.1f", aperture));
            }
            return sb.toString();
        }
    }

    /** Save an ImageCapture JPEG result. */
    @NonNull
    public static Result saveImage(@NonNull Context context, @NonNull ImageProxy image,
            boolean mirror, boolean watermark, @Nullable Double lat, @Nullable Double lon,
            int rotationDegrees, boolean portrait, float denoise, @NonNull String aspectRatio,
            int jpegQuality, @Nullable Meta meta,
            @Nullable java.util.concurrent.Executor uiExecutor, @Nullable ProcessCallback callback) {
        byte[] jpeg = toJpegBytes(image);
        if (jpeg == null) {
            if (callback != null && uiExecutor != null) {
                uiExecutor.execute(() -> callback.onProcessed(null, false));
            }
            return new Result(null, false);
        }
        return saveJpeg(context, jpeg, mirror, watermark, lat, lon, rotationDegrees,
                portrait, denoise, aspectRatio, jpegQuality, meta, uiExecutor, callback);
    }

    public static byte[] toJpegBytes(ImageProxy image) {
        try {
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            buffer.rewind();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            return bytes;
        } catch (Throwable t) {
            Log.w(TAG, "Could not extract JPEG", t);
            return null;
        } finally {
            image.close();
        }
    }

    @NonNull
    public static Result saveJpeg(@NonNull Context context, @NonNull byte[] jpeg,
            boolean mirror, boolean watermark, @Nullable Double lat, @Nullable Double lon,
            int rotationDegrees, boolean portrait, float denoise, @NonNull String aspectRatio,
            int jpegQuality, @Nullable Meta meta,
            @Nullable java.util.concurrent.Executor uiExecutor, @Nullable ProcessCallback callback) {
        // Fast path: crop, mirror and watermark. The denoiser never runs here, so
        // the shutter (and the ripple over it) returns immediately; the cleaned
        // pixels replace the file later on the background thread.
        byte[] payload = transform(context, jpeg, mirror, watermark, rotationDegrees,
                aspectRatio, jpegQuality);
        boolean baked = mirror || (watermark && rotationDegrees != 0);
        int exifOrientation = exifFromDegrees(baked ? 0 : rotationDegrees);

        String name = (meta != null && meta.baseName != null ? meta.baseName
                : newBaseName()) + ".jpg";
        if (meta != null && meta.sourceExif == null) {
            meta.sourceExif = readCaptureExif(jpeg);
        }

        Uri uri = null;
        try {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_DCIM + File.separator + ALBUM);
            values.put(MediaStore.Images.Media.IS_PENDING, 1);

            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return new Result(null, false);
            }

            try (OutputStream os = resolver.openOutputStream(uri)) {
                if (os == null) {
                    return new Result(null, false);
                }
                os.write(payload);
            }

            // EXIF: device/app/lens identity, orientation and optional GPS.
            writeExif(resolver, uri, lat, lon, exifOrientation, meta);

            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);

            final Uri saved = uri;
            if (portrait || denoise > 0f || (meta != null && meta.chromaNr > 0f)) {
                scheduleProcessing(context, jpeg, mirror, watermark, lat, lon,
                        rotationDegrees, portrait, denoise, aspectRatio, jpegQuality, meta,
                        saved, uiExecutor, callback);
            } else if (callback != null && uiExecutor != null) {
                uiExecutor.execute(() -> callback.onProcessed(saved, true));
            }
            return new Result(uri, true);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to save capture", t);
            if (uri != null) {
                try {
                    context.getContentResolver().delete(uri, null, null);
                } catch (Throwable ignored) {
                }
            }
            return new Result(null, false);
        }
    }

    /**
     * Applies the front-camera mirror and the watermark. The sensor frame is
     * brought upright first and only then mirrored across the upright image's
     * vertical axis, otherwise a 90/270 sensor frame ends up flipped
     * vertically (the "selfie upside down" bug).
     */
    private static byte[] transform(Context context, byte[] jpeg, boolean mirror,
            boolean watermark, int rotationDegrees, String aspectRatio, int jpegQuality) {
        if (!mirror && !watermark && matchesRatio(jpeg, aspectRatio)) {
            // untouched sensor JPEG, no second-generation compression
            return jpeg;
        }
        Bitmap decoded = null;
        try {
            decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        } catch (Throwable t) {
            Log.w(TAG, "Decode failed", t);
        }
        if (decoded == null) {
            return jpeg;
        }
        Bitmap out = cropToRatio(decoded, aspectRatio);
        if (mirror || (watermark && rotationDegrees != 0)) {
            Matrix m = new Matrix();
            m.postRotate(rotationDegrees);
            if (mirror) {
                m.postScale(-1f, 1f);
            }
            out = Bitmap.createBitmap(out, 0, 0, out.getWidth(),
                    out.getHeight(), m, false);
        }
        if (watermark) {
            out = drawWatermark(context, out);
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        out.compress(Bitmap.CompressFormat.JPEG, jpegQuality, bos);
        return bos.toByteArray();
    }

    /** Center crop in sensor coordinates; rotation and mirroring follow afterward. */
    private static Bitmap cropToRatio(Bitmap source, String aspectRatio) {
        float ratio;
        switch (aspectRatio) {
            case "1:1": ratio = 1f; break;
            case "16:9": ratio = 16f / 9f; break;
            default: ratio = 4f / 3f;
        }
        int width = source.getWidth();
        int height = source.getHeight();
        boolean landscape = width >= height;
        int longSide = Math.max(width, height);
        int shortSide = Math.min(width, height);
        if ((float) longSide / shortSide > ratio) longSide = Math.round(shortSide * ratio);
        else shortSide = Math.round(longSide / ratio);
        int cropWidth = landscape ? longSide : shortSide;
        int cropHeight = landscape ? shortSide : longSide;
        if (cropWidth == width && cropHeight == height) return source;
        return Bitmap.createBitmap(source, (width - cropWidth) / 2,
                (height - cropHeight) / 2, cropWidth, cropHeight);
    }

    /** True when the encoded frame already has the wanted aspect ratio. */
    private static boolean matchesRatio(byte[] jpeg, String aspectRatio) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) {
                return "4:3".equals(aspectRatio);
            }
            float want = "1:1".equals(aspectRatio) ? 1f
                    : "16:9".equals(aspectRatio) ? 16f / 9f : 4f / 3f;
            float have = Math.max(o.outWidth, o.outHeight)
                    / (float) Math.min(o.outWidth, o.outHeight);
            return Math.abs(have - want) < 0.02f;
        } catch (Throwable t) {
            return "4:3".equals(aspectRatio);
        }
    }

    public static String newBaseName() {
        return "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
    }

    /** ISO the HAL stamped into the JPEG, 0 when it didn't. */
    public static int isoOf(byte[] jpeg) {
        try {
            ExifInterface exif = new ExifInterface(new java.io.ByteArrayInputStream(jpeg));
            return exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static final String[] CAPTURE_TAGS = {
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_APERTURE_VALUE,
            ExifInterface.TAG_SHUTTER_SPEED_VALUE,
            ExifInterface.TAG_BRIGHTNESS_VALUE,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_EXPOSURE_PROGRAM,
            ExifInterface.TAG_EXPOSURE_MODE,
            ExifInterface.TAG_METERING_MODE,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_LIGHT_SOURCE,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
            ExifInterface.TAG_SCENE_CAPTURE_TYPE,
            ExifInterface.TAG_COLOR_SPACE,
            ExifInterface.TAG_SUBSEC_TIME,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
    };

    /** Shot parameters out of the HAL JPEG so a re-encode doesn't wipe them. */
    @Nullable
    public static java.util.Map<String, String> readCaptureExif(byte[] jpeg) {
        try {
            ExifInterface exif = new ExifInterface(new java.io.ByteArrayInputStream(jpeg));
            java.util.Map<String, String> out = new java.util.HashMap<>();
            for (String tag : CAPTURE_TAGS) {
                String v = exif.getAttribute(tag);
                if (v != null) {
                    out.put(tag, v);
                }
            }
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Runs the post-capture ML stages off the UI thread, in order: portrait
     * depth-of-field first, then the denoiser, then swaps the finished pixels
     * into the already-saved MediaStore row (preserving its Exif). The caller
     * is notified on {@code uiExecutor} once both stages are done.
     */
    private static void scheduleProcessing(Context context, byte[] sourceJpeg,
            boolean mirror, boolean watermark, @Nullable Double lat, @Nullable Double lon,
            int rotationDegrees, boolean portrait, float denoise, String aspectRatio,
            int jpegQuality, @Nullable Meta meta,
            @NonNull Uri uri, @Nullable java.util.concurrent.Executor uiExecutor,
            @Nullable ProcessCallback callback) {
        final Context app = context.getApplicationContext();
        PROCESSING_EXECUTOR.execute(() -> {
            boolean ok = true;
            // resolve the model lazily on the worker; a missing/broken runtime
            // just drops the portrait stage and keeps the denoise
            final boolean wantPortrait = portrait && PortraitEngine.isAvailable(app);
            // rotate upright whenever any stage needs an upright frame (the
            // depth model certainly does; the fast path may have already baked it)
            // night tone looks for faces, and face detection wants them upright
            final boolean upright = wantPortrait || mirror
                    || (watermark && rotationDegrees != 0)
                    || (meta != null && meta.nightTone > 0f);
            try {
                Bitmap decoded = BitmapFactory.decodeByteArray(sourceJpeg, 0, sourceJpeg.length);
                if (decoded == null) {
                    ok = false;
                } else {
                    Bitmap working = cropToRatio(decoded, aspectRatio);
                    if (upright) {
                        working = rotate(working, rotationDegrees);
                    }
                    // 1) depth of field first...
                    if (wantPortrait) {
                        long t0 = android.os.SystemClock.uptimeMillis();
                        working = PortraitEngine.get(app).process(working, PORTRAIT_STRENGTH);
                        Log.d(TAG, "portrait pass took "
                                + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                    }
                    // Pure: colour speckle out, brightness grain and detail kept
                    float chroma = meta != null ? meta.chromaNr : 0f;
                    if (chroma > 0f) {
                        if (!working.isMutable()) {
                            Bitmap copy = working.copy(Bitmap.Config.ARGB_8888, true);
                            if (copy != null) {
                                working = copy;
                            }
                        }
                        long tc = android.os.SystemClock.uptimeMillis();
                        ChromaDenoise.apply(working, chroma);
                        Log.d(TAG, "chroma pass took "
                                + (android.os.SystemClock.uptimeMillis() - tc) + "ms");
                    }
                    // night: lift the short-exposed merged stack to a night look
                    // first, so the cleanup below sees the noise it will show
                    float tone = meta != null ? meta.nightTone : 0f;
                    if (tone > 0f) {
                        if (!working.isMutable()) {
                            Bitmap copy = working.copy(Bitmap.Config.ARGB_8888, true);
                            if (copy != null) {
                                working = copy;
                            }
                        }
                        NightTone.apply(working, tone < 1f);
                    }
                    // 2) ...then the denoiser
                    if (denoise > 0f) {
                        working = DenoiseEngine.get(app).denoise(working, denoise);
                    }
                    // 3) a light, halo-free crispness pass on brightness only
                    float sharpen = meta != null ? meta.sharpen : 0f;
                    if (sharpen > 0f) {
                        if (!working.isMutable()) {
                            Bitmap copy = working.copy(Bitmap.Config.ARGB_8888, true);
                            if (copy != null) {
                                working = copy;
                            }
                        }
                        long t0 = android.os.SystemClock.uptimeMillis();
                        DetailSharpen.apply(working, sharpen);
                        Log.d(TAG, "sharpen pass took "
                                + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
                    }
                    if (mirror) {
                        working = mirrorX(working);
                    }
                    if (watermark) {
                        working = drawWatermark(app, working);
                    }
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    working.compress(Bitmap.CompressFormat.JPEG, jpegQuality, bos);
                    ContentResolver resolver = app.getContentResolver();
                    try (OutputStream os = resolver.openOutputStream(uri, "wt")) {
                        if (os == null) {
                            ok = false;
                        } else {
                            os.write(bos.toByteArray());
                            writeExif(resolver, uri, lat, lon,
                                    exifFromDegrees(upright ? 0 : rotationDegrees), meta);
                            Log.d(TAG, "Post-processing replaced " + uri);
                        }
                    }
                }
            } catch (Throwable t) {
                ok = false;
                Log.w(TAG, "Post-processing failed", t);
            }
            final boolean result = ok;
            if (callback != null && uiExecutor != null) {
                uiExecutor.execute(() -> callback.onProcessed(uri, result));
            }
        });
    }

    private static Bitmap rotate(Bitmap src, int degrees) {
        int d = ((degrees % 360) + 360) % 360;
        if (d == 0) {
            return src;
        }
        Matrix m = new Matrix();
        m.postRotate(d);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, false);
    }

    private static Bitmap mirrorX(Bitmap src) {
        Matrix m = new Matrix();
        m.postScale(-1f, 1f);
        return Bitmap.createBitmap(src, 0, 0, src.getWidth(), src.getHeight(), m, false);
    }

    private static android.location.Location buildLocation(double lat, double lon) {
        android.location.Location l = new android.location.Location("petalcam");
        l.setLatitude(lat);
        l.setLongitude(lon);
        return l;
    }

    /** rotation degrees from CameraX into an exif orientation constant */
    private static int exifFromDegrees(int degrees) {
        switch (((degrees % 360) + 360) % 360) {
            case 90:
                return ExifInterface.ORIENTATION_ROTATE_90;
            case 180:
                return ExifInterface.ORIENTATION_ROTATE_180;
            case 270:
                return ExifInterface.ORIENTATION_ROTATE_270;
            default:
                return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    /**
     * Stamps identity + capture info into the saved file. Written through a
     * descriptor so it works on the pending MediaStore row. Never fatal: a
     * viewer with no Exif is still better than a lost photo.
     */
    private static void writeExif(ContentResolver resolver, Uri uri,
            @Nullable Double lat, @Nullable Double lon, int exifOrientation,
            @Nullable Meta meta) {
        try (android.os.ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "rw")) {
            if (pfd == null) {
                return;
            }
            ExifInterface exif = new ExifInterface(pfd.getFileDescriptor());
            if (meta != null && meta.sourceExif != null) {
                for (java.util.Map.Entry<String, String> e : meta.sourceExif.entrySet()) {
                    exif.setAttribute(e.getKey(), e.getValue());
                }
            }
            String now = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
                    .format(new Date());
            exif.setAttribute(ExifInterface.TAG_DATETIME, now);
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, now);
            exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, now);
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(exifOrientation));

            String make = Build.MANUFACTURER != null ? Build.MANUFACTURER : "";
            String model = Build.MODEL != null ? Build.MODEL : "";
            exif.setAttribute(ExifInterface.TAG_MAKE, make);
            exif.setAttribute(ExifInterface.TAG_MODEL, model);
            exif.setAttribute(ExifInterface.TAG_SOFTWARE,
                    meta != null && meta.software != null ? meta.software : SOFTWARE);

            if (meta != null) {
                if (meta.lensMake != null && !meta.lensMake.isEmpty()) {
                    exif.setAttribute(ExifInterface.TAG_LENS_MAKE, meta.lensMake);
                }
                if (meta.lensModel != null && !meta.lensModel.isEmpty()) {
                    exif.setAttribute(ExifInterface.TAG_LENS_MODEL, meta.lensModel);
                }
                exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, meta.describe());
                if (meta.focalLength > 0f) {
                    exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH,
                            rational(meta.focalLength, 100));
                }
                if (meta.focalLength35 > 0f) {
                    exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
                            String.valueOf(Math.round(meta.focalLength35)));
                }
                if (meta.aperture > 0f) {
                    // TAG_APERTURE is not exposed by every androidx release;
                    // f-number is the modern tag anyway.
                    exif.setAttribute(ExifInterface.TAG_F_NUMBER,
                            rational(meta.aperture, 10));
                }
            }

            if (lat != null && lon != null) {
                exif.setGpsInfo(buildLocation(lat, lon));
            }
            exif.saveAttributes();
        } catch (Throwable t) {
            Log.w(TAG, "Could not write Exif metadata", t);
        }
    }

    /** Formats a float as an Exif rational without floating point drift. */
    private static String rational(float value, int scale) {
        int den = scale;
        int num = Math.round(value * den);
        while (den > 1 && num % 10 == 0) {
            num /= 10;
            den /= 10;
        }
        return num + "/" + den;
    }

    /** Subtle bottom-left petalOS mark. */
    private static Bitmap drawWatermark(Context context, Bitmap src) {
        Bitmap mutable = src.copy(Bitmap.Config.ARGB_8888, true);
        if (mutable == null) {
            return src;
        }
        Canvas canvas = new Canvas(mutable);
        float density = context.getResources().getDisplayMetrics().density;
        float pad = 24f * density;
        float iconSize = 26f * density;
        float textSize = 20f * density;

        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(Color.WHITE);
        text.setAlpha(210);
        text.setTextSize(textSize);
        text.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        text.setShadowLayer(6f * density, 0f, 2f * density, 0x99000000);

        String label = "petalOS";
        float textW = text.measureText(label);
        float total = iconSize + 10f * density + textW;
        float left = pad;
        float bottom = mutable.getHeight() - pad;
        float top = bottom - iconSize;

        Drawable logo = context.getDrawable(R.drawable.ic_cam_petal);
        if (logo != null) {
            logo.setBounds((int) left, (int) top, (int) (left + iconSize), (int) bottom);
            logo.setAlpha(220);
            logo.draw(canvas);
        }

        Paint.FontMetrics fm = text.getFontMetrics();
        float baseline = bottom - (iconSize - (fm.descent - fm.ascent)) / 2f - fm.ascent;
        canvas.drawText(label, left + iconSize + 10f * density, baseline, text);
        return mutable;
    }

    /**
     * Saves a burst. The base frame lands in the gallery straight away (so
     * the shutter feels instant); the merged result then replaces it once
     * BurstMerger is done, followed by the usual cleanup/sharpen stages.
     */
    @NonNull
    public static Result saveMerged(@NonNull Context context, @NonNull List<byte[]> frames,
            int base, int sample, float upscale, boolean mirror, boolean watermark,
            @Nullable Double lat, @Nullable Double lon, int rotationDegrees, boolean portrait,
            float denoise, @NonNull String aspectRatio, int jpegQuality, @Nullable Meta meta,
            @Nullable java.util.concurrent.Executor uiExecutor,
            @Nullable ProcessCallback callback) {
        byte[] baseJpeg = frames.get(base);
        Result first = saveJpeg(context, baseJpeg, mirror, watermark, lat, lon,
                rotationDegrees, false, 0f, aspectRatio, jpegQuality, meta, null, null);
        if (!first.ok || first.uri == null) {
            if (callback != null && uiExecutor != null) {
                uiExecutor.execute(() -> callback.onProcessed(null, false));
            }
            return first;
        }
        final Context app = context.getApplicationContext();
        final List<byte[]> burst = new java.util.ArrayList<>(frames);
        PROCESSING_EXECUTOR.execute(() -> {
            byte[] merged = BurstMerger.merge(burst, base, sample, upscale, 100);
            byte[] source = merged != null ? merged : baseJpeg;
            burst.clear();
            scheduleProcessing(app, source, mirror, watermark, lat, lon, rotationDegrees,
                    portrait, denoise, aspectRatio, jpegQuality, meta, first.uri, uiExecutor,
                    callback);
        });
        return first;
    }

    /**
     * Finishes a photo rendered by our own RAW pipeline and saves it: crop to
     * the chosen ratio, colour cleanup, gentle sharpening, mirror and
     * watermark, encode once, then gallery row and Exif. Runs on the calling
     * (processing) thread. Recycles {@code rendered}.
     */
    @NonNull
    public static Result saveRendered(@NonNull Context context, @NonNull Bitmap rendered,
            int rotationDegrees, boolean mirror, boolean watermark, @Nullable Double lat,
            @Nullable Double lon, @NonNull String aspectRatio, int jpegQuality,
            @NonNull Meta meta, @Nullable Uri replace) {
        Context app = context.getApplicationContext();
        Bitmap working = cropMutable(rendered, aspectRatio);
        boolean upright = mirror || (watermark && rotationDegrees != 0);
        if (upright) {
            working = rotate(working, rotationDegrees);
            if (!working.isMutable()) {
                Bitmap c = working.copy(Bitmap.Config.ARGB_8888, true);
                working.recycle();
                working = c;
            }
        }
        if (meta.chromaNr > 0f) {
            long t = android.os.SystemClock.uptimeMillis();
            ChromaDenoise.apply(working, meta.chromaNr);
            Log.d(TAG, "chroma " + (android.os.SystemClock.uptimeMillis() - t) + "ms");
        }
        if (meta.sharpen > 0f) {
            long t = android.os.SystemClock.uptimeMillis();
            DetailSharpen.apply(working, meta.sharpen);
            Log.d(TAG, "sharpen " + (android.os.SystemClock.uptimeMillis() - t) + "ms");
        }
        if (mirror) {
            working = mirrorX(working);
        }
        if (watermark) {
            working = drawWatermark(app, working);
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        working.compress(Bitmap.CompressFormat.JPEG, jpegQuality, bos);
        working.recycle();
        byte[] jpeg = bos.toByteArray();
        String name = (meta.baseName != null ? meta.baseName : newBaseName()) + ".jpg";
        Uri uri = null;
        try {
            ContentResolver resolver = app.getContentResolver();
            ContentValues values = new ContentValues();
            if (replace != null) {
                // the stand-in already sits in the gallery: swap its pixels
                uri = replace;
                try (OutputStream os = resolver.openOutputStream(uri, "wt")) {
                    if (os == null) {
                        return new Result(null, false);
                    }
                    os.write(jpeg);
                }
                writeExif(resolver, uri, lat, lon,
                        exifFromDegrees(upright ? 0 : rotationDegrees), meta);
                return new Result(uri, true);
            }
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_DCIM + File.separator + ALBUM);
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return new Result(null, false);
            }
            try (OutputStream os = resolver.openOutputStream(uri)) {
                if (os == null) {
                    return new Result(null, false);
                }
                os.write(jpeg);
            }
            writeExif(resolver, uri, lat, lon, exifFromDegrees(upright ? 0 : rotationDegrees),
                    meta);
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return new Result(uri, true);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to save rendered photo", t);
            if (uri != null) {
                try {
                    app.getContentResolver().delete(uri, null, null);
                } catch (Throwable ignored) {
                }
            }
            return new Result(null, false);
        }
    }

    /**
     * The instant stand-in: the viewfinder frame at the shutter, already
     * upright and framed like the photo, saved as the photo's file so the
     * gallery and thumbnail have it at once. The developed photo overwrites
     * it in place.
     */
    @Nullable
    public static Uri savePlaceholder(@NonNull Context context, @NonNull Bitmap frame,
            @Nullable String baseName) {
        try {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME,
                    (baseName != null ? baseName : newBaseName()) + ".jpg");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_DCIM + File.separator + ALBUM);
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return null;
            }
            try (OutputStream os = resolver.openOutputStream(uri)) {
                if (os == null) {
                    return null;
                }
                blurred(frame).compress(Bitmap.CompressFormat.JPEG, 85, os);
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return uri;
        } catch (Throwable t) {
            Log.w(TAG, "stand-in failed", t);
            return null;
        }
    }

    /**
     * A soft, slightly dimmed version of the frame: reads at a glance as
     * "still developing", never as a bad photo. Down to ~48 px wide and back
     * up twice gives a smooth, banding-free blur for nothing.
     */
    private static Bitmap blurred(Bitmap src) {
        int w = src.getWidth();
        int h = src.getHeight();
        int sw = 48;
        int sh = Math.max(1, Math.round(h * 48f / w));
        Bitmap tiny = Bitmap.createScaledBitmap(src, sw, sh, true);
        Bitmap mid = Bitmap.createScaledBitmap(tiny, sw * 4, sh * 4, true);
        Bitmap tiny2 = Bitmap.createScaledBitmap(mid, sw, sh, true);
        Bitmap out = Bitmap.createScaledBitmap(tiny2, Math.min(w, 1080),
                Math.round(Math.min(w, 1080) * (float) h / w), true);
        Bitmap mutable = out.isMutable() ? out : out.copy(Bitmap.Config.ARGB_8888, true);
        new Canvas(mutable).drawColor(0x33000000);
        return mutable;
    }

    /** Centre crop into a fresh mutable bitmap, recycling the source. */
    private static Bitmap cropMutable(Bitmap src, String aspectRatio) {
        Bitmap view = cropToRatio(src, aspectRatio);
        if (view == src) {
            if (src.isMutable()) {
                return src;
            }
            Bitmap c = src.copy(Bitmap.Config.ARGB_8888, true);
            src.recycle();
            return c;
        }
        Bitmap c = view.isMutable() ? view : view.copy(Bitmap.Config.ARGB_8888, true);
        if (c != view) {
            view.recycle();
        }
        src.recycle();
        return c;
    }

    /** Copies a temporary DNG into the gallery next to the photo. */
    @Nullable
    public static Uri saveDng(@NonNull Context context, @NonNull File dng,
            @NonNull String baseName) {
        try {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = dngValues(baseName);
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return null;
            }
            try (InputStream in = new java.io.FileInputStream(dng);
                 OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) {
                    return null;
                }
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return uri;
        } catch (Throwable t) {
            Log.w(TAG, "DNG copy failed", t);
            return null;
        }
    }

    /** MediaStore target for a RAW (DNG) capture sharing the JPEG's name. */
    @NonNull
    public static ContentValues dngValues(@NonNull String baseName) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, baseName + ".dng");
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng");
        values.put(MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_DCIM + File.separator + ALBUM);
        values.put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis());
        return values;
    }

    /** Copy a captured video file into DCIM/Camera and return its Uri. */
    @Nullable
    public static Uri importVideo(Context context, File source) {
        try {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, source.getName());
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_DCIM + File.separator + ALBUM);
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return null;
            }
            try (InputStream in = new java.io.FileInputStream(source);
                 OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) {
                    return null;
                }
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            values.clear();
            values.put(MediaStore.Video.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return uri;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to import video", t);
            return null;
        }
    }

    /** Video output values for a MediaStore recording. */
    public static ContentValues videoValues(String name) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH,
                Environment.DIRECTORY_DCIM + File.separator + ALBUM);
        values.put(MediaStore.Video.Media.DESCRIPTION, SOFTWARE);
        values.put(MediaStore.Video.Media.DATE_TAKEN, System.currentTimeMillis());
        return values;
    }
}
