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
import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.core.AspectRatio;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraControl;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ExposureState;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.MeteringPoint;
import androidx.camera.core.Preview;
import androidx.camera.core.ZoomState;
import androidx.camera.extensions.ExtensionMode;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.MediaStoreOutputOptions;
import androidx.camera.video.PendingRecording;
import androidx.camera.video.Quality;
import androidx.camera.video.QualitySelector;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleOwner;

import com.google.common.util.concurrent.ListenableFuture;

import org.petalos.cam.capture.LocationProvider;
import org.petalos.cam.capture.MediaSaver;
import org.petalos.cam.capture.ProcessingProfile;
import org.petalos.cam.capture.RawPipeline;
import org.petalos.cam.capture.ShakeMeter;
import org.petalos.cam.capture.SharpnessPicker;
import org.petalos.cam.capture.QrAnalyzer;
import org.petalos.cam.vendor.ExtensionBridge;
import org.petalos.cam.vendor.VendorCameraBridge;
import org.petalos.cam.vendor.VendorCameraInfo;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;

// camerax wrangling, rebinds on lens or mode changes
public class CameraController {

    private static final String TAG = "PetalCamController";

    public enum Lens { BACK, FRONT }

    public static final String MODE_PHOTO = "PHOTO";
    public static final String MODE_PORTRAIT = "PORTRAIT";
    public static final String MODE_NIGHT = "NIGHT";
    public static final String MODE_VIDEO = "VIDEO";
    public static final String MODE_PRO = "PRO";

    public static final class Info {
        public float minZoomRatio = 1f;
        public float maxZoomRatio = 1f;
        public boolean flashAvailable;
        public boolean focusAvailable;
        public int exposureMin;
        public int exposureMax;
        public List<Float> zoomChips = new ArrayList<>();
        public String lensTag = "back";
        public List<String> extensionModes = new ArrayList<>();
        /** This lens can deliver RAW (DNG) through CameraX. */
        public boolean rawSupported;
        /** Photos go through PetalCam's own RAW (HDR+-style) engine. */
        public boolean rawEngine;
        /** The current binding writes a DNG next to every JPEG. */
        public boolean rawActive;
        /** Still output size of the current binding, null when unknown. */
        public android.util.Size captureSize;
        /** Processing look the binding was built for. */
        public String look = PetalCamPrefs.LOOK_NATURAL;
        /** Video: what the recorder ended up with. */
        public int videoFps = 30;
        public int previewFps = 30;
        public boolean videoHdr;
        public boolean videoStabilized;
    }

    public interface Listener {
        void onCameraReady(@NonNull Info info);

        void onCameraError(@NonNull String message);

        void onPhotoSaved(@Nullable Uri uri, boolean ok);

        /** Fired once the portrait/denoise ML stages have finished and the
         *  final pixels are in the file (or processing gave up). */
        void onPhotoProcessed(@Nullable Uri uri, boolean ok);

        /** A multi-frame capture started: kind is steady, merge or superres. */
        void onBurst(@NonNull String kind, int frames);

        /** One more frame of a burst is in. */
        void onBurstProgress(int done, int total);

        /** A night burst started: how many frames, and roughly how long to hold still. */
        void onNightBurst(int frames, float seconds);

        /** The DNG half of a RAW+JPEG capture reached the gallery. */
        void onRawSaved(@Nullable Uri uri);

        void onCaptureStarted();

        void onRecordingStarted();

        void onRecordingStopped(@Nullable Uri uri, boolean ok);

        void onFocusResult(boolean locked);

        void onVendorInfo(@NonNull VendorCameraInfo info, @NonNull String engineStatus);

        /** A QR/barcode was decoded from the live preview. */
        void onQrDetected(@NonNull String text);
    }

