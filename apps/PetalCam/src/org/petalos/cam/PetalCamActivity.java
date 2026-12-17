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

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.media.MediaActionSound;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Log;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.ImageCapture;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.petalos.cam.capture.ProControls;
import org.petalos.cam.settings.SettingsActivity;
import org.petalos.cam.ui.BackdropSampler;
import org.petalos.cam.ui.ExposureSliderView;
import org.petalos.cam.ui.FocusRingView;
import org.petalos.cam.ui.GridOverlayView;
import org.petalos.cam.ui.LevelView;
import org.petalos.cam.ui.ModeSelectorView;
import org.petalos.cam.ui.PetalPress;
import org.petalos.cam.ui.PetalGlassLayout;
import org.petalos.cam.ui.ProPanelView;
import org.petalos.cam.ui.SegmentedControl;
import org.petalos.cam.ui.ShutterButtonView;
import org.petalos.cam.ui.ZoomSelectorView;
import org.petalos.cam.vendor.VendorCameraInfo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

// the camera activity. owns the viewfinder chrome, CameraController does the work
public class PetalCamActivity extends AppCompatActivity implements CameraController.Listener {

    private static final String TAG = "PetalCam";
    private static final int REQ_PERMS = 1001;

    private static final float LOCK_HIT_RADIUS_DP = 48f;
    private static final float HOLD_ZOOM_DEAD_DP = 12f;
    // finger travel that doubles the zoom
    private static final float HOLD_ZOOM_DOUBLE_DP = 120f;
    private static final long FLIP_MIN_RECORDED_MS = 800L;
    private static final long FLIP_COOLDOWN_MS = 900L;

    // Gallery shipped with the product; captures open here first.
    private static final String BUNDLED_GALLERY = "com.android.gallery3d";

    // Flash cycle
    private static final int[] FLASH_CYCLE = {
            ImageCapture.FLASH_MODE_OFF,
            ImageCapture.FLASH_MODE_ON,
            ImageCapture.FLASH_MODE_AUTO,
    };

    private PreviewView mPreview;
    private GridOverlayView mGrid;
    private LevelView mLevel;
    private FocusRingView mFocusRing;
    private ShutterButtonView mShutter;
    private ModeSelectorView mModes;
    private ZoomSelectorView mZoom;
    private ExposureSliderView mExposure;
    private ProPanelView mProPanel;
    private ImageButton mBtnFlash;
    private ImageButton mBtnFlip;
    private ImageButton mBtnHdr;
    private ImageButton mBtnMore;
    private TextView mBtnRaw;
    private TextView mBtnLook;
    private TextView mCaptureInfo;
    private PetalGlassLayout mQuickSheet;
    private SegmentedControl mSegLook;
    private SegmentedControl mSegRaw;
    private SegmentedControl mSegRatio;
    private SegmentedControl mSegFps;
    private static final int[] FPS = {24, 30, 60};
    // set when the user picks a video fps, checked against what the bind got
    private int mFpsAsked;
    private SegmentedControl mSegTimer;
    private SegmentedControl mSegGrid;
    private SegmentedControl mSegRotate;
    private TextView mLookHint;
    private View mToastGlass;
    private BackdropSampler mBackdrop;
    private static final String[] LOOKS = {
            PetalCamPrefs.LOOK_NATURAL, PetalCamPrefs.LOOK_SMOOTH, PetalCamPrefs.LOOK_PURE};
    private static final String[] RATIOS = {"4:3", "16:9", "1:1"};
    private static final int[] TIMERS = {0, 3, 10};
    private List<String> mAvailableModes = new ArrayList<>();
    private String mCurrentMode;
    private ImageView mThumb;
    private View mThumbFrame;
    private TextView mCountdown;
    private TextView mToast;
    private View mQrPopup;
    private TextView mQrText;
    private TextView mQrHint;
    private String mQrValue;
    private ImageView mRecLock;
    private View mRecChip;
    private TextView mRecTime;
    private View mProcessing;
    private android.os.Handler mHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    private CameraController mController;
    private boolean mBurstPending;

    // ---- "still making your photo" overlay
    private View mCaptureOverlay;
    private ImageView mFrozenFrame;
    private View mProgressGlass;
    private org.petalos.cam.ui.ProgressRingView mProgressRing;
    private TextView mProgressLabel;
    private boolean mOverlayWanted;
    // quick single shots finish before this and never show the overlay
    private static final long OVERLAY_DELAY_MS = 350L;
    private static final long OVERLAY_TIMEOUT_MS = 45_000L;
    private CameraController.Info mInfo;
    private ProControls mPro;
    private MediaActionSound mShutterSound;

    private int mFlashIndex = 0;
    private int mTimer = 0; // 0, 3, 10
    private boolean mHdrEnabled = true;
    private boolean mAutoRotate;
    private boolean mInitialized;
    private boolean mStartRecordingAfterBind;
    private boolean mRecordingUi;
    private long mRecordStart;
    private boolean mCountdownRunning;

    // hold-to-record. active while the finger is down, locked once it let go
    // on the padlock and the recording carries on hands free
    private boolean mHoldActive;
    private boolean mHoldLocked;
    private boolean mHoldOverLock;
    private float mHoldStartY;
    private float mHoldZoomStart;
    private Uri mLastUri;

    private float mZoomStart = 1f;
    private float mCurrentZoom = 1f;

    private float mIsoMin = 50, mIsoMax = 6400;
    private long mShutterMinNs = 1_000_000L, mShutterMaxNs = 1_000_000_000L;
    private float mFocusMaxDiopters = 0f;

    private static final String[] AWB_PRESETS = {
            "Auto", "Incandescent", "Fluorescent", "Warm", "Daylight", "Cloudy", "Twilight",
            "Shade",
    };
    private static final int[] AWB_VALUES = {1, 2, 3, 9, 5, 6, 8, 7};