    private final Context mContext;
    private final LifecycleOwner mLifecycleOwner;
    private final PreviewView mPreviewView;
    private final Listener mListener;
    private final Executor mExecutor;
    // image processing (decode/mirror/encode/file IO) never runs on the UI thread
    private static final java.util.concurrent.ExecutorService mCaptureExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "PetalCamCapture");
                t.setPriority(Thread.NORM_PRIORITY);
                return t;
            });
    private final android.os.Handler mMain =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private final ExtensionBridge mEngine = new ExtensionBridge();
    private final java.util.concurrent.ExecutorService mAnalysisExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "PetalCamQr");
                t.setPriority(Thread.NORM_PRIORITY);
                return t;
            });
    private final QrAnalyzer mQrAnalyzer;

    private ProcessCameraProvider mProvider;
    private Preview mPreview;
    private ImageCapture mImageCapture;
    private VideoCapture<Recorder> mVideoCapture;
    private ImageAnalysis mImageAnalysis;
    private Recording mRecording;
    private Camera mCamera;

    private Lens mLens = Lens.BACK;
    // last applied zoom, tells the denoiser when we are on the ultrawide
    private float mLastZoom = 1f;
    // did the current binding drop oem extensions for the wide cam
    private boolean mBoundUltrawide;
    private String mMode = MODE_PHOTO;
    private int mFlashMode = ImageCapture.FLASH_MODE_OFF;
    private boolean mTorch;
    private boolean mEngineReady;
    private boolean mHdrEnabled = true;
    private String mAspectRatio;
    private int mPhotoQuality;
    private String mVideoQuality;
    private VendorCameraInfo mVendorInfo;
    private float mPendingZoom = 1f;
    private final AutoNight mLight = new AutoNight();
    private boolean mAutoNight, mAutoEligible, mShotBusy;
    private long mMeterAfter;
    private volatile long mNextMeter;
    private android.graphics.drawable.BitmapDrawable mCover;
    private final Runnable clearCover = this::removeCover;
    private void removeCover() {
        if (mCover != null) mPreviewView.getOverlay().remove(mCover);
        mCover = null;
    };

    // Keep the last preview visible across the JPEG/RAW surface change.
    private void coverPreview() {
        clearCover.run();
        mMain.removeCallbacks(clearCover);
        try {
            Bitmap b=mPreviewView.getBitmap();
            if(b==null) return;
            mCover=new android.graphics.drawable.BitmapDrawable(mContext.getResources(),b);
            mCover.setBounds(0,0,mPreviewView.getWidth(),mPreviewView.getHeight());
            mPreviewView.getOverlay().add(mCover);
            mMain.postDelayed(clearCover,850);
        } catch(RuntimeException ignored) { clearCover.run(); }
    }

    private void meterPhoto(int iso,long exp,long at) {
        if(mCover!=null && at>=mMeterAfter-150) { mMain.removeCallbacks(clearCover); removeCover(); }
        if(mReleased || !mBound || mShotBusy || !mAutoEligible || at<mMeterAfter
                || android.os.SystemClock.elapsedRealtime()-at>300
                || !mLifecycleOwner.getLifecycle().getCurrentState().isAtLeast(
                        androidx.lifecycle.Lifecycle.State.RESUMED)) {
            mLight.reset(); return;
        }
        if(!mLight.change(mAutoNight,iso,exp,mShake.level(),at))return;
        mAutoNight=!mAutoNight;
        if(!PetalCamPrefs.rawEngine(mContext)){
            coverPreview();
            bindCurrentMode(false);
        }
    }

    void shotBusy(boolean busy) {
        if(mShotBusy && !busy && mAutoNight && (mTorch || mFlashMode!=ImageCapture.FLASH_MODE_OFF)){
            mMain.post(() -> { if(mBound && !mReleased && !mShotBusy)bindCurrentMode(false); });
        }
        mShotBusy=busy;
        mLight.reset();
    }

    private volatile int mLiveIso;
    private volatile long mLiveExposureNs;
    private volatile float mLiveFocus = -1f;
    private final android.hardware.camera2.CameraCaptureSession.CaptureCallback mLiveCallback =
            new android.hardware.camera2.CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(
                        @NonNull android.hardware.camera2.CameraCaptureSession session,
                        @NonNull CaptureRequest request,
                        @NonNull android.hardware.camera2.TotalCaptureResult result) {
                    Integer iso = result.get(android.hardware.camera2.CaptureResult
                            .SENSOR_SENSITIVITY);
                    Long exp = result.get(android.hardware.camera2.CaptureResult
                            .SENSOR_EXPOSURE_TIME);
                    Float focus = result.get(android.hardware.camera2.CaptureResult
                            .LENS_FOCUS_DISTANCE);
                    if (iso != null) mLiveIso = iso;
                    if (exp != null) mLiveExposureNs = exp;
                    if (focus != null) mLiveFocus = focus;
                    long now=android.os.SystemClock.elapsedRealtime();
                    if(iso!=null && exp!=null && now>=mNextMeter){
                        mNextMeter=now+100;
                        mMain.post(() -> meterPhoto(iso,exp,now));
                    }
                }
            };

    /** Sensitivity the camera is using right now (auto or manual), 0 = unknown. */
    public int liveIso() {
        return mLiveIso;
    }

    /** Exposure time in ns the camera is using right now, 0 = unknown. */
    public long liveExposureNs() {
        return mLiveExposureNs;
    }

    /** Focus distance in dioptres right now, -1 = unknown. */
    public float liveFocus() {
        return mLiveFocus;
    }

    private ProcessingProfile mProfile;
    private boolean mRawWanted;
    private boolean mMaxRes;
    // one-shot fallbacks when a device rejects an ambitious stream config
    private boolean mMaxResRejected;
    private boolean mRawRejected;
    private boolean mVideoExtrasRejected;
    private boolean mPreview60Rejected;
    // steady shot: shaky hands get a 3 frame burst and the crispest one wins
    private static final int STEADY_FRAMES = 3;
    private ShakeMeter mShake;
    private int mBoundJpegQuality = -1;
    private int mPreviewFps = 30;
    private boolean mRawBound;
    private boolean mRawEngineBound;
    private boolean mZslRejected;
    private int mEnginePrefs = -1;
    private boolean mRawEngineRejected;
    private static final java.util.concurrent.ExecutorService mRawExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "PetalCamRaw");
                t.setPriority(Thread.NORM_PRIORITY);
                return t;
            });
    private boolean mRawSupported;
    private int mBoundFps = 30;
    private boolean mBoundVideoHdr;
    private boolean mBoundStab;

    private static final long ENGINE_START_TIMEOUT_MS = 4000L;

    private boolean mBound;
    private boolean mReleased;
    private boolean mEngineStartDone;
    // what the camera's actually bound with right now
    private int mBoundExtension = ExtensionMode.NONE;

    public CameraController(@NonNull Context context, @NonNull LifecycleOwner owner,
            @NonNull PreviewView previewView, @NonNull Listener listener) {
        mContext = context;
        mLifecycleOwner = owner;
        mPreviewView = previewView;
        mListener = listener;
        mExecutor = ContextCompat.getMainExecutor(context);
        mQrAnalyzer = new QrAnalyzer(
                text -> mExecutor.execute(() -> mListener.onQrDetected(text)));
        mAspectRatio = PetalCamPrefs.aspectRatio(context);
        mPhotoQuality = PetalCamPrefs.photoJpegQuality(context);
        mVideoQuality = PetalCamPrefs.videoQuality(context);
        mProfile = ProcessingProfile.of(PetalCamPrefs.processing(context));
        mRawWanted = PetalCamPrefs.raw(context);
        mMaxRes = PetalCamPrefs.maxResolution(context);
        mHdrEnabled = PetalCamPrefs.hdr(context);
        mVideoSig = videoSignature();
        mShake = new ShakeMeter(context);
    }

    /** Gyro on while the viewfinder is up, off in the background. */
    public void setActive(boolean active) {
        if (active) {
            mShake.start();
        } else {
            mShake.stop();
        }
    }

    /**
     * JPEG quality to ask the camera for. Whenever the shot will be decoded
     * and re-encoded anyway (a crop, Smooth, portrait, night stacking) the
     * camera hands over a 100% JPEG so our single re-encode starts from an
     * essentially uncompressed source; otherwise its JPEG is the final file.
     */
    private int cameraJpegQuality() {
        boolean reprocessed = mProfile.alwaysReprocesses()
                || !"4:3".equals(mAspectRatio)
                || MODE_NIGHT.equals(mMode) || MODE_PORTRAIT.equals(mMode);
        if (MODE_NIGHT.equals(mMode)) {
            // a dozen frames are held at once; 97 is visually lossless after averaging
            return 97;
        }
        return reprocessed ? 100 : mPhotoQuality;
    }

    private String mVideoSig;

    private String videoSignature() {
        return PetalCamPrefs.videoFps(mContext) + "/" + PetalCamPrefs.videoHdr(mContext) + "/"
                + PetalCamPrefs.videoStabilization(mContext) + "/"
                + PetalCamPrefs.videoHighBitrate(mContext);
    }

    @NonNull
    public ProcessingProfile profile() {
        return mProfile;
    }

    /** Natural / Smooth / Pure. Rebinds because the ISP modes live in the session. */
    public void setProcessing(@NonNull String look) {
        if (look.equals(mProfile.look)) {
            return;
        }
        mProfile = ProcessingProfile.of(look);
        if (mBound && mRecording == null) {
            bindCurrentMode(false);
        }
    }

    /** Video frame rate (24 / 30 / 60), applied on the next video binding. */
    public void setVideoFps(int fps) {
        String sig = videoSignature();
        if (sig.equals(mVideoSig)) {
            return;
        }
        mVideoSig = sig;
        mVideoExtrasRejected = false;
        if (MODE_VIDEO.equals(mMode) && mBound && mRecording == null) {
            mVideoCapture = null;
            bindCurrentMode(false);
        }
    }

    /** RAW (DNG) next to each photo. */
    public void setRaw(boolean on) {
        if (mRawWanted == on) {
            return;
        }
        mRawWanted = on;
        mRawRejected = false;
        if (mBound && mRecording == null && !MODE_VIDEO.equals(mMode)) {
            bindCurrentMode(false);
        }
    }

    public ExtensionBridge engine() {
        return mEngine;
    }

    public VendorCameraInfo vendorInfo() {
        return mVendorInfo;
    }

    public Lens lens() {
        return mLens;
    }

    public String mode() {
        return mMode;
    }

    public boolean isRecording() {
        return mRecording != null;
    }

    public void initialize() {
        // walks every camera over binder, keep that off the main thread
        mCaptureExecutor.execute(() -> {
            VendorCameraInfo info = VendorCameraBridge.detect(mContext);
            mExecutor.execute(() -> {
                mVendorInfo = info;
                if (!mReleased) startProvider();
            });
        });
    }

    private void startProvider() {
        ListenableFuture<ProcessCameraProvider> future =
                ProcessCameraProvider.getInstance(mContext);
        future.addListener(() -> {
            try {
                mProvider = future.get();
            } catch (Throwable t) {
                Log.e(TAG, "Provider init failed", t);
                mListener.onCameraError("Camera provider unavailable");
                return;
            }
            if (!PetalCamPrefs.engineStruckOut(mContext)) {
                mMain.postDelayed(mEngineGaveUp, ENGINE_START_TIMEOUT_MS);
                mEngine.initialize(mContext, mProvider, mExecutor, available -> {
                    finishEngineStart(available, mEngine.status());
                });
            } else {
                finishEngineStart(false, "disabled");
            }
        }, mExecutor);
    }

    // a stuck oem init can't get to keep the viewfinder black
    private void finishEngineStart(boolean available, String status) {
        if (mEngineStartDone || mReleased) {
            return;
        }
        mEngineStartDone = true;
        mMain.removeCallbacks(mEngineGaveUp);
        mEngineReady = available;
        mListener.onVendorInfo(mVendorInfo, status);
        bindCurrentMode(true);
    }

    private final Runnable mEngineGaveUp = () -> {
        Log.w(TAG, "Engine start timed out, going plain");
        finishEngineStart(false, "timed out");
    };


    public void setLens(Lens lens) {
        if (mLens == lens) {
            return;
        }
        mLens = lens;
        mTorch = false;
        // both lenses were already probed at init, no need to re-probe here;
        // skipping it keeps the switch to a single unbind/bind
        bindCurrentMode(false);
    }

    public void switchLens() {
        setLens(mLens == Lens.BACK ? Lens.FRONT : Lens.BACK);
    }

    public void setMode(@NonNull String mode) {
        // a persistent recording ignores unbinds, it would keep running headless
        if (mMode.equals(mode) || mRecording != null) {
            return;
        }
        mMode = mode;
        bindCurrentMode(false);
    }

    public void setAspectRatio(@NonNull String ratio) {
        // the sensor keeps streaming its full 4:3 frame; 16:9 and 1:1 are a
        // centre crop of it (preview and saved photo alike), so switching is
        // instant and simply zooms in, no rebind
        mAspectRatio = ratio;
        // crossing in or out of 4:3 changes whether we re-encode, and with it
        // the quality we want from the camera
        if (mBound && mRecording == null && !MODE_VIDEO.equals(mMode)
                && mImageCapture != null && cameraJpegQuality() != mBoundJpegQuality) {
            bindCurrentMode(false);
        }
    }

    /** Apply settings changed while the settings screen was open. */
    public void refreshQuality() {
        int photo = PetalCamPrefs.photoJpegQuality(mContext);
        String video = PetalCamPrefs.videoQuality(mContext);
        ProcessingProfile profile = ProcessingProfile.of(PetalCamPrefs.processing(mContext));
        boolean raw = PetalCamPrefs.raw(mContext);
        boolean maxRes = PetalCamPrefs.maxResolution(mContext);
        String sig = videoSignature();
        int engines = (PetalCamPrefs.RES_FULL.equals(PetalCamPrefs.resolutionMode(mContext))?8:0) | (PetalCamPrefs.autoNight(mContext)?4:0) | (PetalCamPrefs.rawEngine(mContext) ? 1 : 0) | (PetalCamPrefs.petalNight(mContext) ? 2 : 0);
        if (engines != mEnginePrefs || photo != mPhotoQuality || !video.equals(mVideoQuality)
                || !profile.look.equals(mProfile.look) || raw != mRawWanted
                || maxRes != mMaxRes || !sig.equals(mVideoSig)) {
            mEnginePrefs = engines;
            mPhotoQuality = photo;
            mVideoQuality = video;
            mProfile = profile;
            mRawWanted = raw;
            mMaxRes = maxRes;
            mVideoSig = sig;
            mMaxResRejected = false;
            mRawRejected = false;
            mVideoExtrasRejected = false;
            mPreview60Rejected = false;
            if (mBound && mRecording == null) bindCurrentMode(false);
        }
    }

    /** Toggle the OEM HDR pipeline in photo mode. */
    public void setHdrEnabled(boolean enabled) {
        if (mHdrEnabled != enabled) {
            mHdrEnabled = enabled;
            PetalCamPrefs.setHdr(mContext, enabled);
            if (MODE_PHOTO.equals(mMode) && mBound) {
                bindCurrentMode(false);
            }
        }
    }

    public CameraSelector baseSelector() {
        return mLens == Lens.FRONT ? CameraSelector.DEFAULT_FRONT_CAMERA
                : CameraSelector.DEFAULT_BACK_CAMERA;
    }

    private String lensTag() {
        return mLens == Lens.FRONT ? "front" : "back";
    }

    private int extensionModeFor(String mode) {
        switch (mode) {
            case MODE_PORTRAIT:
                return ExtensionMode.BOKEH;
            case MODE_NIGHT:
                return ExtensionMode.NIGHT;
            default:
                return ExtensionMode.NONE;
        }
    }

    private void bindCurrentMode(boolean probeEngine) {
        if (mProvider == null) {
            return;
        }
        final CameraSelector base = baseSelector();

        if (probeEngine && mEngineReady) {
            mEngine.probe(base, lensTag());
            // Re-probe the other lens so zoom chips and mode availability are warm.
            mEngine.probe(mLens == Lens.BACK ? CameraSelector.DEFAULT_FRONT_CAMERA
                    : CameraSelector.DEFAULT_BACK_CAMERA, mLens == Lens.BACK ? "front" : "back");
        }

        CameraSelector selector = base;
        int boundExt = ExtensionMode.NONE;
        // below 1x we need the physical wide cam, and oem extensions tend to
        // clamp zoom at 1.0, so drop them until we are back on the main lens
        boolean wantUltrawide = mPendingZoom < 0.95f;
        boolean stills = MODE_PHOTO.equals(mMode) || MODE_PRO.equals(mMode);
        // raw is a still-mode thing and oem extension sessions never carry it
        boolean wantRaw = mRawWanted && !mRawRejected && stills;
        // our HDR+-style RAW engine: Photo when enabled, Night unless the user
        // picked the phone's own night mode in settings. Where it runs it
        // replaces the OEM extension (HDR in Photo, Night in Night).
        mLight.reset();
        mMeterAfter=android.os.SystemClock.elapsedRealtime()+450;
        mAutoEligible=MODE_PHOTO.equals(mMode) && mLens==Lens.BACK && !wantUltrawide
                && !mRawWanted && !PetalCamPrefs.RES_FULL.equals(PetalCamPrefs.resolutionMode(mContext)) && !mRawEngineRejected && !mTorch
                && mFlashMode==ImageCapture.FLASH_MODE_OFF && !mProfile.isPure()
                && PetalCamPrefs.autoNight(mContext) && rawOnlySupported(base);
        if(!mAutoEligible)mAutoNight=false;
        boolean rawEngine = !mRawEngineRejected
                && ((MODE_PHOTO.equals(mMode) && (mAutoNight || PetalCamPrefs.rawEngine(mContext)))
                        || (MODE_NIGHT.equals(mMode) && PetalCamPrefs.petalNight(mContext)))
                && rawOnlySupported(base);
        int ext = mEngineReady ? extensionModeFor(mMode) : ExtensionMode.NONE;
        if (wantUltrawide && ext != ExtensionMode.NONE) {
            Log.i(TAG, "zoom " + mPendingZoom + " wants the wide cam, dropping extension");
            ext = ExtensionMode.NONE;
        }
        if (rawEngine && ext != ExtensionMode.NONE) {
            // the vendor session can't carry RAW: our burst is the photo
            Log.i(TAG, "raw engine takes " + mMode + ", dropping the OEM extension");
            ext = ExtensionMode.NONE;
        }
        mBoundUltrawide = wantUltrawide;
        if (ext != ExtensionMode.NONE) {
            selector = mEngine.selectorFor(base, lensTag(),
                    ext == ExtensionMode.BOKEH ? "Bokeh" : "Night", ext);
            boundExt = ext;
        } else if (!wantUltrawide && mMode.equals(MODE_PHOTO) && mHdrEnabled && mEngineReady
                && !wantRaw && !rawEngine && mProfile.allowsOemProcessing()
                && mEngine.isModeAvailable(lensTag(), "HDR")) {
            // Photo mode leans on the OEM HDR pipeline when it exists (never in Pure)
            selector = mEngine.selectorFor(base, lensTag(), "HDR", ExtensionMode.HDR);
            boundExt = ExtensionMode.HDR;
        }

        boolean triedZsl = false;
        mProvider.unbindAll();
        try {
            int targetRatio = MODE_VIDEO.equals(mMode)
                    ? AspectRatio.RATIO_16_9 : AspectRatio.RATIO_4_3;
            CameraCharacteristics chars = characteristicsForLens();
            Preview.Builder pb = new Preview.Builder().setTargetAspectRatio(targetRatio);
            // what auto exposure / focus are doing right now, for the Pro chips
            Camera2Interop.Extender<Preview> pe = new Camera2Interop.Extender<>(pb);
            pe.setSessionCaptureCallback(mLiveCallback);
            boolean video = MODE_VIDEO.equals(mMode);
            // faces drive exposure and focus (the Real Tone idea): a face never
            // gets blown out to suit a dark background. Not in Pro (you meter)
            // and not under an oem pipeline that runs its own 3A
            mFacePriority = !video && !MODE_PRO.equals(mMode) && boundExt == ExtensionMode.NONE
                    && !mPreview60Rejected && facePrioritySupported(chars);
            if (mFacePriority) {
                applyFacePriority(pe, chars);
            }

            if (video) {
                // a live recording belongs to this VideoCapture, so a lens flip
                // moves it to the new camera instead of building a new one
                if (mRecording == null || mVideoCapture == null) {
                    mVideoCapture = buildVideoCapture(selector, chars);
                }
                mPreview = pb.build();
                mPreview.setSurfaceProvider(mPreviewView.getSurfaceProvider());
                mImageCapture = null;
                mImageAnalysis = null;
                mRawBound = false;
                mCamera = mProvider.bindToLifecycle(mLifecycleOwner, selector, mPreview,
                        mVideoCapture);
            } else {
                // viewfinder up to 60 fps, but free to slow down in dim light so
                // auto exposure can use 1/30 s instead of cranking ISO. Set on the
                // HAL directly, not through CameraX's target frame rate, which also
                // limits every stream (the photo!) to sizes that can run at 60 fps.
                // Night keeps the slow range it sets on the still stream.
                mPreviewFps = 30;
                if (!MODE_NIGHT.equals(mMode) && !mPreview60Rejected) {
                    android.util.Range<Integer> range = previewFpsRange(chars);
                    if (range != null) {
                        pe.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                range);
                        mPreviewFps = range.getUpper();
                    }
                }
                mPreview = pb.build();
                mPreview.setSurfaceProvider(mPreviewView.getSurfaceProvider());
                ImageCapture.Builder icb = new ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .setJpegQuality(cameraJpegQuality())
                        .setFlashMode(mFlashMode);
                mBoundJpegQuality = cameraJpegQuality();
                mVideoCapture = null;

                boolean raw = false;
                boolean engine = rawEngine && boundExt == ExtensionMode.NONE;
                if (engine) {
                    // every frame comes back as a DNG; the "save RAW" switch
                    // then just keeps the base frame's DNG
                    icb.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW);
                } else if (wantRaw && boundExt == ExtensionMode.NONE) {
                    raw = rawSupported(selector);
                    if (raw) {
                        icb.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG);
                    }
                }
                // ask the plain lens, an oem hdr binding says no to raw by design
                mRawSupported = rawSupported(base);

                // full sensor output, not a stream friendly size. raw sessions and
                // oem extensions keep the regular sizes, they rarely take the big ones
                // night stacks the sensor's own binned frames: cleaner per frame
                // than 50 MP, and a dozen of them fit in memory
                boolean bigOutput = mMaxRes && !mMaxResRejected && !raw && !engine
                        && boundExt == ExtensionMode.NONE && !MODE_NIGHT.equals(mMode);
                if (engine || (MODE_NIGHT.equals(mMode) && boundExt == ExtensionMode.NONE)) {
                    icb.setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY);
                }
                if (MODE_PHOTO.equals(mMode) && !engine && !raw && boundExt == ExtensionMode.NONE) {
                    triedZsl = !mZslRejected && !bigOutput && mFlashMode == ImageCapture.FLASH_MODE_OFF
                            && !mTorch && mProvider.getCameraInfo(selector).isZslSupported();
                    icb.setCaptureMode(triedZsl ? ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
                            : ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY);
                }
                icb.setResolutionSelector(stillSelector(targetRatio, bigOutput));

                if (boundExt == ExtensionMode.NONE) {
                    Camera2Interop.Extender<ImageCapture> ie = new Camera2Interop.Extender<>(icb);
                    mProfile.applyIsp(ie, chars, false);
                    if (mFacePriority) {
                        applyFacePriority(ie, chars);
                    }
                    if (MODE_NIGHT.equals(mMode)) {
                        allowLongExposure(ie);
                    }
                    if (engine) {
                        // lens shading map goes into each DNG for the renderer
                        ie.setCaptureRequestOption(
                                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON);
                    }
                }
                mImageCapture = icb.build();
                mRawBound = raw;
                mRawEngineBound = engine;

                // qr scanning, unless the oem pipeline won't take a third stream or
                // a raw/full-res still stream already eats the bandwidth
                boolean analysis = !raw && !engine && !bigOutput
                        && (boundExt == ExtensionMode.NONE
                                || mEngine.supportsAnalysis(base, boundExt));
                if (analysis) {
                    mImageAnalysis = new ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .setTargetResolution(new android.util.Size(1280, 720))
                            .build();
                    mImageAnalysis.setAnalyzer(mAnalysisExecutor, mQrAnalyzer);
                    mCamera = mProvider.bindToLifecycle(mLifecycleOwner, selector, mPreview,
                            mImageCapture, mImageAnalysis);
                } else {
                    mImageAnalysis = null;
                    mCamera = mProvider.bindToLifecycle(mLifecycleOwner, selector, mPreview,
                            mImageCapture);
                }
            }

            mBound = true;
            mBoundExtension = boundExt;
            if (boundExt != ExtensionMode.NONE) watchExtension(mCamera);
            applyZoom(mPendingZoom);
            logBoundCamera();
            scheduleZoomVerify();
            mCamera.getCameraControl().enableTorch(mTorch);
            mListener.onCameraReady(buildInfo());
        } catch (Throwable t) {
            Log.e(TAG, "Bind failed", t);
            mBound = false;
            if (triedZsl) {
                mZslRejected = true;
                bindCurrentMode(false);
                return;
            }
            // a 60 fps viewfinder is the first thing to give up, before any
            // oem pipeline or resolution
            if (!mPreview60Rejected && !MODE_VIDEO.equals(mMode)) {
                Log.w(TAG, "preview fps / face priority rejected, retrying plain");
                mPreview60Rejected = true;
                bindCurrentMode(false);
                return;
            }
            // oem pipeline said no, a plain camera beats a dead viewfinder
            if (boundExt != ExtensionMode.NONE) {
                Log.w(TAG, "Extension bind failed, going plain");
                mEngineReady = false;
                bindCurrentMode(false);
                return;
            }
            // walk the ambitious bits back one at a time before giving up
            if (MODE_VIDEO.equals(mMode) && !mVideoExtrasRejected) {
                Log.w(TAG, "video extras rejected, retrying plain video");
                mVideoExtrasRejected = true;
                mVideoCapture = null;
                bindCurrentMode(false);
                return;
            }
            if (!MODE_VIDEO.equals(mMode) && mMaxRes && !mMaxResRejected) {
                Log.w(TAG, "full-res stream rejected, retrying regular size");
                mMaxResRejected = true;
                bindCurrentMode(false);
                return;
            }
            if (rawEngine && !mRawEngineRejected) {
                Log.w(TAG, "raw engine stream rejected, falling back to jpeg pipeline");
                mRawEngineRejected = true;
                bindCurrentMode(false);
                return;
            }
            if (wantRaw && !mRawRejected) {
                Log.w(TAG, "raw stream rejected, retrying jpeg only");
                mRawRejected = true;
                bindCurrentMode(false);
                return;
            }
            // nothing feeds it now, end the file while it can still be saved
            stopRecording();
            mListener.onCameraError("Could not start camera");
        }
    }

    private boolean rawOnlySupported(CameraSelector selector) {
        try {
            CameraInfo info = mProvider.getCameraInfo(selector);
            return ImageCapture.getImageCaptureCapabilities(info).getSupportedOutputFormats()
                    .contains(ImageCapture.OUTPUT_FORMAT_RAW);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean rawSupported(CameraSelector selector) {
        try {
            CameraInfo info = mProvider.getCameraInfo(selector);
            return ImageCapture.getImageCaptureCapabilities(info).getSupportedOutputFormats()
                    .contains(ImageCapture.OUTPUT_FORMAT_RAW_JPEG);
        } catch (Throwable t) {
            return false;
        }
    }

    private static androidx.camera.core.resolutionselector.ResolutionSelector stillSelector(
            int ratio, boolean bigOutput) {
        androidx.camera.core.resolutionselector.ResolutionSelector.Builder b =
                new androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                        .setAspectRatioStrategy(ratio == AspectRatio.RATIO_16_9
                                ? androidx.camera.core.resolutionselector.AspectRatioStrategy
                                        .RATIO_16_9_FALLBACK_AUTO_STRATEGY
                                : androidx.camera.core.resolutionselector.AspectRatioStrategy
                                        .RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(androidx.camera.core.resolutionselector
                                .ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY);
        if (bigOutput) {
            // unlocks the sensor's high-resolution sizes (e.g. a 50MP mode)
            b.setAllowedResolutionMode(androidx.camera.core.resolutionselector
                    .ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE);
        }
        return b.build();
    }

    /** Recorder + VideoCapture with the user's fps, HDR, stabilization and bitrate. */
    private VideoCapture<Recorder> buildVideoCapture(CameraSelector selector,
            @Nullable CameraCharacteristics chars) {
        List<Quality> qualities;
        int bitrate;
        boolean high = PetalCamPrefs.videoHighBitrate(mContext);
        int fps = mVideoExtrasRejected ? 30 : PetalCamPrefs.videoFps(mContext);
        switch (mVideoQuality) {
            case "uhd":
                qualities = Arrays.asList(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD);
                bitrate = high ? 90_000_000 : 50_000_000;
                break;
            case "hd":
                qualities = Arrays.asList(Quality.HD, Quality.SD);
                bitrate = high ? 16_000_000 : 10_000_000;
                break;
            default:
                qualities = Arrays.asList(Quality.FHD, Quality.HD, Quality.SD);
                bitrate = high ? 32_000_000 : 18_000_000;
        }
        if (fps == 60) {
            bitrate = Math.round(bitrate * 1.6f);
        } else if (fps == 24) {
            bitrate = Math.round(bitrate * 0.85f);
        }
        Recorder.Builder rb = new Recorder.Builder()
                .setQualitySelector(QualitySelector.fromOrderedList(qualities,
                        androidx.camera.video.FallbackStrategy.lowerQualityOrHigherThan(
                                Quality.SD)));
        if (!mVideoExtrasRejected) {
            rb.setTargetVideoEncodingBitRate(bitrate);
        }
        Recorder recorder = rb.build();
        VideoCapture.Builder<Recorder> vb = new VideoCapture.Builder<>(recorder);
        mBoundFps = 30;
        mBoundVideoHdr = false;
        mBoundStab = false;
        if (!mVideoExtrasRejected) {
            try {
                CameraInfo info = mProvider.getCameraInfo(selector);
                androidx.camera.video.VideoCapabilities caps = Recorder.getVideoCapabilities(info);
                if (PetalCamPrefs.videoHdr(mContext) && caps.getSupportedDynamicRanges()
                        .contains(androidx.camera.core.DynamicRange.HLG_10_BIT)) {
                    vb.setDynamicRange(androidx.camera.core.DynamicRange.HLG_10_BIT);
                    mBoundVideoHdr = true;
                }
                if (PetalCamPrefs.videoStabilization(mContext) && caps.isStabilizationSupported()) {
                    vb.setVideoStabilizationEnabled(true);
                    mBoundStab = true;
                }
                if (fps != 30 && supportsFps(chars, fps)) {
                    vb.setTargetFrameRate(new android.util.Range<>(fps, fps));
                    mBoundFps = fps;
                } else {
                    vb.setTargetFrameRate(new android.util.Range<>(30, 30));
                }
            } catch (Throwable t) {
                Log.w(TAG, "video capabilities unavailable", t);
            }
        }
        // same look as stills, minus the slow HIGH_QUALITY modes that drop frames
        mProfile.applyIsp(new Camera2Interop.Extender<>(vb), chars, true);
        return vb.build();
    }

    private boolean mFacePriority;

    private static boolean facePrioritySupported(@Nullable CameraCharacteristics c) {
        if (c == null) {
            return false;
        }
        int[] scenes = c.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES);
        if (scenes == null) {
            return false;
        }
        for (int m : scenes) {
            if (m == CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY) {
                return true;
            }
        }
        return false;
    }

    /** Face-priority 3A plus face statistics, on the repeating (preview) request. */
    private static void applyFacePriority(Camera2Interop.Extender<?> ext,
            @Nullable CameraCharacteristics c) {
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_MODE,
                CaptureRequest.CONTROL_MODE_USE_SCENE_MODE);
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE,
                CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY);
        int[] fd = c != null
                ? c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES) : null;
        if (fd != null) {
            int best = -1;
            for (int m : fd) {
                if (m == CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
                        || (m == CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL && best < 0)) {
                    best = m;
                }
            }
            if (best > 0) {
                ext.setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE, best);
            }
        }
    }

    /**
     * The widest AE range that tops out at 60 fps and may drop to 30 or
     * lower, e.g. [24, 60] or [15, 60]. Falls back to the widest range that
     * tops out at 30 when the sensor has no variable 60 fps range. A fixed
     * [60, 60] is never used for photos: it caps every frame at 1/60 s.
     */
    @Nullable
    private static android.util.Range<Integer> previewFpsRange(
            @Nullable CameraCharacteristics c) {
        if (c == null) {
            return null;
        }
        android.util.Range<Integer>[] ranges =
                c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) {
            return null;
        }
        android.util.Range<Integer> best60 = null;
        android.util.Range<Integer> best30 = null;
        for (android.util.Range<Integer> r : ranges) {
            int lo = r.getLower();
            int hi = r.getUpper();
            if (hi == 60 && lo <= 30 && lo >= 10
                    && (best60 == null || lo < best60.getLower())) {
                best60 = r;
            }
            if (hi == 30 && lo >= 10 && (best30 == null || lo < best30.getLower())) {
                best30 = r;
            }
        }
        return best60 != null ? best60 : best30;
    }

    private static boolean supportsFps(@Nullable CameraCharacteristics chars, int fps) {
        if (chars == null) {
            return false;
        }
        android.util.Range<Integer>[] ranges =
                chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) {
            return false;
        }
        for (android.util.Range<Integer> r : ranges) {
            if (r.getUpper() >= fps && r.getLower() <= fps) {
                return true;
            }
        }
        return false;
    }

    // let ae drop the frame rate so night frames can actually soak up some light
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void allowLongExposure(Camera2Interop.Extender<ImageCapture> extender) {
        try {
            CameraCharacteristics chars = characteristicsForLens();
            if (chars == null) {
                return;
            }
            android.util.Range<Integer>[] ranges =
                    chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (ranges == null || ranges.length == 0) {
                return;
            }
            android.util.Range<Integer> slowest = ranges[0];
            for (android.util.Range<Integer> range : ranges) {
                if (range.getLower() < slowest.getLower()
                        || (range.getLower().equals(slowest.getLower())
                                && range.getUpper() > slowest.getUpper())) {
                    slowest = range;
                }
            }
            extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slowest);
        } catch (Throwable t) {
            Log.d(TAG, "Long exposure unavailable", t);
        }
    }

    // oem sessions die after the bind's already returned fine, catch won't see it
    private void watchExtension(Camera camera) {
        camera.getCameraInfo().getCameraState().observe(mLifecycleOwner, state -> {
            if (state.getError() == null || camera != mCamera || !mEngineReady) {
                return;
            }
            Log.w(TAG, "Extension session died (" + state.getError().getCode() + "), going plain");
            mEngineReady = false;
            bindCurrentMode(false);
        });
    }

    /** CameraCharacteristics for the selected lens, resolved without binding. */
    private CameraCharacteristics characteristicsForLens() {
        try {
            android.hardware.camera2.CameraManager cm =
                    (android.hardware.camera2.CameraManager)
                            mContext.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                return null;
            }
            int want = mLens == Lens.FRONT
                    ? CameraCharacteristics.LENS_FACING_FRONT
                    : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == want) {
                    return c;
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "Characteristics lookup failed", t);
        }
        return null;
    }

    /** CameraCharacteristics for the bound camera, or null when not bound. */
    @Nullable
    public CameraCharacteristics characteristics() {
        try {
            if (mCamera == null) {
                return null;
            }
            return Camera2Interop.getCameraCharacteristics(mCamera.getCameraInfo());
        } catch (Throwable t) {
            return null;
        }
    }

    /** Live CameraControl, used by PRO mode. */
    @Nullable
    public CameraControl cameraControl() {
        return mCamera != null ? mCamera.getCameraControl() : null;
    }

    public Info buildInfo() {
        Info info = new Info();
        info.lensTag = lensTag();
        if (mCamera == null) {
            return info;
        }
        CameraInfo cameraInfo = mCamera.getCameraInfo();

        try {
            ZoomState zs = cameraInfo.getZoomState().getValue();
            if (zs != null) {
                info.minZoomRatio = zs.getMinZoomRatio();
                info.maxZoomRatio = zs.getMaxZoomRatio();
                info.zoomChips = buildZoomChips(zs.getMinZoomRatio(), zs.getMaxZoomRatio());
            }
        } catch (Throwable t) {
            Log.d(TAG, "Zoom state unavailable", t);
        }
        try {
            info.flashAvailable = cameraInfo.hasFlashUnit();
        } catch (Throwable ignored) {
        }
        try {
            ExposureState es = cameraInfo.getExposureState();
            info.exposureMin = es.getExposureCompensationRange().getLower();
            info.exposureMax = es.getExposureCompensationRange().getUpper();
        } catch (Throwable ignored) {
        }
        // Tap to focus is exposed whenever the camera reports an AF mode.
        info.focusAvailable = true;
        if (mEngineReady) {
            info.extensionModes = mEngine.enabledModes(lensTag());
        }
        info.look = mProfile.look;
        info.rawSupported = mRawSupported;
        info.rawActive = mRawBound || (mRawEngineBound && mRawWanted);
        info.rawEngine = mRawEngineBound && (!mAutoNight || PetalCamPrefs.rawEngine(mContext));
        try {
            if (mImageCapture != null && mImageCapture.getResolutionInfo() != null) {
                info.captureSize = mImageCapture.getResolutionInfo().getResolution();
            }
        } catch (Throwable ignored) {
        }
        info.videoFps = mBoundFps;
        info.previewFps = mPreviewFps;
        info.videoHdr = mBoundVideoHdr;
        info.videoStabilized = mBoundStab;
        return info;
    }

    private static List<Float> buildZoomChips(float min, float max) {
        List<Float> chips = new ArrayList<>();
        if (min < 0.95f) {
            chips.add(round2(Math.max(min, 0.5f)));
        }
        chips.add(1f);
        if (max >= 1.9f) {
            chips.add(2f);
        }
        if (max >= 2.9f) {
            chips.add(3f);
        }
        if (max >= 4.9f) {
            chips.add(5f);
        }
        if (max > chips.get(chips.size() - 1) + 0.1f) {
            chips.add(round2(max));
        }
        return chips;
    }

    private static float round2(float v) {
        return Math.round(v * 10f) / 10f;
    }

    public void setZoomRatio(float ratio) {
        mPendingZoom = ratio;
        // crossing the 1x line flips which pipeline we need, rebind for it
        boolean wantUltrawide = ratio < 0.95f;
        // video has no extension to drop, and a rebind here would hiccup the file
        if (mBound && wantUltrawide != mBoundUltrawide && !MODE_VIDEO.equals(mMode)) {
            Log.i(TAG, "zoom line crossed, rebinding for "
                    + (wantUltrawide ? "wide" : "main"));
            bindCurrentMode(false);
            return;
        }
        applyZoom(ratio);
    }

    private void applyZoom(float ratio) {
        if (!mBound || mCamera == null) {
            return;
        }
        try {
            ZoomState zs = mCamera.getCameraInfo().getZoomState().getValue();
            if (zs == null) {
                return;
            }
            float clamped = Math.max(zs.getMinZoomRatio(), Math.min(zs.getMaxZoomRatio(), ratio));
            if (Math.abs(clamped - ratio) > 0.01f) {
                Log.i(TAG, "zoom " + ratio + " got clamped to " + clamped
                        + " (range " + zs.getMinZoomRatio() + ".." + zs.getMaxZoomRatio() + ")");
            }
            mCamera.getCameraControl().setZoomRatio(clamped);
            // keep what the user asked for, the range can lie while rebinding
            mPendingZoom = ratio;
            mLastZoom = clamped;
        } catch (Throwable t) {
            Log.d(TAG, "Zoom failed", t);
        }
    }

    /** Re-push the zoom after the camera quietly reopened (gallery, resume) */
    public void reapplyZoom() {
        scheduleZoomVerify();
    }

    private void scheduleZoomVerify() {
        mMain.removeCallbacks(mZoomVerify);
        mMain.postDelayed(mZoomVerify, 700);
    }

    private final Runnable mZoomVerify = () -> {
        if (!mBound || mCamera == null) {
            return;
        }
        try {
            ZoomState zs = mCamera.getCameraInfo().getZoomState().getValue();
            if (zs == null) {
                return;
            }
            if (Math.abs(zs.getZoomRatio() - mPendingZoom) > 0.05f) {
                Log.i(TAG, "zoom drifted to " + zs.getZoomRatio()
                        + ", forcing " + mPendingZoom);
                mCamera.getCameraControl().setZoomRatio(mPendingZoom);
            }
        } catch (Throwable t) {
            Log.w(TAG, "zoom verify failed", t);
        }
    };

    /** Dump what camera we actually landed on, cheap proof for the uw debate */
    private void logBoundCamera() {
        try {
            String id = "?";
            String focal = "?";
            try {
                androidx.camera.camera2.interop.Camera2CameraInfo c2 =
                        androidx.camera.camera2.interop.Camera2CameraInfo
                                .from(mCamera.getCameraInfo());
                id = c2.getCameraId();
                float[] lens = c2.getCameraCharacteristic(
                        android.hardware.camera2.CameraCharacteristics
                                .LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                focal = java.util.Arrays.toString(lens);
            } catch (Throwable ignored) {
            }
            ZoomState zs = mCamera.getCameraInfo().getZoomState().getValue();
            Log.i(TAG, "bound camera id=" + id
                    + " focal=" + focal
                    + " zoomRange=" + (zs != null
                            ? zs.getMinZoomRatio() + ".." + zs.getMaxZoomRatio() : "?")
                    + " zoom=" + (zs != null ? zs.getZoomRatio() : 0f)
                    + " mode=" + mMode
                    + " lens=" + lensTag());
        } catch (Throwable t) {
            Log.w(TAG, "camera log failed", t);
        }
    }

    public void setFlashMode(int flashMode) {
        boolean changed=mFlashMode!=flashMode;
        mFlashMode = flashMode;
        if(changed && MODE_PHOTO.equals(mMode) && mBound && !mShotBusy){
            if(mAutoNight){bindCurrentMode(false);return;}
            if(flashMode!=ImageCapture.FLASH_MODE_OFF)mAutoEligible=false;
            else if(PetalCamPrefs.autoNight(mContext)){bindCurrentMode(false);return;}
        }
        if (mImageCapture != null) {
            mImageCapture.setFlashMode(flashMode);
        }
    }

    public int flashMode() {
        return mFlashMode;
    }

    public void setTorch(boolean on) {
        boolean changed=mTorch!=on;
        mTorch = on;
        if(changed && MODE_PHOTO.equals(mMode) && mBound && !mShotBusy && (mAutoNight || !on)){
            bindCurrentMode(false);return;
        }
        if(on)mAutoEligible=false;
        if (mCamera != null) {
            mCamera.getCameraControl().enableTorch(on);
        }
    }

    public void setExposureIndex(int index) {
        if (mCamera != null) {
            mCamera.getCameraControl().setExposureCompensationIndex(index);
        }
    }

    public void tapToFocus(float x, float y) {
        if (mCamera == null || mPreviewView == null) {
            return;
        }
        try {
            MeteringPoint point = mPreviewView.getMeteringPointFactory().createPoint(x, y);
            FocusMeteringAction action = new FocusMeteringAction.Builder(
                    point, FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS)
                    .build();
            mCamera.getCameraControl().startFocusAndMetering(action)
                    .addListener(() -> mListener.onFocusResult(true), mExecutor);
        } catch (Throwable t) {
            Log.d(TAG, "Focus failed", t);
            mListener.onFocusResult(false);
        }
    }

    /** Tap and hold: pin AE and AF on that point until something taps again. */
    public void lockFocusAndExposure(float x, float y) {
        if (mCamera == null || mPreviewView == null) {
            return;
        }
        try {
            MeteringPoint point = mPreviewView.getMeteringPointFactory().createPoint(x, y);
            FocusMeteringAction action = new FocusMeteringAction.Builder(
                    point, FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE)
                    .setLockingMode(FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE)
                    .disableAutoCancel()
                    .build();
            mCamera.getCameraControl().startFocusAndMetering(action)
                    .addListener(() -> mListener.onFocusResult(true), mExecutor);
        } catch (Throwable t) {
            Log.d(TAG, "AE/AF lock failed", t);
            mListener.onFocusResult(false);
        }
    }

    public void unlockFocusAndExposure() {
        if (mCamera == null) {
            return;
        }
        try {
            mCamera.getCameraControl().cancelFocusAndMetering();
        } catch (Throwable t) {
            Log.d(TAG, "AE/AF unlock failed", t);
        }
    }

    public void takePhoto() {
        if (mImageCapture == null || !mBound) {
            mListener.onPhotoSaved(null, false);
            return;
        }
        if (mRawEngineBound) {
            mListener.onCaptureStarted();
            MediaSaver.Meta rawMeta = buildCaptureMeta();
            rawMeta.baseName = MediaSaver.newBaseName() + (mAutoNight ? "_AutoNight" : MODE_NIGHT.equals(mMode) ? "_Night" : "_Photo");
            rawMeta.startedMs = android.os.SystemClock.elapsedRealtime();
            RawPipeline.note(mContext, rawMeta.baseName + " capture started");
            takeRawEngine(rawMeta);
            return;
        }
        // a real vendor night pipeline does its own stacking, one shot is enough there
        if (MODE_NIGHT.equals(mMode) && mBoundExtension == ExtensionMode.NONE) {
            mListener.onCaptureStarted();
            MediaSaver.Meta nightMeta = buildCaptureMeta();
            nightMeta.baseName = MediaSaver.newBaseName();
            takeNight(nightMeta);
            return;
        }
        mListener.onCaptureStarted();
        final MediaSaver.Meta meta = buildCaptureMeta();
        meta.baseName = MediaSaver.newBaseName();
        meta.sharpen = mProfile.sharpenAmount();
        if (mRawBound) {
            takeRawPlusJpeg(meta);
            return;
        }
        // first frame decides the rest: its ISO says how dim it is, the zoom
        // says whether super-res can help, the gyro says whether it's shaky
        final boolean quick = MODE_PHOTO.equals(mMode) && !PetalCamPrefs.rawEngine(mContext);
        final ImageCapture capture = mImageCapture;
        capture.takePicture(mCaptureExecutor, new ImageCapture.OnImageCapturedCallback() {
            @Override
            public void onCaptureSuccess(@NonNull ImageProxy image) {
                int rotation = image.getImageInfo().getRotationDegrees();
                byte[] jpeg = MediaSaver.toJpegBytes(image);
                if (jpeg == null) {
                    mExecutor.execute(() -> mListener.onPhotoSaved(null, false));
                    return;
                }
                BurstPlan plan = quick ? null : planBurst(jpeg);
                if (plan == null) {
                    deliverJpeg(jpeg, rotation, meta);
                    return;
                }
                Log.i(TAG, "burst: " + plan.kind + " x" + plan.frames + " sample=" + plan.sample
                        + " upscale=" + plan.upscale);
                mExecutor.execute(() -> mListener.onBurst(plan.kind, plan.frames));
                List<byte[]> frames = new ArrayList<>();
                List<Integer> rotations = new ArrayList<>();
                frames.add(jpeg);
                rotations.add(rotation);
                takeBurstFrame(capture, plan, frames, rotations, meta);
            }

            @Override
            public void onError(@NonNull ImageCaptureException exception) {
                Log.e(TAG, "Capture failed", exception);
                mExecutor.execute(() -> mListener.onPhotoSaved(null, false));
            }
        });
    }

    // ---- RAW engine -----------------------------------------------------

    /**
     * Burst of RAW frames into temp DNGs, then merge + render on a worker.
     * Photo: auto exposure locked across the burst, 1 frame in Pure, 3-8 in
     * Natural by light, a couple more in Smooth. Night: the motion-metered
     * manual exposure and 6-12 frames.
     */
    private void takeRawEngine(MediaSaver.Meta meta) {
        final ImageCapture capture = mImageCapture;
        final CameraControl control = cameraControl();
        final boolean automatic=mAutoNight && MODE_PHOTO.equals(mMode);
        final boolean night = automatic || MODE_NIGHT.equals(mMode);
        // what you were looking at: the brightness reference for the render,
        // and (full size) the instant stand-in photo while it develops
        Bitmap ref = null;
        Bitmap full = null;
        try {
            if (!night || automatic) full = mPreviewView.getBitmap();
            if (full != null) {
                float k = (automatic ? 320f : 480f) / Math.max(full.getWidth(), full.getHeight());
                ref = k < 1f ? Bitmap.createScaledBitmap(full, Math.round(full.getWidth() * k),
                        Math.round(full.getHeight() * k), true) : full;
            }
        } catch (Throwable ignored) {
        }
        final Bitmap preview = ref;
        if (full != null && full != ref) full.recycle();
        int frames;
        CaptureRequestOptionsHolder opts = new CaptureRequestOptionsHolder();
        if (night) {
            NightPlan plan = planNight();
            frames = automatic ? 3 : plan.frames;
            if (plan.manual) {
                opts.manual = true;
                opts.iso = plan.iso;
                opts.exposureNs = plan.exposureNs;
            }

        } else {
            // as few frames as the light allows: every frame is capture time
            int iso = mLiveIso;
            frames = iso > 800 ? 3 : 2;
            // shaky hands: a shorter shutter per frame (gyro-metered), the
            // lost light made up by ISO and a frame or two more in the merge
            NightPlan pp = planPhotoShake(frames);
            if (pp != null) {
                opts.manual = true;
                opts.iso = pp.iso;
                opts.exposureNs = pp.exposureNs;
                frames = pp.frames;
            }

        }
        // Both renderers cap large inputs at three frames.
        if (capture.getResolutionInfo() != null) {
            android.util.Size size = capture.getResolutionInfo().getResolution();
            if ((long) size.getWidth() * size.getHeight() > 20_000_000L) frames = Math.min(frames, 3);
        }
        final int total = frames;
        if (night && !automatic) mListener.onNightBurst(total, opts.manual ? total * opts.exposureNs / 1e9f : 0f);
        else mListener.onBurst("raw", total);
        mRawFrameMs = opts.manual ? opts.exposureNs / 1_000_000L : 0L;
        final File dir = new File(mContext.getCacheDir(), "rawburst");
        dir.mkdirs();
        final List<File> files = new ArrayList<>();
        final int rotation = currentRotation();
        Runnable go = () -> queueRawFrames(capture, dir, meta, total, files, control, preview,
                rotation, night);
        if (control != null && (opts.manual || total > 1)) {
            try {
                androidx.camera.camera2.interop.CaptureRequestOptions.Builder b =
                        new androidx.camera.camera2.interop.CaptureRequestOptions.Builder();
                if (opts.manual) {
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                            CaptureRequest.CONTROL_AE_MODE_OFF);
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, opts.iso);
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME,
                            opts.exposureNs);
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION,
                            opts.exposureNs);
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true);
                } else {
                    // same exposure for every frame, so they merge cleanly
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true);
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true);
                }
                if (oisAvailable()) {
                    // optical stabilisation steadies each frame against the hand
                    b.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
                }
                com.google.common.util.concurrent.ListenableFuture<Void> applied =
                        androidx.camera.camera2.interop.Camera2CameraControl.from(control)
                                .setCaptureRequestOptions(b.build());
                java.util.concurrent.atomic.AtomicBoolean dispatched = new java.util.concurrent.atomic.AtomicBoolean();
                Runnable once = () -> {
                    if (dispatched.compareAndSet(false, true)) go.run();
                };
                mMain.postDelayed(once, Math.max(350L, 150L + 3 * mRawFrameMs));
                applied.addListener(() -> {
                    mMain.removeCallbacks(once);
                    once.run();
                }, mExecutor);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "exposure lock refused", t);
            }
        }
        go.run();
    }

    private boolean oisAvailable() {
        try {
            CameraCharacteristics c = characteristics();
            int[] m = c == null ? null
                    : c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
            if (m != null) {
                for (int v : m) {
                    if (v == CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // blur budget per Photo frame, in output pixels: tighter than Night,
    // daytime-ish shots are judged at full size
    private static final double PHOTO_BLUR_PX = 1.5;
    private static final double PHOTO_MIN_T = 1.0 / 250;
    private static final int PHOTO_MAX_FRAMES = 3;

    /**
     * Photo under a shaky hand: when the shutter auto picked would smear more
     * than ~1.5 px at the gyro's current speed, shorten it to the blur-safe
     * time and raise ISO to keep the same brightness; more frames go into
     * the merge to win back the extra noise. Null when auto's shutter is
     * already safe (or anything is unknown).
     */
    @Nullable
    private NightPlan planPhotoShake(int baseFrames) {
        CameraCharacteristics c = characteristics();
        int liveIso = mLiveIso;
        long liveExp = mLiveExposureNs;
        if (c == null || liveIso <= 0 || liveExp <= 0
                || mFlashMode != ImageCapture.FLASH_MODE_OFF || mTorch) {
            return null;
        }
        try {
            android.util.Range<Integer> isoR =
                    c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            android.util.SizeF phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            if (isoR == null || focal == null || focal.length == 0 || phys == null) {
                return null;
            }
            int outW = 4000;
            try {
                if (mImageCapture != null && mImageCapture.getResolutionInfo() != null) {
                    android.util.Size sz = mImageCapture.getResolutionInfo().getResolution();
                    outW = Math.max(sz.getWidth(), sz.getHeight());
                }
            } catch (Throwable ignored) {
            }
            double fPx = focal[0] / Math.max(phys.getWidth(), phys.getHeight()) * outW
                    * Math.max(1f, mPendingZoom);
            // OIS takes out most of the slow hand sway; count it as ~3x
            double omega = Math.max(0.002, mShake.level()) / (oisAvailable() ? 3.0 : 1.0);
            double tAuto = liveExp / 1e9;
            double tSafe = Math.max(PHOTO_MIN_T, PHOTO_BLUR_PX / (omega * fPx));
            if (tSafe >= tAuto * 0.8) {
                return null;                          // auto's shutter is fine
            }
            double k = tAuto / tSafe;                 // light lost per frame
            int iso = (int) Math.round(liveIso * k);
            if (iso > isoR.getUpper()) {
                iso = isoR.getUpper();
                tSafe = Math.min(tAuto, liveIso * tAuto / iso);
                k = tAuto / tSafe;
            }
            if (k < 1.25) {
                return null;
            }
            NightPlan p = new NightPlan();
            p.manual = true;
            p.iso = iso;
            p.exposureNs = Math.round(tSafe * 1e9);
            p.frames = Math.min(PHOTO_MAX_FRAMES, (int) Math.ceil(baseFrames * Math.sqrt(k)));
            Log.i(TAG, "photo shake plan: shake=" + mShake.level() + " t 1/" + Math.round(1 / tAuto)
                    + " -> 1/" + Math.round(1 / tSafe) + " iso " + liveIso + " -> " + iso
                    + " frames " + baseFrames + " -> " + p.frames);
            return p;
        } catch (Throwable t) {
            Log.w(TAG, "photo shake plan failed", t);
            return null;
        }
    }

    // per-frame exposure of the RAW burst in flight, so the watchdog waits long enough
    private volatile long mRawFrameMs;

    private static final class CaptureRequestOptionsHolder {
        boolean manual;
        int iso;
        long exposureNs;
    }

    /** Clockwise degrees to turn the sensor image upright for the current target rotation. */
    private int currentRotation() {
        try {
            return mCamera.getCameraInfo().getSensorRotationDegrees(
                    mImageCapture.getTargetRotation());
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * Frames back to back, two in flight: the next exposure is requested as
     * soon as the current one starts capturing, not after its DNG has been
     * written, so the burst spans far less time and the hand drifts less
     * between frames. (Queuing every frame at once stalled after the first
     * RAW frame on the test phone; two in flight is the middle ground.) If a
     * pipelined frame ever times out, pipelining is turned off for the rest
     * of the session and frames go one at a time. A watchdog finishes the
     * shot with whatever arrived, so nothing can hang.
     */
    private void queueRawFrames(ImageCapture capture, File dir, MediaSaver.Meta meta, int total,
            List<File> files, @Nullable CameraControl control, @Nullable Bitmap preview,
            int rotation, boolean night) {
        final java.util.concurrent.atomic.AtomicBoolean finished =
                new java.util.concurrent.atomic.AtomicBoolean();
        final List<File> got = java.util.Collections.synchronizedList(files);
        final Runnable finish = () -> {
            if (finished.compareAndSet(false, true)) {
                // off the main thread: prepare the processing job
                mCaptureExecutor.execute(() -> finishRawEngine(new ArrayList<>(got), control,
                        meta, preview, rotation, night));
            }
        };
        RawBurstState st = new RawBurstState(capture, dir, meta, total, got, finish, finished);
        st.tStart = android.os.SystemClock.uptimeMillis();
        mMain.post(() -> issueRawFrame(st));
    }

    // off after a pipelined stall, for the rest of the session
    private static volatile boolean sRawPipelineOk = true;

    private static final class RawBurstState {
        final ImageCapture capture;
        final File dir;
        final MediaSaver.Meta meta;
        final int total;
        final List<File> files;
        final Runnable finish;
        final java.util.concurrent.atomic.AtomicBoolean finished;
        int issued;          // main thread only
        int inFlight;        // main thread only
        long tStart;

        RawBurstState(ImageCapture capture, File dir, MediaSaver.Meta meta, int total,
                List<File> files, Runnable finish,
                java.util.concurrent.atomic.AtomicBoolean finished) {
            this.capture = capture;
            this.dir = dir;
            this.meta = meta;
            this.total = total;
            this.files = files;
            this.finish = finish;
            this.finished = finished;
        }
    }

    /** Main thread: request the next frame of the burst, if any are left. */
    private void issueRawFrame(RawBurstState st) {
        if (st.finished.get()) {
            return;
        }
        if (mImageCapture != st.capture) {
            st.finish.run();
            return;
        }
        if (st.issued >= st.total) {
            return;
        }
        final int idx = st.issued++;
        st.inFlight++;
        final boolean pipelined = st.inFlight > 1;
        final File out = new File(st.dir, st.meta.baseName + "_" + idx + ".dng");
        final java.util.concurrent.atomic.AtomicBoolean started =
                new java.util.concurrent.atomic.AtomicBoolean();
        // a frame (exposure + DNG write) that takes longer than this is stuck
        final Runnable watchdog = () -> {
            Log.w(TAG, "raw frame " + idx + " timed out" + (pipelined ? " (pipelined)" : "")
                    + ", finishing with " + st.files.size());
            if (st.finished.get()) return;
            RawPipeline.note(mContext, st.meta.baseName + " frame timeout " + idx);
            if (pipelined || st.inFlight > 1) {
                sRawPipelineOk = false;
            }
            st.finish.run();
        };
        mMain.postDelayed(watchdog, 4000 + 2 * mRawFrameMs + (pipelined ? 2000 : 0));
        try {
            st.capture.takePicture(new ImageCapture.OutputFileOptions.Builder(out).build(),
                    mCaptureExecutor, new ImageCapture.OnImageSavedCallback() {
                        @Override
                        public void onCaptureStarted() {
                            // the sensor has this frame: ask for the next one now
                            if (sRawPipelineOk && started.compareAndSet(false, true)) {
                                mMain.post(() -> {
                                    if (st.inFlight < 2) {
                                        issueRawFrame(st);
                                    }
                                });
                            }
                        }

                        @Override
                        public void onImageSaved(@NonNull ImageCapture.OutputFileResults r) {
                            mMain.removeCallbacks(watchdog);
                            if (st.finished.get()) {
                                out.delete();
                                return;
                            }
                            st.files.add(out);
                            final int done = st.files.size();
                            if (done < st.total) mExecutor.execute(() -> mListener.onBurstProgress(done, st.total));
                            mMain.post(() -> {
                                st.inFlight--;
                                if (done >= st.total) {
                                    Log.i(TAG, "raw burst of " + st.total + " took "
                                            + (android.os.SystemClock.uptimeMillis() - st.tStart)
                                            + "ms" + (sRawPipelineOk ? " (pipelined)" : ""));
                                    st.finish.run();
                                } else if (st.inFlight == 0 || !started.get()) {
                                    issueRawFrame(st);
                                }
                            });
                        }

                        @Override
                        public void onError(@NonNull ImageCaptureException e) {
                            mMain.removeCallbacks(watchdog);
                            Log.e(TAG, "raw frame " + idx + " failed", e);
                            RawPipeline.note(mContext, st.meta.baseName + " frame " + idx + " CameraX error " + e.getImageCaptureError());
                            out.delete();
                            st.finish.run();
                        }
                    });
        } catch (Throwable t) {
            mMain.removeCallbacks(watchdog);
            Log.e(TAG, "could not take raw frame " + idx, t);
            st.finish.run();
        }
    }

    private void finishRawEngine(List<File> files, @Nullable CameraControl control,
            MediaSaver.Meta meta, @Nullable Bitmap preview,
            int rotation, boolean night) {
        if (control != null) {
            mMain.post(() -> {
                try {
                    androidx.camera.camera2.interop.Camera2CameraControl.from(control)
                            .clearCaptureRequestOptions();
                } catch (Throwable ignored) {
                }
            });
        }
        if (files.isEmpty()) {
            RawPipeline.note(mContext, meta.baseName + " FAILED no DNG received");
            mExecutor.execute(() -> mListener.onPhotoSaved(null, false));
            return;
        }
        final boolean mirror = mLens == Lens.FRONT && PetalCamPrefs.mirrorFront(mContext);
        final boolean watermark = PetalCamPrefs.watermark(mContext);
        final double[] loc = PetalCamPrefs.location(mContext)
                ? LocationProvider.lastKnown(mContext) : null;
        final String aspect = mAspectRatio;
        final int quality = mPhotoQuality;
        final ProcessingProfile profile = mProfile;
        final boolean keepDng = mRawWanted;
        // Release after restoring the camera controls and snapshotting settings.
        mExecutor.execute(() -> mListener.onBurstProgress(files.size(), files.size()));
        long queued = android.os.SystemClock.elapsedRealtime();
        RawPipeline.note(mContext, meta.baseName + " received " + files.size() + " frames in " + (queued-meta.startedMs) + "ms");
        mRawExecutor.execute(() -> {
            long start = android.os.SystemClock.elapsedRealtime();
            RawPipeline.note(mContext, meta.baseName + " developing");
            MediaSaver.Result result = RawPipeline.process(mContext, files, preview, rotation,
                    mirror, watermark, loc != null ? loc[0] : null, loc != null ? loc[1] : null,
                    aspect, quality, profile, night, keepDng, meta, null);
            final String why = RawPipeline.lastError();
            RawPipeline.note(mContext, meta.baseName + " capture " + (queued-meta.startedMs)
                    + "ms, queue " + (start-queued) + "ms, end-to-end "
                    + (android.os.SystemClock.elapsedRealtime()-meta.startedMs) + "ms " + RawPipeline.lastReport());
            mExecutor.execute(() -> {
                if (!result.ok) {
                    mListener.onCameraError("Couldn't develop the photo"
                            + (why != null ? ": " + why : ""));
                }
                mListener.onPhotoProcessed(result.ok ? result.uri : null, result.ok);
            });
        });
    }

    /** What a burst is for and how its frames get combined. */
    static final class BurstPlan {
        static final String STEADY = "steady";
        static final String MERGE = "merge";
        static final String SUPER_RES = "superres";
        String kind;
        int frames;
        int sample = 1;
        float upscale = 1f;
    }

    // above this ISO a single frame needs real smoothing, a merge does better
    private static final int DIM_ISO = 640;
    private static final int DARK_ISO = 2000;
    private static final float SUPER_RES_ZOOM = 1.8f;
    private static final int BIG_FRAME_PX = 30_000_000;

    @Nullable
    private BurstPlan planBurst(byte[] firstJpeg) {
        boolean photoish = MODE_PHOTO.equals(mMode) || MODE_PORTRAIT.equals(mMode);
        // Pure is one exposure, full stop: no merge, no steady burst, no super-res
        if (!photoish || mBoundExtension != ExtensionMode.NONE || mProfile.isPure()) {
            return null;
        }
        int iso = MediaSaver.isoOf(firstJpeg);
        long px = framePixels(firstJpeg);
        boolean big = px > BIG_FRAME_PX;
        String res = PetalCamPrefs.resolutionMode(mContext);
        boolean front = mLens == Lens.FRONT;
        // 1. zoomed in on the main/tele lens: super-res from hand shake
        if (!front && mPendingZoom >= SUPER_RES_ZOOM && PetalCamPrefs.superRes(mContext)
                && !mProfile.isPure()) {
            BurstPlan p = new BurstPlan();
            p.kind = BurstPlan.SUPER_RES;
            p.frames = 4;
            // a 50 MP zoomed frame is an upscale already: bin it, then rebuild 1.5x
            p.sample = big ? 2 : 1;
            p.upscale = 1.5f;
            return p;
        }
        // 2. dim: merge instead of smoothing, binned unless the user wants full size
        if (iso >= DIM_ISO && PetalCamPrefs.detailMerge(mContext)) {
            BurstPlan p = new BurstPlan();
            p.kind = BurstPlan.MERGE;
            p.frames = iso >= DARK_ISO ? 6 : 4;
            p.sample = big && !PetalCamPrefs.RES_FULL.equals(res) ? 2 : 1;
            return p;
        }
        // 3. bright but shaky: keep the crispest of three
        if (PetalCamPrefs.steadyShot(mContext) && mShake.isShaky()) {
            BurstPlan p = new BurstPlan();
            p.kind = BurstPlan.STEADY;
            p.frames = STEADY_FRAMES;
            return p;
        }
        return null;
    }

    private static long framePixels(byte[] jpeg) {
        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        return (long) Math.max(0, o.outWidth) * Math.max(0, o.outHeight);
    }

    private void takeBurstFrame(ImageCapture capture, BurstPlan plan, List<byte[]> frames,
            List<Integer> rotations, MediaSaver.Meta meta) {
        if (frames.size() >= plan.frames || mImageCapture != capture) {
            finishBurst(plan, frames, rotations, meta);
            return;
        }
        capture.takePicture(mCaptureExecutor, new ImageCapture.OnImageCapturedCallback() {
            @Override
            public void onCaptureSuccess(@NonNull ImageProxy image) {
                int rotation = image.getImageInfo().getRotationDegrees();
                byte[] jpeg = MediaSaver.toJpegBytes(image);
                if (jpeg == null) {
                    finishBurst(plan, frames, rotations, meta);
                    return;
                }
                frames.add(jpeg);
                rotations.add(rotation);
                final int done = frames.size();
                mExecutor.execute(() -> mListener.onBurstProgress(done, plan.frames));
                takeBurstFrame(capture, plan, frames, rotations, meta);
            }

            @Override
            public void onError(@NonNull ImageCaptureException exception) {
                Log.w(TAG, "burst frame failed", exception);
                finishBurst(plan, frames, rotations, meta);
            }
        });
    }

    private void finishBurst(BurstPlan plan, List<byte[]> frames, List<Integer> rotations,
            MediaSaver.Meta meta) {
        int best = frames.size() == 1 ? 0 : SharpnessPicker.sharpest(frames);
        if (BurstPlan.STEADY.equals(plan.kind) || frames.size() < 2) {
            Log.i(TAG, "steady shot kept frame " + best + " of " + frames.size());
            deliverJpeg(frames.get(best), rotations.get(best), meta);
            return;
        }
        boolean front = mLens == Lens.FRONT;
        boolean mirror = front && PetalCamPrefs.mirrorFront(mContext);
        double[] loc = PetalCamPrefs.location(mContext)
                ? LocationProvider.lastKnown(mContext) : null;
        byte[] baseJpeg = frames.get(best);
        int iso = MediaSaver.isoOf(baseJpeg);
        // averaging N frames already removed ~sqrt(N) of the noise, so the
        // single-frame smoothing would now only cost detail: keep a trace of it
        float denoise = mProfile.denoiseStrength(iso, mPendingZoom < 0.95f, front)
                / (float) Math.sqrt(frames.size());
        boolean portrait = MODE_PORTRAIT.equals(mMode)
                && mBoundExtension != ExtensionMode.BOKEH;
        meta.mode = mMode + "+" + plan.kind.toUpperCase(Locale.US) + frames.size();
        // the merge cuts noise ~sqrt(N); what's left is mostly blotchy colour
        meta.chromaNr = mProfile.chromaClean(iso);
        MediaSaver.Result result = MediaSaver.saveMerged(mContext, frames, best, plan.sample,
                plan.upscale, mirror, PetalCamPrefs.watermark(mContext),
                loc != null ? loc[0] : null, loc != null ? loc[1] : null,
                rotations.get(best), portrait, denoise, mAspectRatio, mPhotoQuality, meta,
                mExecutor, mListener::onPhotoProcessed);
        mExecutor.execute(() -> mListener.onPhotoSaved(result.uri, result.ok));
    }

    /** One finished HAL JPEG through crop/mirror and the look's (optional) cleanup. */
    private void deliverJpeg(byte[] jpeg, int rotation, MediaSaver.Meta meta) {
        boolean front = mLens == Lens.FRONT;
        boolean mirror = front && PetalCamPrefs.mirrorFront(mContext);
        boolean watermark = PetalCamPrefs.watermark(mContext);
        double[] loc = PetalCamPrefs.location(mContext)
                ? LocationProvider.lastKnown(mContext) : null;
        Double lat = loc != null ? loc[0] : null;
        Double lon = loc != null ? loc[1] : null;
        int iso = MediaSaver.isoOf(jpeg);
        boolean quickPhoto = MODE_PHOTO.equals(mMode) && !PetalCamPrefs.rawEngine(mContext);
        float denoise = quickPhoto ? 0f : mProfile.denoiseStrength(iso, mPendingZoom < 0.95f, front);
        boolean portrait = MODE_PORTRAIT.equals(mMode)
                && mBoundExtension != ExtensionMode.BOKEH;
        // sharpening rides along only on shots that are re-encoded anyway
        if (denoise <= 0f && !portrait) {
            meta.sharpen = 0f;
        }
        meta.chromaNr = quickPhoto ? 0f : mProfile.chromaClean(iso);
        Log.i(TAG, "shot iso=" + iso + " look=" + mProfile.look + " denoise=" + denoise
                + " raw=" + mRawBound);
        MediaSaver.Result result = MediaSaver.saveJpeg(mContext, jpeg, mirror,
                watermark, lat, lon, rotation, portrait, denoise, mAspectRatio,
                mPhotoQuality, meta, mExecutor, mListener::onPhotoProcessed);
        mExecutor.execute(() -> mListener.onPhotoSaved(result.uri, result.ok));
    }

    /**
     * RAW + JPEG in one exposure. CameraX writes the DNG straight to the
     * gallery (untouched sensor data); the JPEG lands in cache first so it
     * still goes through the same crop/mirror/look pipeline as any photo.
     */
    private void takeRawPlusJpeg(MediaSaver.Meta meta) {
        final File tmp = new File(mContext.getCacheDir(), meta.baseName + ".jpg");
        ImageCapture.OutputFileOptions rawOut = new ImageCapture.OutputFileOptions.Builder(
                mContext.getContentResolver(), MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                MediaSaver.dngValues(meta.baseName)).build();
        ImageCapture.OutputFileOptions jpegOut =
                new ImageCapture.OutputFileOptions.Builder(tmp).build();
        mImageCapture.takePicture(rawOut, jpegOut, mCaptureExecutor,
                new ImageCapture.OnImageSavedCallback() {
                    private boolean mJpegDone;

                    @Override
                    public void onImageSaved(@NonNull ImageCapture.OutputFileResults out) {
                        if (out.getImageFormat() == android.graphics.ImageFormat.RAW_SENSOR) {
                            Log.i(TAG, "dng saved " + out.getSavedUri());
                            mExecutor.execute(() -> mListener.onRawSaved(out.getSavedUri()));
                            return;
                        }
                        if (mJpegDone) {
                            return;
                        }
                        mJpegDone = true;
                        byte[] jpeg = readAndDelete(tmp);
                        if (jpeg == null) {
                            mExecutor.execute(() -> mListener.onPhotoSaved(null, false));
                            return;
                        }
                        deliverJpeg(jpeg, exifRotation(jpeg), meta);
                    }

                    @Override
                    public void onError(@NonNull ImageCaptureException exception) {
                        Log.e(TAG, "RAW+JPEG capture failed", exception);
                        tmp.delete();
                        mExecutor.execute(() -> mListener.onPhotoSaved(null, false));
                    }
                });
    }

    @Nullable
    private static byte[] readAndDelete(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] data = new byte[(int) f.length()];
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            return data;
        } catch (Throwable t) {
            Log.w(TAG, "temp jpeg unreadable", t);
            return null;
        } finally {
            f.delete();
        }
    }

    // a file capture keeps the sensor frame and records the turn in exif
    private static int exifRotation(byte[] jpeg) {
        try {
            androidx.exifinterface.media.ExifInterface exif =
                    new androidx.exifinterface.media.ExifInterface(
                            new java.io.ByteArrayInputStream(jpeg));
            return exif.getRotationDegrees();
        } catch (Throwable t) {
            return 0;
        }
    }

    // ---- Night ----------------------------------------------------------

    /** How a night burst is exposed and how long it runs. */
    static final class NightPlan {
        boolean manual;
        int iso;
        long exposureNs;
        int frames;
    }

    // +0.5 EV over what auto metered: more light per frame is the single
    // biggest noise win; the merge averages, the tone curve protects lamps
    private static final double NIGHT_OVER = 1.0;
    // blur budget per frame, in output pixels: alignment and frame rejection
    // clean up the rest, so trade a little blur for a lot of light
    private static final double NIGHT_BLUR_PX = 3.0;
    // shortest frame worth taking at night; shorter is all read noise
    private static final double NIGHT_MIN_T = 1.0 / 30;
    // longest frame handheld vs. braced / on a support
    private static final double NIGHT_MAX_T_HAND = 0.16;
    private static final double NIGHT_MAX_T_BRACED = 0.32;
    // below this the phone is braced or on a support
    private static final double BRACED_RAD_S = 0.012;
    // total light to gather across the burst
    private static final double NIGHT_TOTAL_HAND_S = 0.55;
    private static final double NIGHT_TOTAL_BRACED_S = 1.2;
    private static final int NIGHT_MIN_FRAMES = 3;
    private static final int NIGHT_MAX_FRAMES = 5;

    /**
     * Chooses per-frame exposure from how steady the phone is: the gyro
     * says how fast the frame is sliding, the lens says how many pixels that
     * is, so the shutter is the longest that keeps each frame under ~3 px of
     * blur (1/30 s floor, 160 ms handheld, 320 ms braced). ISO never clamps short
     * of the light wanted: the shutter stretches first, then frames are added.
     * Total gathered light is bounded to five exposures.
     */
    private NightPlan planNight() {
        NightPlan p = new NightPlan();
        p.frames = 4;
        CameraCharacteristics c = characteristics();
        int liveIso = mLiveIso;
        long liveExp = mLiveExposureNs;
        if (c == null || liveIso <= 0 || liveExp <= 0
                || mFlashMode != ImageCapture.FLASH_MODE_OFF || mTorch) {
            return p;
        }
        try {
            android.util.Range<Integer> isoR =
                    c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            android.util.Range<Long> expR =
                    c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            android.util.SizeF phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            if (isoR == null || expR == null || focal == null || focal.length == 0
                    || phys == null) {
                return p;
            }
            int outW = 4000;
            try {
                if (mImageCapture != null && mImageCapture.getResolutionInfo() != null) {
                    android.util.Size sz = mImageCapture.getResolutionInfo().getResolution();
                    outW = Math.max(sz.getWidth(), sz.getHeight());
                }
            } catch (Throwable ignored) {
            }
            double fPx = focal[0] / Math.max(phys.getWidth(), phys.getHeight()) * outW
                    * Math.max(1f, mPendingZoom);
            double omega = Math.max(0.002, mShake.level());
            boolean braced = omega < BRACED_RAD_S;
            double tMaxSensor = expR.getUpper() / 1e9;
            double tCap = Math.min(tMaxSensor, braced ? NIGHT_MAX_T_BRACED : NIGHT_MAX_T_HAND);
            // light wanted per frame: auto's ISO x seconds, a bit over
            double e = liveIso * (liveExp / 1e9) * NIGHT_OVER;
            double t = NIGHT_BLUR_PX / (omega * fPx);
            t = Math.max(NIGHT_MIN_T, Math.min(tCap, t));
            // no point exposing past what base ISO needs
            t = Math.min(t, e / isoR.getLower());
            // ISO would clamp at max: stretch the shutter (up to 1.5x the
            // blur-safe time, still under the cap) before giving up light
            if (e / t > isoR.getUpper()) {
                t = Math.min(tCap, Math.max(t, Math.min(t * 1.5, e / isoR.getUpper())));
            }
            t = Math.max(t, expR.getLower() / 1e9);
            int iso = (int) Math.round(e / t);
            iso = Math.max(isoR.getLower(), Math.min(isoR.getUpper(), iso));
            double total = braced ? NIGHT_TOTAL_BRACED_S : NIGHT_TOTAL_HAND_S;
            // still clamped: the shortfall is made up in frames
            double shortfall = Math.max(1.0, e / (iso * t));
            p.manual = true;
            p.iso = iso;
            p.exposureNs = Math.round(t * 1e9);
            p.frames = (int) Math.round(total * Math.min(2.0, shortfall) / t);
            p.frames = Math.max(NIGHT_MIN_FRAMES, Math.min(NIGHT_MAX_FRAMES, p.frames));
            Log.i(TAG, "night plan: shake=" + omega + " rad/s braced=" + braced
                    + " fPx=" + Math.round(fPx) + " t=1/" + Math.round(1 / t) + " iso=" + iso
                    + " frames=" + p.frames + " short=" + String.format(Locale.US, "%.2f",
                    shortfall) + " (auto had iso " + liveIso + " t=1/"
                    + Math.round(1e9 / liveExp) + ")");
        } catch (Throwable t) {
            Log.w(TAG, "night plan failed, using auto exposure", t);
            p.manual = false;
        }
        return p;
    }

    private void takeNight(MediaSaver.Meta meta) {
        final ImageCapture capture = mImageCapture;
        final NightPlan plan = planNight();
        final CameraControl control = cameraControl();
        mExecutor.execute(() -> mListener.onNightBurst(plan.frames,
                plan.manual ? plan.frames * plan.exposureNs / 1e9f : 0f));
        final List<byte[]> frames = new ArrayList<>();
        final List<Integer> rotations = new ArrayList<>();
        Runnable go = () -> takeNightFrame(capture, plan, frames, rotations, meta, control);
        if (plan.manual && control != null) {
            try {
                androidx.camera.camera2.interop.Camera2CameraControl.from(control)
                        .setCaptureRequestOptions(
                                new androidx.camera.camera2.interop.CaptureRequestOptions
                                        .Builder()
                                        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE,
                                                CaptureRequest.CONTROL_AE_MODE_OFF)
                                        .setCaptureRequestOption(
                                                CaptureRequest.SENSOR_SENSITIVITY, plan.iso)
                                        .setCaptureRequestOption(
                                                CaptureRequest.SENSOR_EXPOSURE_TIME,
                                                plan.exposureNs)
                                        .setCaptureRequestOption(
                                                CaptureRequest.SENSOR_FRAME_DURATION,
                                                plan.exposureNs)
                                        .build());
                // a few frames for the sensor to settle on the new exposure
                long settle = 150 + 3 * plan.exposureNs / 1_000_000L;
                mMain.postDelayed(go, settle);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "manual night exposure refused", t);
            }
        }
        go.run();
    }

    private void takeNightFrame(ImageCapture capture, NightPlan plan, List<byte[]> frames,
            List<Integer> rotations, MediaSaver.Meta meta, @Nullable CameraControl control) {
        if (frames.size() >= plan.frames || mImageCapture != capture) {
            finishNight(frames, rotations, meta, control);
            return;
        }
        capture.takePicture(mCaptureExecutor, new ImageCapture.OnImageCapturedCallback() {
            @Override
            public void onCaptureSuccess(@NonNull ImageProxy image) {
                int rotation = image.getImageInfo().getRotationDegrees();
                byte[] jpeg = MediaSaver.toJpegBytes(image);
                if (jpeg == null) {
                    finishNight(frames, rotations, meta, control);
                    return;
                }
                frames.add(jpeg);
                rotations.add(rotation);
                final int done = frames.size();
                mExecutor.execute(() -> mListener.onBurstProgress(done, plan.frames));
                takeNightFrame(capture, plan, frames, rotations, meta, control);
            }

            @Override
            public void onError(@NonNull ImageCaptureException exception) {
                Log.e(TAG, "Night frame failed", exception);
                // whatever we already got is still a photo
                finishNight(frames, rotations, meta, control);
            }
        });
    }

    private void finishNight(List<byte[]> frames, List<Integer> rotations,
            MediaSaver.Meta meta, @Nullable CameraControl control) {
        if (control != null) {
            // hand exposure back to auto for the viewfinder
            mMain.post(() -> {
                try {
                    androidx.camera.camera2.interop.Camera2CameraControl.from(control)
                            .clearCaptureRequestOptions();
                } catch (Throwable ignored) {
                }
            });
        }
        if (frames.isEmpty()) {
            mExecutor.execute(() -> mListener.onPhotoSaved(null, false));
            return;
        }
        int best = frames.size() == 1 ? 0 : SharpnessPicker.sharpest(frames);
        boolean mirror = mLens == Lens.FRONT && PetalCamPrefs.mirrorFront(mContext);
        double[] loc = PetalCamPrefs.location(mContext)
                ? LocationProvider.lastKnown(mContext) : null;
        // Pure: back to exactly what the viewfinder showed, nothing more
        meta.nightTone = mProfile.isPure() ? 0.5f : 1f;
        meta.chromaNr = mProfile.chromaClean(MediaSaver.isoOf(frames.get(best)));
        meta.sharpen = mProfile.isPure() ? 0f : 0.25f;
        meta.mode = MODE_NIGHT + "+STACK" + frames.size();
        Log.i(TAG, "night: merging " + frames.size() + " frames on frame " + best);
        MediaSaver.Result result = MediaSaver.saveMerged(mContext, frames, best, 1, 1f, mirror,
                PetalCamPrefs.watermark(mContext), loc != null ? loc[0] : null,
                loc != null ? loc[1] : null, rotations.get(best), false,
                mProfile.nightDenoise(), mAspectRatio, mPhotoQuality, meta, mExecutor,
                mListener::onPhotoProcessed);
        mExecutor.execute(() -> mListener.onPhotoSaved(result.uri, result.ok));
    }

    /** Snapshot of the lens + shot details MediaSaver should stamp into Exif. */
    private MediaSaver.Meta buildCaptureMeta() {
        MediaSaver.Meta meta = new MediaSaver.Meta();
        meta.lens = lensTag();
        meta.mode = mMode;
        meta.zoom = mPendingZoom;
        meta.lensMake = Build.MANUFACTURER != null ? Build.MANUFACTURER : "";

        CameraCharacteristics c = characteristics();
        if (c != null) {
            try {
                float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (focal != null && focal.length > 0) {
                    meta.focalLength = focal[0];
                }
                float[] apertures = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                if (apertures != null && apertures.length > 0) {
                    meta.aperture = apertures[0];
                }
                android.util.SizeF sensor =
                        c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                if (sensor != null && meta.focalLength > 0f) {
                    double diagonal = Math.hypot(sensor.getWidth(), sensor.getHeight());
                    if (diagonal > 0.01) {
                        meta.focalLength35 =
                                (float) (meta.focalLength * 43.266 / diagonal);
                    }
                }
            } catch (Throwable t) {
                Log.d(TAG, "Lens metadata unavailable", t);
            }
        }

        StringBuilder lens = new StringBuilder(lensTag());
        if (meta.focalLength > 0f) {
            lens.append(' ').append(Math.round(meta.focalLength)).append("mm");
        }
        if (meta.aperture > 0f) {
            lens.append(" f/").append(String.format(Locale.US, "%.1f", meta.aperture));
        }
        meta.lensModel = lens.toString();
        return meta;
    }

    public void startRecording() {
        if (mVideoCapture == null || !mBound || mRecording != null) {
            return;
        }
        try {
            String name = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date()) + ".mp4";
            ContentResolver resolver = mContext.getContentResolver();
            MediaStoreOutputOptions options = new MediaStoreOutputOptions.Builder(
                    resolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                    .setContentValues(MediaSaver.videoValues(name))
                    .build();

            double[] loc = PetalCamPrefs.location(mContext)
                    ? LocationProvider.lastKnown(mContext) : null;
            PendingRecording pending = mVideoCapture.getOutput()
                    .prepareRecording(mContext, options);
            // persistent so the recording outlives the rebind of a lens flip
            pending = pending.withAudioEnabled().asPersistentRecording();

            mRecording = pending.start(mExecutor, event -> {
                if (event instanceof VideoRecordEvent.Start) {
                    mListener.onRecordingStarted();
                } else if (event instanceof VideoRecordEvent.Finalize) {
                    VideoRecordEvent.Finalize fin = (VideoRecordEvent.Finalize) event;
                    boolean ok = fin.getError() == VideoRecordEvent.Finalize.ERROR_NONE;
                    // let go before the first frame, nothing happened, not a failure
                    boolean empty = fin.getError() == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA;
                    Uri uri = ok ? fin.getOutputResults().getOutputUri() : null;
                    mRecording = null;
                    mListener.onRecordingStopped(uri, ok || empty);
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "Recording failed to start", t);
            mRecording = null;
            mListener.onRecordingStopped(null, false);
        }
    }

    public void stopRecording() {
        if (mRecording != null) {
            try {
                mRecording.stop();
            } catch (Throwable t) {
                Log.d(TAG, "Stop recording failed", t);
            }
        }
    }

    public void release() {
        mReleased = true;
        mMain.removeCallbacks(clearCover);
        clearCover.run();
        // Shared executors drain in-flight saves across activity recreation.
        mShake.stop();
        mMain.removeCallbacks(mEngineGaveUp);
        if (mRecording != null) {
            try {
                mRecording.close();
            } catch (Throwable ignored) {
            }
            mRecording = null;
        }
        if (mProvider != null) {
            mProvider.unbindAll();
        }

        mAnalysisExecutor.shutdown();
        mBound = false;
    }
}