    private final android.os.Handler mRecHandler = new android.os.Handler(
            android.os.Looper.getMainLooper());

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_petal_cam);
        applyImmersive();

        bindViews();
        mBackdrop = new BackdropSampler(mPreview);
        mBackdrop.install(findViewById(R.id.cam_root));
        mAutoRotate = PetalCamPrefs.autoRotate(this);
        mTimer = PetalCamPrefs.timer(this);
        mHdrEnabled = PetalCamPrefs.hdr(this);
        applyAutoRotate();
        setupQuickSheet();
        setupModes();
        setupControls();
        setupGestures();
        applyGrid(PetalCamPrefs.gridMode(this));
        findViewById(R.id.cam_root).addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> updateAspectLayout());
        updateLookButton();

        mController = new CameraController(this, this, mPreview, this);
        mShutterSound = new MediaActionSound();
        try {
            mShutterSound.load(MediaActionSound.SHUTTER_CLICK);
        } catch (Throwable ignored) {
        }

        if (hasCorePermissions()) {
            mController.initialize();
            mInitialized = true;
        } else {
            requestPermissions(corePermissions(), REQ_PERMS);
        }
        refreshThumbnail();
    }

    private void applyImmersive() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.hide(WindowInsetsCompat.Type.systemBars());
        controller.setSystemBarsBehavior(
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);

        // when bars peek back in, dont let the chrome sit on the glass
        View top = findViewById(R.id.top_bar);
        View bottom = findViewById(R.id.bottom_bar);
        int baseTopPad = top.getPaddingTop();
        int baseBottomPad = bottom.getPaddingBottom();
        findViewById(R.id.cam_root).setOnApplyWindowInsetsListener((v, insets) -> {
            int bars = android.view.WindowInsets.Type.statusBars()
                    | android.view.WindowInsets.Type.displayCutout()
                    | android.view.WindowInsets.Type.navigationBars();
            android.graphics.Insets sys = insets.getInsets(bars);
            top.setPadding(top.getPaddingLeft(), baseTopPad + sys.top,
                    top.getPaddingRight(), top.getPaddingBottom());
            bottom.setPadding(bottom.getPaddingLeft(), bottom.getPaddingTop(),
                    bottom.getPaddingRight(), baseBottomPad + sys.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
    }

    private void bindViews() {
        mPreview = findViewById(R.id.preview);
        // Frame the live feed to match the selected photo crop.
        mPreview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        // TextureView-backed preview so the ripple can snapshot the frame
        // cheaply and reliably (SurfaceView readback is slower/flakier)
        mPreview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        mGrid = findViewById(R.id.grid);
        mLevel = findViewById(R.id.level);
        mFocusRing = findViewById(R.id.focus_ring);
        mShutter = findViewById(R.id.shutter);
        mModes = findViewById(R.id.modes);
        mZoom = findViewById(R.id.zoom);
        mExposure = findViewById(R.id.exposure);
        mProPanel = findViewById(R.id.pro_panel);
        // park the pro glass and the qr card just above the zoom blob row, the
        // hardcoded bottom margins kept getting eaten once nav insets landed
        final View bottomBar = findViewById(R.id.bottom_bar);
        bottomBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            float d = getResources().getDisplayMetrics().density;
            int base = v.getHeight() + Math.round(10f * d);
            placeProPanel();
            liftAboveBar(mToastGlass, base);
            if (mQrPopup != null) {
                // extra room so the slide-up never dips back into the chips
                liftAboveBar(mQrPopup, base + Math.round(40f * d));
            }
        });
        // rec chip and quick sheet hang just under the top pill, wherever insets put it
        final View topBar = findViewById(R.id.top_bar);
        topBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            float d = getResources().getDisplayMetrics().density;
            View chip = findViewById(R.id.rec_chip);
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) chip.getLayoutParams();
            int want = b + Math.round(6f * d);
            if (lp.topMargin != want) {
                lp.topMargin = want;
                chip.setLayoutParams(lp);
            }
            placeProPanel();
        });
        mBtnFlash = findViewById(R.id.btn_flash);
        mBtnFlip = findViewById(R.id.btn_flip);
        mBtnHdr = findViewById(R.id.btn_hdr);
        mBtnMore = findViewById(R.id.btn_more);
        mBtnRaw = findViewById(R.id.btn_raw);
        mBtnLook = findViewById(R.id.btn_look);
        mCaptureInfo = findViewById(R.id.capture_info);
        mQuickSheet = findViewById(R.id.quick_sheet);
        mSegLook = findViewById(R.id.seg_look);
        mSegRaw = findViewById(R.id.seg_raw);
        mSegRatio = findViewById(R.id.seg_ratio);
        mSegFps = findViewById(R.id.seg_fps);
        mSegTimer = findViewById(R.id.seg_timer);
        mSegGrid = findViewById(R.id.seg_grid);
        mSegRotate = findViewById(R.id.seg_rotate);
        mLookHint = findViewById(R.id.look_hint);
        mToastGlass = findViewById(R.id.toast_glass);
        mCaptureOverlay = findViewById(R.id.capture_overlay);
        mFrozenFrame = findViewById(R.id.frozen_frame);
        mProgressGlass = findViewById(R.id.progress_glass);
        mProgressRing = findViewById(R.id.progress_ring);
        mProgressLabel = findViewById(R.id.progress_label);
        mThumb = findViewById(R.id.thumb);
        mThumbFrame = findViewById(R.id.thumb_frame);
        mCountdown = findViewById(R.id.countdown);
        mToast = findViewById(R.id.toast);
        mQrPopup = findViewById(R.id.qr_popup);
        mQrText = findViewById(R.id.qr_text);
        mQrHint = findViewById(R.id.qr_hint);
        findViewById(R.id.qr_close).setOnClickListener(v -> hideQr());
        mQrPopup.setOnClickListener(v -> handleQrAction());
        mRecLock = findViewById(R.id.rec_lock);
        mRecChip = findViewById(R.id.rec_chip);
        mRecTime = findViewById(R.id.rec_time);
        mProcessing = findViewById(R.id.processing);
        setupPressPhysics();
    }

    /** Springy liquid press on every tappable chrome control. */
    private void setupPressPhysics() {
        PetalPress.attach(mBtnFlash);
        PetalPress.attach(mBtnHdr);
        PetalPress.attach(mBtnRaw);
        PetalPress.attach(mBtnLook);
        PetalPress.attach(mBtnMore);
        PetalPress.attach(findViewById(R.id.btn_settings));
        PetalPress.attach(mBtnFlip);
        PetalPress.attach(mThumbFrame);
    }

    private void setupModes() {
        mModes.setOnModeSelectedListener(index -> {
            if (index < 0 || index >= mAvailableModes.size()) {
                return;
            }
            String mode = mAvailableModes.get(index);
            mCurrentMode = mode;
            onModeChanged(mode);
        });
        refreshModes();
    }

    /** Rebuilds the strip, dropping modes this lens has no vendor pipeline for. */
    private void refreshModes() {
        List<String> modes = new ArrayList<>(Arrays.asList(
                CameraController.MODE_PHOTO,
                CameraController.MODE_PORTRAIT,
                CameraController.MODE_NIGHT,
                CameraController.MODE_VIDEO,
                CameraController.MODE_PRO));
        // null on launch, every launch starts on photo
        String keep = mCurrentMode;
        mAvailableModes = modes;
        mModes.setModes(modes);
        int idx = keep != null ? modes.indexOf(keep) : 0;
        if (idx < 0) {
            idx = 0;
        }
        mCurrentMode = modes.get(idx);
        // animate: a camera rebind fires this again and must not snap the blob
        mModes.setSelected(idx, true);
        // kept mode just got hidden by a lens switch, rebind to what is shown
        if (mInfo != null && !modes.get(idx).equals(mController.mode())) {
            onModeChanged(modes.get(idx));
        }
    }

    private void onModeChanged(String mode) {
        boolean video = CameraController.MODE_VIDEO.equals(mode);
        mSegRatio.setEnabled(!video);
        mSegRatio.setAlpha(video ? 0.4f : 1f);
        updateAspectLayout();
        boolean pro = CameraController.MODE_PRO.equals(mode);
        mShutter.setVideoMode(video);
        mProPanel.setVisibility(pro ? View.VISIBLE : View.GONE);
        if (pro) {
            // manual mode already owns exposure, the rail just smothers the readouts
            mExposure.dismiss();
        }
        if (!pro) {
            mProPanel.closeDial();
        }
        if (!pro && mPro != null) {
            mPro.reset();
        }
        mController.setMode(mode);
        updateRawButton();
        updateCaptureInfo();
    }

    private boolean isProMode() {
        return CameraController.MODE_PRO.equals(mCurrentMode);
    }

    /** Pro column: vertically centred in the space between the top pill and the dock. */
    private void placeProPanel() {
        View top = findViewById(R.id.top_bar);
        View bottom = findViewById(R.id.bottom_bar);
        if (mProPanel == null || top == null || bottom == null) {
            return;
        }
        float d = getResources().getDisplayMetrics().density;
        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) mProPanel.getLayoutParams();
        int wantTop = top.getBottom() + Math.round(8f * d);
        int wantBottom = bottom.getHeight() + Math.round(8f * d);
        if (lp.topMargin != wantTop || lp.bottomMargin != wantBottom) {
            lp.topMargin = wantTop;
            lp.bottomMargin = wantBottom;
            mProPanel.setLayoutParams(lp);
        }
    }

    private void liftAboveBar(View view, int px) {
        if (view == null) {
            return;
        }
        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
        if (lp != null && lp.bottomMargin != px) {
            lp.bottomMargin = px;
            view.setLayoutParams(lp);
        }
    }

    private void setupControls() {
        mShutter.setOnShutterListener(new ShutterButtonView.OnShutterListener() {
            @Override
            public void onShutterClick() {
                performShutterAction();
            }

            @Override
            public void onShutterLongPress() {
                if (mController.isRecording()) {
                    return;
                }
                mHoldActive = true;
                mHoldLocked = false;
                mHoldOverLock = false;
                mHoldStartY = Float.NaN;
                mHoldZoomStart = mCurrentZoom;
                setRecLockVisible(true);
                mShutter.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                if (!CameraController.MODE_VIDEO.equals(mController.mode())) {
                    mStartRecordingAfterBind = true;
                    selectMode(CameraController.MODE_VIDEO);
                } else {
                    startRecording();
                }
            }

            @Override
            public void onShutterDrag(float rawX, float rawY) {
                onHoldDrag(rawX, rawY);
            }

            @Override
            public void onShutterRelease() {
                boolean lock = mHoldActive && mHoldOverLock;
                endHold();
                if (lock) {
                    // a tap on the button stops it from here on
                    mHoldLocked = true;
                    showToast(getString(R.string.recording_locked));
                    return;
                }
                // Released before the video pipeline finished rebinding: abort.
                mStartRecordingAfterBind = false;
                mHandler.removeCallbacks(mStartHeldRecording);
                if (mController.isRecording()) {
                    mController.stopRecording();
                }
            }
        });

        mZoom.setOnZoomSelectedListener(ratio -> {
            mCurrentZoom = ratio;
            mController.setZoomRatio(ratio);
        });

        mExposure.setOnExposureListener(ev -> {
            int index = Math.round(ev);
            mController.setExposureIndex(index);
        });

        mBtnFlash.setOnClickListener(v -> cycleFlash());
        mBtnFlip.setOnClickListener(v -> flipLens());
        mBtnHdr.setOnClickListener(v -> {
            if (PetalCamPrefs.LOOK_PURE.equals(PetalCamPrefs.processing(this))) {
                showToast(getString(R.string.hdr_pure_off));
                return;
            }
            mHdrEnabled = !mHdrEnabled;
            mController.setHdrEnabled(mHdrEnabled);
            updateHdrButton();
            showToast(getString(mHdrEnabled ? R.string.hdr_on : R.string.hdr_off));
        });
        mBtnRaw.setOnClickListener(v -> setRaw(!PetalCamPrefs.raw(this), true));
        mBtnLook.setOnClickListener(v -> {
            String cur = PetalCamPrefs.processing(this);
            int i = Arrays.asList(LOOKS).indexOf(cur);
            setLook(LOOKS[(i + 1) % LOOKS.length], true);
        });
        mBtnMore.setOnClickListener(v -> toggleQuickSheet());
        findViewById(R.id.btn_settings).setOnClickListener(v -> {
            hideQuickSheet();
            startActivity(new Intent(this, SettingsActivity.class));
        });
        mThumbFrame.setOnClickListener(v -> openGallery());

        mProPanel.setHost(mProHost);
        mProPanel.setVisibility(View.GONE);
    }

    private void flipLens() {
        boolean recording = mController.isRecording();
        // the encoder needs real frames first or the file comes out empty
        if (recording && (!mRecordingUi
                || System.currentTimeMillis() - mRecordStart < FLIP_MIN_RECORDED_MS)) {
            return;
        }
        mController.switchLens();
        if (recording) {
            // reopening a camera takes a moment, mashing it only lengthens the gap
            mBtnFlip.setEnabled(false);
            mHandler.postDelayed(() -> mBtnFlip.setEnabled(true), FLIP_COOLDOWN_MS);
        }
    }

    // ---- Hold to record -------------------------------------------------

    // up zooms in, down zooms out, sideways onto the padlock arms the lock
    private void onHoldDrag(float rawX, float rawY) {
        if (!mHoldActive) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        int[] lock = new int[2];
        mRecLock.getLocationOnScreen(lock);
        float dx = rawX - (lock[0] + mRecLock.getWidth() / 2f);
        float dy = rawY - (lock[1] + mRecLock.getHeight() / 2f);
        boolean over = Math.hypot(dx, dy) < LOCK_HIT_RADIUS_DP * density;
        if (over != mHoldOverLock) {
            mHoldOverLock = over;
            mRecLock.setImageTintList(android.content.res.ColorStateList.valueOf(
                    over ? 0xFFFF4D6D : Color.WHITE));
            mRecLock.animate().scaleX(over ? 1.25f : 1f).scaleY(over ? 1.25f : 1f)
                    .setDuration(140).start();
            mRecLock.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
        if (Float.isNaN(mHoldStartY)) {
            mHoldStartY = rawY;
        }
        // reaching for the padlock shouldnt nudge the framing
        if (over) {
            return;
        }
        float rise = mHoldStartY - rawY;
        float dead = HOLD_ZOOM_DEAD_DP * density;
        float travel = rise > 0 ? Math.max(0f, rise - dead) : Math.min(0f, rise + dead);
        float target = mHoldZoomStart
                * (float) Math.pow(2.0, travel / (HOLD_ZOOM_DOUBLE_DP * density));
        if (mInfo != null) {
            target = Math.max(mInfo.minZoomRatio, Math.min(mInfo.maxZoomRatio, target));
        }
        if (target != mCurrentZoom) {
            mCurrentZoom = target;
            mController.setZoomRatio(target);
            mZoom.setSelected(target);
        }
    }

    private void endHold() {
        mHoldActive = false;
        mHoldOverLock = false;
        setRecLockVisible(false);
    }

    private void setRecLockVisible(boolean visible) {
        mRecLock.animate().cancel();
        if (visible) {
            mRecLock.setImageTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
            mRecLock.setVisibility(View.VISIBLE);
            mRecLock.setAlpha(0f);
            mRecLock.setScaleX(0.7f);
            mRecLock.setScaleY(0.7f);
            mRecLock.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).start();
        } else if (mRecLock.getVisibility() == View.VISIBLE) {
            mRecLock.animate().alpha(0f).setDuration(140).withEndAction(
                    () -> mRecLock.setVisibility(View.GONE)).start();
        }
    }

    // ---- Gestures -------------------------------------------------------

    private void setupGestures() {
        final ScaleGestureDetector scale = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(@NonNull ScaleGestureDetector detector) {
                        mZoomStart = mCurrentZoom;
                        return true;
                    }

                    @Override
                    public boolean onScale(@NonNull ScaleGestureDetector detector) {
                        // getScaleFactor() is the step since the last event, so it
                        // has to be accumulated, not applied to the start value
                        float target = mCurrentZoom * detector.getScaleFactor();
                        float min = mInfo != null ? Math.min(mInfo.minZoomRatio, 1f) : 0.5f;
                        float max = mInfo != null ? Math.max(mInfo.maxZoomRatio, 1f) : 10f;
                        // the ultra-wide sits behind a rebind, let the pinch reach it
                        min = Math.min(min, 0.5f);
                        target = Math.max(min, Math.min(max, target));
                        if (Math.abs(target - mCurrentZoom) < 0.005f) {
                            return true;
                        }
                        mCurrentZoom = target;
                        mController.setZoomRatio(target);
                        mZoom.setSelected(target);
                        return true;
                    }
                });

        final GestureDetector taps = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapUp(@NonNull MotionEvent e) {
                        if (mQuickSheet.getVisibility() == View.VISIBLE) {
                            hideQuickSheet();
                            return true;
                        }
                        if (isProMode() && mProPanel.isDialOpen()) {
                            mProPanel.closeDial();
                            return true;
                        }
                        // fresh tap drops any AE/AF lock and meters once
                        mController.unlockFocusAndExposure();
                        mFocusRing.focusAt(e.getX() + mPreview.getLeft(),
                                e.getY() + mPreview.getTop());
                        mController.tapToFocus(e.getX(), e.getY());
                        if (!isProMode()) {
                            mExposure.reveal();
                        }
                        return true;
                    }

                    @Override
                    public void onLongPress(@NonNull MotionEvent e) {
                        // hold locks exposure + focus, grey padlock comes up
                        mFocusRing.lockAt(e.getX() + mPreview.getLeft(),
                                e.getY() + mPreview.getTop());
                        mController.lockFocusAndExposure(e.getX(), e.getY());
                        if (!isProMode()) {
                            mExposure.reveal();
                        }
                    }

                    @Override
                    public boolean onDoubleTap(@NonNull MotionEvent e) {
                        float target = mCurrentZoom > 1.05f ? 1f : 2f;
                        if (mInfo != null && target > mInfo.maxZoomRatio) {
                            target = mInfo.maxZoomRatio;
                        }
                        mCurrentZoom = target;
                        mController.setZoomRatio(target);
                        mZoom.setSelected(target);
                        return true;
                    }
                });

        mPreview.setOnTouchListener((v, event) -> {
            scale.onTouchEvent(event);
            taps.onTouchEvent(event);
            return true;
        });
    }

    // ---- Capture --------------------------------------------------------

    // one entry point so the button and the volume key can never drift apart
    private void performShutterAction() {
        if (CameraController.MODE_VIDEO.equals(mController.mode())) {
            toggleRecording();
        } else if (mTimer > 0) {
            runCountdown(mTimer);
        } else {
            capture();
        }
    }

    // vol-up is a shutter now, vol-down stays volume like a normal person's phone
    @Override
    public boolean dispatchKeyEvent(@NonNull KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP
                && PetalCamPrefs.volumeShutter(this)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                performShutterAction();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void capture() {
        if (mShutterSound != null && PetalCamPrefs.shutterSound(this)) {
            try {
                mShutterSound.play(MediaActionSound.SHUTTER_CLICK);
            } catch (Throwable ignored) {
            }
        }
        // night says how long to hold still once it has planned the burst
        mController.takePhoto();
    }

    private void runCountdown(int seconds) {
        mCountdownRunning = true;
        mCountdown.setVisibility(View.VISIBLE);
        final int[] remaining = {seconds};
        final Runnable[] tick = new Runnable[1];
        tick[0] = () -> {
            if (!mCountdownRunning) {
                return;
            }
            if (remaining[0] <= 0) {
                mCountdown.setVisibility(View.GONE);
                mCountdownRunning = false;
                capture();
                return;
            }
            mCountdown.setText(String.valueOf(remaining[0]));
            mCountdown.setAlpha(0f);
            mCountdown.setScaleX(1.4f);
            mCountdown.setScaleY(1.4f);
            mCountdown.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).start();
            remaining[0]--;
            mHandler.postDelayed(tick[0], 1000);
        };
        tick[0].run();
    }

    private void toggleRecording() {
        if (mController.isRecording()) {
            mController.stopRecording();
        } else {
            startRecording();
        }
    }

    private void startRecording() {
        if (!CameraController.MODE_VIDEO.equals(mController.mode())) {
            mStartRecordingAfterBind = true;
            selectMode(CameraController.MODE_VIDEO);
            return;
        }
        mController.startRecording();
    }

    private void selectMode(String mode) {
        // before the rebind: its onCameraReady snaps back to whatever this says
        mCurrentMode = mode;
        int idx = mAvailableModes.indexOf(mode);
        if (idx >= 0) {
            mModes.setSelected(idx);
        }
        onModeChanged(mode);
    }

    // ---- Flash / grid / HDR --------------------------------------------

    private void setTimer(int seconds) {
        mTimer = seconds;
        PetalCamPrefs.setTimer(this, seconds);
        showToast(mTimer > 0
                ? getString(R.string.timer_seconds, mTimer)
                : getString(R.string.timer_disabled));
    }

    // ---- Quick sheet / looks / raw ---------------------------------------

    private void setupQuickSheet() {
        mSegLook.setOptions(getString(R.string.look_natural), getString(R.string.look_smooth),
                getString(R.string.look_pure));
        mSegRaw.setOptions(getString(R.string.opt_off), getString(R.string.opt_raw_jpeg));
        mSegRatio.setOptions(RATIOS[0], RATIOS[1], RATIOS[2]);
        mSegFps.setOptions(getString(R.string.fps_24), getString(R.string.fps_30),
                getString(R.string.fps_60));
        mSegTimer.setOptions(getString(R.string.opt_off), getString(R.string.timer_3s),
                getString(R.string.timer_10s));
        mSegGrid.setOptions(getString(R.string.opt_off), getString(R.string.grid_thirds),
                getString(R.string.grid_golden), getString(R.string.grid_center));
        mSegRotate.setOptions(getString(R.string.opt_off), getString(R.string.opt_on));

        mSegLook.setOnSelectedListener(i -> setLook(LOOKS[i], false));
        mSegRaw.setOnSelectedListener(i -> setRaw(i == 1, false));
        mSegRatio.setOnSelectedListener(i -> setAspectRatio(RATIOS[i]));
        mSegFps.setOnSelectedListener(i -> {
            PetalCamPrefs.setVideoFps(this, FPS[i]);
            mFpsAsked = FPS[i];
            mController.setVideoFps(FPS[i]);
            showToast(getString(R.string.fps_set, FPS[i]));
            updateCaptureInfo();
        });
        mSegTimer.setOnSelectedListener(i -> setTimer(TIMERS[i]));
        mSegGrid.setOnSelectedListener(i -> {
            PetalCamPrefs.setGridMode(this, i);
            applyGrid(i);
        });
        mSegRotate.setOnSelectedListener(i -> {
            if ((i == 1) != mAutoRotate) {
                toggleAutoRotate();
            }
        });
        syncQuickSheet();
    }

    /** Pull every quick control back in line with prefs (settings screen may have moved them). */
    private void syncQuickSheet() {
        String look = PetalCamPrefs.processing(this);
        mSegLook.setSelected(Math.max(0, Arrays.asList(LOOKS).indexOf(look)), false);
        mLookHint.setText(lookHint(look));
        mSegRaw.setSelected(PetalCamPrefs.raw(this) ? 1 : 0, false);
        mSegRatio.setSelected(Math.max(0,
                Arrays.asList(RATIOS).indexOf(PetalCamPrefs.aspectRatio(this))), false);
        int vf = PetalCamPrefs.videoFps(this);
        mSegFps.setSelected(vf == 24 ? 0 : vf == 60 ? 2 : 1, false);
        int t = PetalCamPrefs.timer(this);
        mSegTimer.setSelected(t == 10 ? 2 : t == 3 ? 1 : 0, false);
        mSegGrid.setSelected(Math.max(0, Math.min(3, PetalCamPrefs.gridMode(this))), false);
        mSegRotate.setSelected(mAutoRotate ? 1 : 0, false);
        updateLookButton();
        updateRawButton();
        updateHdrButton();
    }

    private void toggleQuickSheet() {
        if (mQuickSheet.getVisibility() == View.VISIBLE) {
            hideQuickSheet();
        } else {
            showQuickSheet();
        }
    }

    private void showQuickSheet() {
        syncQuickSheet();
        View top = findViewById(R.id.top_bar);
        ViewGroup.MarginLayoutParams lp =
                (ViewGroup.MarginLayoutParams) mQuickSheet.getLayoutParams();
        int want = top.getBottom() + Math.round(4 * getResources().getDisplayMetrics().density);
        if (lp.topMargin != want && top.getBottom() > 0) {
            lp.topMargin = want;
            mQuickSheet.setLayoutParams(lp);
        }
        mQuickSheet.animate().cancel();
        mQuickSheet.setVisibility(View.VISIBLE);
        mQuickSheet.setAlpha(0f);
        mQuickSheet.setTranslationY(-24f * getResources().getDisplayMetrics().density);
        mQuickSheet.setPivotY(0f);
        mQuickSheet.setScaleY(0.96f);
        mQuickSheet.animate().alpha(1f).translationY(0f).scaleY(1f).setDuration(260)
                .setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f)).start();
        mQuickSheet.playSpecular(700);
        mBtnMore.setAlpha(1f);
        mBtnMore.animate().rotation(90f).setDuration(220).start();
    }

    private void hideQuickSheet() {
        if (mQuickSheet.getVisibility() != View.VISIBLE) {
            return;
        }
        mQuickSheet.animate().cancel();
        mQuickSheet.animate().alpha(0f)
                .translationY(-16f * getResources().getDisplayMetrics().density)
                .setDuration(180).withEndAction(() -> mQuickSheet.setVisibility(View.GONE))
                .start();
        mBtnMore.animate().rotation(0f).setDuration(220).start();
    }

    private String lookLabel(String look) {
        switch (look) {
            case PetalCamPrefs.LOOK_SMOOTH: return getString(R.string.look_smooth);
            case PetalCamPrefs.LOOK_PURE: return getString(R.string.look_pure);
            default: return getString(R.string.look_natural);
        }
    }

    private String lookHint(String look) {
        switch (look) {
            case PetalCamPrefs.LOOK_SMOOTH: return getString(R.string.look_smooth_hint);
            case PetalCamPrefs.LOOK_PURE: return getString(R.string.look_pure_hint);
            default: return getString(R.string.look_natural_hint);
        }
    }

    private void setLook(String look, boolean fromPill) {
        PetalCamPrefs.setProcessing(this, look);
        mController.setProcessing(look);
        mLookHint.setText(lookHint(look));
        if (fromPill) {
            mSegLook.setSelected(Arrays.asList(LOOKS).indexOf(look), true);
            showToast(lookLabel(look) + " \u00b7 " + lookHint(look));
        }
        updateLookButton();
        updateHdrButton();
        updateCaptureInfo();
    }

    private void updateLookButton() {
        String look = PetalCamPrefs.processing(this);
        mBtnLook.setText(lookLabel(look).toUpperCase(java.util.Locale.getDefault()));
        mBtnLook.setContentDescription(getString(R.string.cd_look) + ": " + lookLabel(look));
        mBtnLook.setTextColor(getColor(PetalCamPrefs.LOOK_PURE.equals(look)
                ? R.color.cam_badge_on : R.color.cam_text_primary));
    }

    private boolean stillsMode() {
        return CameraController.MODE_PHOTO.equals(mCurrentMode)
                || CameraController.MODE_PRO.equals(mCurrentMode);
    }

    private void setRaw(boolean on, boolean fromPill) {
        if (on && !stillsMode()) {
            showToast(getString(R.string.raw_photo_only));
            mSegRaw.setSelected(PetalCamPrefs.raw(this) ? 1 : 0, true);
            return;
        }
        if (on && mInfo != null && !mInfo.rawSupported) {
            showToast(getString(R.string.raw_unavailable));
            mSegRaw.setSelected(0, true);
            return;
        }
        PetalCamPrefs.setRaw(this, on);
        mController.setRaw(on);
        if (fromPill) {
            mSegRaw.setSelected(on ? 1 : 0, true);
        }
        showToast(getString(on ? R.string.raw_on : R.string.raw_off));
        updateRawButton();
    }

    private void updateRawButton() {
        boolean on = PetalCamPrefs.raw(this);
        boolean usable = stillsMode() && (mInfo == null || mInfo.rawSupported);
        mBtnRaw.setTextColor(getColor(on && usable ? R.color.cam_badge_on
                : R.color.cam_text_primary));
        mBtnRaw.setAlpha(usable ? (on ? 1f : 0.6f) : 0.3f);
        mBtnRaw.setPaintFlags(on && !usable
                ? mBtnRaw.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                : mBtnRaw.getPaintFlags() & ~android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
    }

    /** One quiet line under the pill: what the sensor is actually delivering. */
    private void updateCaptureInfo() {
        if (mCaptureInfo == null) {
            return;
        }
        if (mInfo == null) {
            mCaptureInfo.setText("");
            return;
        }
        StringBuilder sb = new StringBuilder();
        String dot = " \u00b7 ";
        if (CameraController.MODE_VIDEO.equals(mCurrentMode)) {
            String q = PetalCamPrefs.videoQuality(this);
            sb.append("uhd".equals(q) ? "4K" : "hd".equals(q) ? "720p" : "1080p");
            sb.append(dot).append(mInfo.videoFps).append(" fps");
            if (mInfo.videoHdr) sb.append(dot).append("HDR");
            if (mInfo.videoStabilized) sb.append(dot).append("Steady");
        } else {
            if (mInfo.captureSize != null) {
                double mp = mInfo.captureSize.getWidth() * (double) mInfo.captureSize.getHeight()
                        / 1_000_000.0;
                // 16:9 and 1:1 are centre crops of the 4:3 sensor frame
                if (!"4:3".equals(PetalCamPrefs.aspectRatio(this))) {
                    mp *= 0.75;
                }
                sb.append(mp >= 10 ? String.valueOf(Math.round(mp))
                        : String.format(java.util.Locale.US, "%.1f", mp)).append(" MP");
                // the camera handed us far less than a full-size frame: say so
                if (mp < 8 && !PetalCamPrefs.RES_BINNED.equals(
                        PetalCamPrefs.resolutionMode(this))) {
                    sb.append(" (limited)");
                }
            }
            if (mInfo.rawEngine) {
                if (sb.length() > 0) sb.append(dot);
                sb.append("RAW engine");
            }
            if (mInfo.rawActive) {
                if (sb.length() > 0) sb.append(dot);
                sb.append(mInfo.rawEngine ? "DNG kept" : "RAW + JPEG");
            }
        }
        mCaptureInfo.setText(sb);
    }

    private void cycleFlash() {
        if (mInfo != null && !mInfo.flashAvailable) {
            showToast(getString(R.string.flash_unavailable));
            return;
        }
        mFlashIndex = (mFlashIndex + 1) % 4; // off, on, auto, torch
        if (mFlashIndex == 3) {
            mController.setTorch(true);
            mController.setFlashMode(ImageCapture.FLASH_MODE_OFF);
            mBtnFlash.setImageResource(R.drawable.ic_cam_flash_torch);
            showToast(getString(R.string.flash_mode_torch));
        } else {
            mController.setTorch(false);
            int mode = FLASH_CYCLE[mFlashIndex];
            mController.setFlashMode(mode);
            updateFlashIcon();
            showToast(getString(mode == ImageCapture.FLASH_MODE_ON
                    ? R.string.flash_mode_on
                    : mode == ImageCapture.FLASH_MODE_AUTO
                            ? R.string.flash_mode_auto
                            : R.string.flash_mode_off));
        }
    }

    private void updateFlashIcon() {
        switch (mFlashIndex) {
            case 1:
                mBtnFlash.setImageResource(R.drawable.ic_cam_flash_on);
                break;
            case 2:
                mBtnFlash.setImageResource(R.drawable.ic_cam_flash_auto);
                break;
            default:
                mBtnFlash.setImageResource(R.drawable.ic_cam_flash_off);
        }
    }

    private void applyGrid(int mode) {
        mGrid.setMode(mode);
        mLevel.setActive(mode == GridOverlayView.THIRDS || mode == GridOverlayView.GOLDEN);
    }

    private void setAspectRatio(String ratio) {
        PetalCamPrefs.setAspectRatio(this, ratio);
        mController.setAspectRatio(ratio);
        // same 4:3 stream, the box around it changes: 16:9 and 1:1 read as a zoom in
        updateAspectLayout();
        updateCaptureInfo();
    }

    private void updateAspectLayout() {
        View root = findViewById(R.id.cam_root);
        if (root.getWidth() == 0 || root.getHeight() == 0) return;
        boolean video = CameraController.MODE_VIDEO.equals(mCurrentMode);
        // the box always matches the frame, so the picture fills it edge to edge
        mPreview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        String selected = PetalCamPrefs.aspectRatio(this);
        float ratio = video ? 16f / 9f : "1:1".equals(selected) ? 1f
                : "16:9".equals(selected) ? 16f / 9f : 4f / 3f;
        boolean portrait = root.getHeight() >= root.getWidth();
        int width = root.getWidth();
        int height = root.getHeight();
        if (portrait) height = Math.min(height, Math.round(width * ratio));
        else width = Math.min(width, Math.round(height * ratio));
        // pinned to the top edge: the picture runs up under the status area
        // and the top pill, and all the spare room collects under it for the dock
        int gravity = portrait ? (android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL)
                : (android.view.Gravity.START | android.view.Gravity.CENTER_VERTICAL);
        for (View view : new View[] {mPreview, mGrid, mLevel}) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
            if (lp.width != width || lp.height != height || lp.gravity != gravity) {
                lp.width = width;
                lp.height = height;
                lp.gravity = gravity;
                view.setLayoutParams(lp);
            }
        }
    }

    private void updateHdrButton() {
        boolean available = mInfo != null && mInfo.extensionModes.contains("HDR");
        boolean pure = PetalCamPrefs.LOOK_PURE.equals(PetalCamPrefs.processing(this));
        mBtnHdr.setAlpha(mHdrEnabled && available && !pure ? 1f : 0.4f);
    }

    // ---- Auto rotate ----------------------------------------------------

    private void toggleAutoRotate() {
        mAutoRotate = !mAutoRotate;
        PetalCamPrefs.setAutoRotate(this, mAutoRotate);
        applyAutoRotate();
        mSegRotate.setSelected(mAutoRotate ? 1 : 0, true);
        showToast(getString(mAutoRotate ? R.string.autorotate_on : R.string.autorotate_off));
    }

    /** Off locks the viewfinder upright; on hands it back to the sensor. */
    private void applyAutoRotate() {
        setRequestedOrientation(mAutoRotate
                ? ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
    }

    // ---- Camera listener ------------------------------------------------

    @Override
    public void onCameraReady(@NonNull CameraController.Info info) {
        mInfo = info;
        if (info.zoomChips != null && !info.zoomChips.isEmpty()) {
            mZoom.setRatios(info.zoomChips);
            mZoom.setSelected(mCurrentZoom);
        }
        refreshModes();
        mExposure.setRange(info.exposureMin, info.exposureMax);
        mExposure.setVisibility(info.exposureMax > info.exposureMin
                ? View.VISIBLE : View.INVISIBLE);
        mBtnFlip.setEnabled(true);
        updateHdrButton();
        updateRawButton();
        updateCaptureInfo();
        updateFlashIcon();
        if (mFpsAsked != 0 && CameraController.MODE_VIDEO.equals(mController.mode())) {
            if (info.videoFps != mFpsAsked) {
                showToast(getString(R.string.fps_unavailable, mFpsAsked));
            }
            mFpsAsked = 0;
        }
        loadProRanges();
        if (CameraController.MODE_PRO.equals(mController.mode())) {
            buildProPanel();
        }
        if (mStartRecordingAfterBind && CameraController.MODE_VIDEO.equals(mController.mode())) {
            mStartRecordingAfterBind = false;
            mHandler.postDelayed(mStartHeldRecording, 350);
        }
    }

    // the finger may have left during the wait for the video pipeline
    private final Runnable mStartHeldRecording = () -> {
        if (mHoldActive || mHoldLocked) {
            startRecording();
        }
    };

    @Override
    public void onCameraError(@NonNull String message) {
        showToast(message);
    }

    @Override
    public void onPhotoSaved(@Nullable Uri uri, boolean ok) {
        mController.shotBusy(false);
        // the photo is in the gallery now (a stand-in while it develops):
        // the ring goes away and the shutter is free, like any phone camera
        hideOverlay();
        if (ok && uri != null) {
            mLastUri = uri;
            refreshThumbnail();
        } else {
            mBurstPending = false;
            jobDone();
            showToast(getString(R.string.save_failed));
        }
        mShutter.setShutterEnabled(true);
    }

    @Override
    public void onPhotoProcessed(@Nullable Uri uri, boolean ok) {
        mBurstPending = false;
        hideOverlay();
        jobDone();
        if (ok && uri != null) {
            mLastUri = uri;
            refreshThumbnail();
        }
    }

    // photos still developing in the background: a small spinner by the gallery
    private int mDeveloping;

    private void jobStarted() {
        mDeveloping++;
        mShutter.setBusy(true);
        // safety net: the spinner can never outlive a minute of silence
        mHandler.removeCallbacks(mSpinnerTimeout);
        mHandler.postDelayed(mSpinnerTimeout, 60_000);
    }

    private final Runnable mSpinnerTimeout = () -> {
        mDeveloping = 0;
        mShutter.setBusy(false);
        refreshThumbnail();
    };

    private void jobDone() {
        mDeveloping = Math.max(0, mDeveloping - 1);
        if (mDeveloping == 0) {
            mShutter.setBusy(false);
        }
    }

    @Override
    public void onBurst(@NonNull String kind, int frames) {
        mBurstPending = !"steady".equals(kind);
        switch (kind) {
            case "superres":
                showToast(getString(R.string.burst_superres, frames));
                break;
            case "raw":
                break;
            case "merge":
                showToast(getString(R.string.burst_merge, frames));
                break;
            default:
                showToast(getString(R.string.burst_steady));
        }
    }

    @Override
    public void onNightBurst(int frames, float seconds) {
        mBurstPending = true;
        showToast(seconds > 0.05f
                ? getString(R.string.night_hold_seconds, Math.max(0.5f, seconds), frames)
                : getString(R.string.night_hold_frames, frames));
    }

    @Override
    public void onBurstProgress(int done, int total) {
        // frames fill the first half of the ring, developing the rest
        if (done >= total) {
            mController.shotBusy(false);
            // frames are in: nothing left for you to wait for
            mShutter.setShutterEnabled(true);
        }
    }

    // ---- processing overlay -------------------------------------------

    private final Runnable mShowOverlay = () -> {
        if (!mOverlayWanted) {
            return;
        }
        // the frozen frame and the ring sit exactly over the live preview
        FrameLayout.LayoutParams pl = (FrameLayout.LayoutParams) mPreview.getLayoutParams();
        FrameLayout.LayoutParams fl = (FrameLayout.LayoutParams) mFrozenFrame.getLayoutParams();
        fl.width = pl.width;
        fl.height = pl.height;
        fl.gravity = pl.gravity;
        mFrozenFrame.setLayoutParams(fl);
        mFrozenFrame.setColorFilter(0x33000000);
        FrameLayout.LayoutParams gl = (FrameLayout.LayoutParams) mProgressGlass.getLayoutParams();
        int ph = mPreview.getHeight() > 0 ? mPreview.getHeight() : pl.height;
        gl.topMargin = Math.max(0, mPreview.getTop() + ph / 2 - mProgressGlass.getLayoutParams().height / 2);
        mProgressGlass.setLayoutParams(gl);
        mShutter.setShutterEnabled(false);
        mCaptureOverlay.setVisibility(View.VISIBLE);
        mCaptureOverlay.setAlpha(0f);
        mCaptureOverlay.animate().alpha(1f).setDuration(160).start();
    };

    private final Runnable mOverlayTimeout = this::hideOverlay;

    private void hideOverlay() {
        mOverlayWanted = false;
        mHandler.removeCallbacks(mShowOverlay);
        mHandler.removeCallbacks(mOverlayTimeout);
        mShutter.setShutterEnabled(true);
        if (mCaptureOverlay.getVisibility() == View.VISIBLE) {
            mCaptureOverlay.animate().alpha(0f).setDuration(200).withEndAction(() -> {
                mCaptureOverlay.setVisibility(View.GONE);
                mFrozenFrame.setImageDrawable(null);
            }).start();
        } else {
            mFrozenFrame.setImageDrawable(null);
        }
    }

    @Override
    public void onRawSaved(@Nullable Uri uri) {
        if (uri != null) {
            showToast(getString(R.string.raw_saved));
        }
    }

    @Override
    public void onCaptureStarted() {
        mController.shotBusy(true);
        // capture takes a fraction of a second now: no overlay, just the
        // grey spinner inside the shutter until the photo has developed
        jobStarted();
        mShutter.setShutterEnabled(false);
    }

    @Override
    public void onRecordingStarted() {
        mRecordingUi = true;
        mRecordStart = System.currentTimeMillis();
        mShutter.setRecording(true);
        mRecChip.setVisibility(View.VISIBLE);
        // a mode change mid recording has nowhere to put the file
        mModes.setVisibility(View.INVISIBLE);
        startRecordTicker();
    }

    @Override
    public void onRecordingStopped(@Nullable Uri uri, boolean ok) {
        mRecordingUi = false;
        mShutter.setRecording(false);
        mHoldLocked = false;
        endHold();
        mRecChip.setVisibility(View.GONE);
        mModes.setVisibility(View.VISIBLE);
        mRecHandler.removeCallbacks(mRecordTicker);
        if (ok && uri != null) {
            mLastUri = uri;
            showToast(getString(R.string.saved));
            refreshThumbnail();
        } else if (!ok) {
            showToast(getString(R.string.record_failed));
        }
    }

    @Override
    public void onFocusResult(boolean locked) {
        if (locked) {
            mFocusRing.focusSuccess();
        } else {
            mFocusRing.focusFail();
        }
    }

    @Override
    public void onVendorInfo(@NonNull VendorCameraInfo info, @NonNull String engineStatus) {
        Log.i(TAG, "Vendor=" + info.vendorName + " engine=" + engineStatus);
        updateHdrButton();
    }

    private final Runnable mRecordTicker = new Runnable() {
        @Override
        public void run() {
            long elapsed = System.currentTimeMillis() - mRecordStart;
            long sec = elapsed / 1000;
            mRecTime.setText(String.format(java.util.Locale.US, "%02d:%02d",
                    sec / 60, sec % 60));
            if (mRecordingUi) {
                mRecHandler.postDelayed(this, 500);
            }
        }
    };

    private void startRecordTicker() {
        mRecHandler.removeCallbacks(mRecordTicker);
        mRecHandler.post(mRecordTicker);
    }

    // ---- PRO mode -------------------------------------------------------

    private void loadProRanges() {
        android.hardware.camera2.CameraCharacteristics c = mController.characteristics();
        if (c == null) {
            return;
        }
        try {
            Range<Integer> iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            if (iso != null) {
                mIsoMin = iso.getLower();
                mIsoMax = iso.getUpper();
            }
            Range<Long> exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            if (exp != null) {
                mShutterMinNs = exp.getLower();
                mShutterMaxNs = exp.getUpper();
            }
            Float minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            mFocusMaxDiopters = minFocus != null ? minFocus : 0f;
        } catch (Throwable t) {
            Log.d(TAG, "Pro ranges unavailable", t);
        }
    }

    private CameraControlHolder mProControlFor = new CameraControlHolder();

    private static final class CameraControlHolder {
        Object control;
    }

    private void buildProPanel() {
        androidx.camera.core.CameraControl control = mController.cameraControl();
        if (control == null) {
            return;
        }
        // a lens flip or rebind hands us a new CameraControl; drive that one
        if (mPro == null || mProControlFor.control != control) {
            if (mPro != null) {
                mPro.reset();
            }
            mPro = new ProControls(control);
            mProControlFor.control = control;
        }
        mProPanel.clearControls();
        mProPanel.addControl("iso", "ISO");
        mProPanel.addControl("shutter", "SHUTTER");
        if (mFocusMaxDiopters > 0f) {
            mProPanel.addControl("focus", "FOCUS");
        }
        mProPanel.addControl("wb", "WB");
        mHandler.removeCallbacks(mProTicker);
        mHandler.post(mProTicker);
    }

    // keeps the "A" values on the chips live while the camera is choosing
    private final Runnable mProTicker = new Runnable() {
        @Override
        public void run() {
            if (!isProMode() || mProPanel.getVisibility() != View.VISIBLE) {
                return;
            }
            mProPanel.refresh();
            mHandler.postDelayed(this, 250);
        }
    };

    private long mapShutter(int value) {
        float t = Math.max(0f, Math.min(1f, value / 100f));
        double ratio = (double) mShutterMaxNs / Math.max(1L, mShutterMinNs);
        return Math.round(mShutterMinNs * Math.pow(ratio, t));
    }

    private int liveIso() {
        int v = mController.liveIso();
        return v > 0 ? Math.round(Math.max(mIsoMin, Math.min(mIsoMax, v))) : Math.round(mIsoMin);
    }

    private long liveShutter() {
        long v = mController.liveExposureNs();
        if (v <= 0) {
            v = 16_666_667L;
        }
        return Math.max(mShutterMinNs, Math.min(mShutterMaxNs, v));
    }

    private int isoFromProgress(int p) {
        double t = Math.max(0, Math.min(100, p)) / 100.0;
        return (int) Math.round(mIsoMin * Math.pow(mIsoMax / (double) Math.max(1f, mIsoMin), t));
    }

    private int progressFromIso(int iso) {
        double r = Math.log(Math.max(mIsoMin, iso) / (double) Math.max(1f, mIsoMin))
                / Math.log(Math.max(1.0001, mIsoMax / (double) Math.max(1f, mIsoMin)));
        return (int) Math.round(100 * Math.max(0, Math.min(1, r)));
    }

    private int progressFromShutter(long ns) {
        double r = Math.log(Math.max(mShutterMinNs, ns) / (double) Math.max(1L, mShutterMinNs))
                / Math.log(Math.max(1.0001, mShutterMaxNs / (double) Math.max(1L, mShutterMinNs)));
        return (int) Math.round(100 * Math.max(0, Math.min(1, r)));
    }

    private String formatShutterNs(long ns) {
        double seconds = ns / 1_000_000_000.0;
        if (seconds >= 1.0) {
            return String.format(java.util.Locale.US, "%.1fs", seconds);
        }
        int denom = (int) Math.round(1.0 / Math.max(seconds, 1e-6));
        return "1/" + denom;
    }

    private String formatFocus(float diopters) {
        if (diopters <= 0.01f) {
            return "\u221e";
        }
        float m = 1f / diopters;
        return m >= 1f ? String.format(java.util.Locale.US, "%.1f m", m)
                : String.format(java.util.Locale.US, "%d cm", Math.round(m * 100));
    }

    private int awbIndex() {
        int mode = mPro != null ? mPro.awb() : 1;
        for (int i = 0; i < AWB_VALUES.length; i++) {
            if (AWB_VALUES[i] == mode) {
                return i;
            }
        }
        return 0;
    }

    private final ProPanelView.Host mProHost = new ProPanelView.Host() {
        @Override
        public void onProProgress(@NonNull String key, int p) {
            if (mPro == null) {
                return;
            }
            switch (key) {
                case "iso": {
                    // fixing ISO fixes shutter too; start it where auto had it
                    long sh = mPro.exposureManual() ? mPro.shutterNs() : liveShutter();
                    mPro.setExposure(isoFromProgress(p), sh);
                    break;
                }
                case "shutter": {
                    int iso = mPro.exposureManual() ? mPro.iso() : liveIso();
                    mPro.setExposure(iso, mapShutter(p));
                    break;
                }
                case "focus":
                    mPro.setFocusDiopters(mFocusMaxDiopters * p / 100f);
                    break;
                case "wb": {
                    int idx = Math.min(AWB_VALUES.length - 1,
                            Math.round(p / 100f * (AWB_VALUES.length - 1)));
                    mPro.setAwbMode(AWB_VALUES[idx]);
                    break;
                }
                default:
                    break;
            }
        }

        @Override
        public void onProAuto(@NonNull String key) {
            if (mPro == null) {
                return;
            }
            switch (key) {
                case "iso":
                case "shutter":
                    mPro.setExposureAuto();
                    break;
                case "focus":
                    mPro.setFocusAuto();
                    break;
                case "wb":
                    mPro.setAwbMode(AWB_VALUES[0]);
                    break;
                default:
                    break;
            }
        }

        @Override
        public int proProgress(@NonNull String key) {
            switch (key) {
                case "iso":
                    return progressFromIso(mPro != null && mPro.exposureManual()
                            ? mPro.iso() : liveIso());
                case "shutter":
                    return progressFromShutter(mPro != null && mPro.exposureManual()
                            ? mPro.shutterNs() : liveShutter());
                case "focus": {
                    float f = mPro != null && mPro.focusManual() ? mPro.focus()
                            : Math.max(0f, mController.liveFocus());
                    return mFocusMaxDiopters > 0f
                            ? Math.round(100f * Math.min(1f, f / mFocusMaxDiopters)) : 0;
                }
                case "wb":
                    return Math.round(100f * awbIndex() / (AWB_VALUES.length - 1));
                default:
                    return 0;
            }
        }

        @NonNull
        @Override
        public String proValue(@NonNull String key) {
            switch (key) {
                case "iso":
                    return String.valueOf(mPro != null && mPro.exposureManual()
                            ? mPro.iso() : liveIso());
                case "shutter":
                    return formatShutterNs(mPro != null && mPro.exposureManual()
                            ? mPro.shutterNs() : liveShutter());
                case "focus": {
                    if (mPro != null && mPro.focusManual()) {
                        return formatFocus(mPro.focus());
                    }
                    float live = mController.liveFocus();
                    return live >= 0f ? formatFocus(live) : "AF";
                }
                case "wb":
                    return AWB_PRESETS[awbIndex()];
                default:
                    return "";
            }
        }

        @Override
        public boolean proIsAuto(@NonNull String key) {
            if (mPro == null) {
                return true;
            }
            switch (key) {
                case "iso":
                case "shutter":
                    return !mPro.exposureManual();
                case "focus":
                    return !mPro.focusManual();
                case "wb":
                    return !mPro.awbManual();
                default:
                    return true;
            }
        }

        @NonNull
        @Override
        public String proHint(@NonNull String key) {
            switch (key) {
                case "iso":
                    return getString(R.string.pro_hint_iso);
                case "shutter":
                    return getString(R.string.pro_hint_shutter);
                case "focus":
                    return getString(R.string.pro_hint_focus);
                default:
                    return getString(R.string.pro_hint_wb);
            }
        }
    };

    // ---- Thumbnail / gallery -------------------------------------------

    private void refreshThumbnail() {
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            Uri uri = queryLatest(app);
            Bitmap bmp = null;
            if (uri != null) {
                try {
                    bmp = app.getContentResolver().loadThumbnail(uri,
                            new android.util.Size(256, 256), null);
                } catch (Throwable ignored) {
                }
            }
            final Bitmap result = bmp;
            mHandler.post(() -> {
                if (result != null) {
                    mThumb.setImageBitmap(result);
                }
            });
        }).start();
    }

    @Nullable
    private Uri queryLatest(android.content.Context context) {
        Uri collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL);
        String[] projection = {MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.MEDIA_TYPE};
        String selection = MediaStore.Files.FileColumns.MEDIA_TYPE + "=? OR "
                + MediaStore.Files.FileColumns.MEDIA_TYPE + "=?";
        String[] args = {
                String.valueOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE),
                String.valueOf(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO)};
        try (Cursor cursor = context.getContentResolver().query(collection, projection,
                selection, args, MediaStore.Files.FileColumns.DATE_ADDED + " DESC")) {
            if (cursor != null && cursor.moveToFirst()) {
                long id = cursor.getLong(0);
                int type = cursor.getInt(1);
                if (type == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
                    return android.content.ContentUris.withAppendedId(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                }
                return android.content.ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
            }
        } catch (Throwable t) {
            Log.d(TAG, "Thumbnail query failed", t);
        }
        return null;
    }

    private void openGallery() {
        Uri uri = mLastUri != null
                ? mLastUri
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(uri, "image/*");
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        // Open the bundled gallery directly so a capture has one predictable
        // destination instead of a system chooser.
        view.setPackage(BUNDLED_GALLERY);
        if (view.resolveActivity(getPackageManager()) == null) {
            view.setPackage(null);
        }
        try {
            startActivity(view);
        } catch (Throwable t) {
            showToast(getString(R.string.no_gallery));
        }
    }

    // ---- Toast / lifecycle / permissions --------------------------------

    private void showToast(String text) {
        mToast.setText(text);
        mToastGlass.animate().cancel();
        mToastGlass.setVisibility(View.VISIBLE);
        mToastGlass.setAlpha(0f);
        mToastGlass.animate().alpha(1f).setDuration(180).start();
        mHandler.removeCallbacks(mHideToast);
        mHandler.postDelayed(mHideToast, 1800);
    }

    private final Runnable mHideToast = () -> {
        mToastGlass.animate().alpha(0f).setDuration(220).withEndAction(
                () -> mToastGlass.setVisibility(View.GONE)).start();
    };

    // ---- QR / barcode ---------------------------------------------------

    @Override
    public void onQrDetected(@NonNull String text) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        if (text.equals(mQrValue) && mQrPopup.getVisibility() == View.VISIBLE) {
            return;
        }
        mQrValue = text;
        mQrText.setText(text);
        mQrHint.setText(getString(isUrl(text) ? R.string.qr_hint_open : R.string.qr_hint_copy));
        mQrPopup.setVisibility(View.VISIBLE);
        mQrPopup.setAlpha(0f);
        mQrPopup.setTranslationY(40f * getResources().getDisplayMetrics().density);
        mQrPopup.animate().alpha(1f).translationY(0f).setDuration(220).start();
        mHandler.removeCallbacks(mHideQr);
        mHandler.postDelayed(mHideQr, 9000);
    }

    private static boolean isUrl(String text) {
        String t = text.trim();
        return android.util.Patterns.WEB_URL.matcher(t).matches()
                || t.toLowerCase(java.util.Locale.US).startsWith("http");
    }

    private void handleQrAction() {
        if (mQrValue == null) {
            return;
        }
        String trimmed = mQrValue.trim();
        if (isUrl(trimmed)) {
            String url = trimmed.toLowerCase(java.util.Locale.US).startsWith("http")
                    ? trimmed : "https://" + trimmed;
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Throwable t) {
                showToast(getString(R.string.no_link_handler));
            }
        } else {
            android.content.ClipboardManager clipboard =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(
                        android.content.ClipData.newPlainText("QR", mQrValue));
            }
            showToast(getString(R.string.qr_copied));
        }
        hideQr();
    }

    private void hideQr() {
        mHandler.removeCallbacks(mHideQr);
        mQrValue = null;
        if (mQrPopup.getVisibility() != View.VISIBLE) {
            return;
        }
        mQrPopup.animate().alpha(0f).setDuration(180).withEndAction(
                () -> mQrPopup.setVisibility(View.GONE)).start();
    }

    private final Runnable mHideQr = this::hideQr;

    private boolean hasCorePermissions() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private String[] corePermissions() {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.CAMERA);
        perms.add(Manifest.permission.RECORD_AUDIO);
        if (PetalCamPrefs.location(this)) {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.READ_MEDIA_IMAGES);
            perms.add(Manifest.permission.READ_MEDIA_VIDEO);
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        return perms.toArray(new String[0]);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
            @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED) {
                if (!mInitialized) {
                    mController.initialize();
                    mInitialized = true;
                }
            } else {
                showToast(getString(R.string.permission_needed));
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyAutoRotate();
        if (mBackdrop != null) {
            mBackdrop.start();
        }
        if (mController != null) {
            mController.setActive(true);
        }
        mHdrEnabled = PetalCamPrefs.hdr(this);
        syncQuickSheet();
        if (mController != null) {
            mController.refreshQuality();
            mController.setHdrEnabled(mHdrEnabled);
            // camera quietly reopens after gallery/settings, zoom forgets itself
            mController.reapplyZoom();
        }
        mThumbFrame.setOnClickListener(v -> openGallery());
        refreshThumbnail();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (mBackdrop != null) {
            mBackdrop.stop();
        }
        if (mController != null) {
            mController.setActive(false);
        }
        hideQuickSheet();
        endHold();
        mStartRecordingAfterBind = false;
        mHandler.removeCallbacks(mStartHeldRecording);
        if (mController != null && mController.isRecording()) {
            mController.stopRecording();
        }
    }

    @Override
    protected void onDestroy() {
        if (mController != null) {
            mController.release();
        }
        if (mShutterSound != null) {
            mShutterSound.release();
        }
        super.onDestroy();
    }
}
