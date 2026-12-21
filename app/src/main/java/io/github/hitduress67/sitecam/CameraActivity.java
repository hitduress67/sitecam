package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-app camera (0.6.0) on the Camera2 API: photo (JPEG via
 * ImageReader) and video (MediaRecorder), torch, pinch/slider zoom,
 * front/back switch, rule-of-thirds grid and tap-to-focus.
 *
 * Stay-in-camera (1.4.0): each capture is finalised in the
 * background (stamp/GPS/hash/upload via CaptureFinaliser) and the
 * camera stays open for the next shot, like CompanyCam/stock
 * camera. Only explicit close/back/gallery exits; document
 * captures still return immediately for the document screen.
 * Preview is letterboxed to the capture aspect ratio (full sensor
 * field of view, no fill-crop), and rear lens pills (0.5x/1x/3x
 * where the hardware exposes them) switch physical lenses via
 * the logical multi-camera zoom ratio or direct physical cameras. Photo/Video switch in
 * place (1.1.1): a fresh pending name is minted for the new kind
 * and written to the same pending-capture store MainActivity uses,
 * so process-death recovery and the result intent follow the
 * switch; document captures stay photo-only. Pipeline failures
 * finish with {@link #EXTRA_CAMERA_ERROR} set, and MainActivity
 * then falls back to the system camera app — a camera problem must
 * never lose the shot. The system camera also remains a settings
 * choice.
 */
public class CameraActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_FILE_NAME = "file_name";
    static final String EXTRA_VIDEO = "video";
    static final String EXTRA_CAMERA_ERROR = "camera_error";
    static final String EXTRA_ALLOW_MODE_SWITCH = "allow_mode_switch";
    static final String EXTRA_SESSION_COUNT = "session_count";
    private static final String EXTRA_FRONT_FACING = "front_facing";

    private static final int REQ_PERMISSIONS = 41;

    private String projectId;
    private volatile String fileName;
    private boolean videoMode;
    private boolean allowModeSwitch;

    private TextureView previewView;
    private GridView gridView;
    private TextView statusView;
    private Button shutterButton;
    private TextView shutterLabel;
    private Button torchButton;
    private TextView torchLabel;
    private Button flipButton;
    private TextView flipLabel;
    private TextView gridLabel;
    private TextView zoomLabel;
    private SeekBar zoomBar;
    private TextView photoSegment;
    private TextView videoSegment;
    private LinearLayout modePillView;
    private TextView stampChip;
    private boolean gpsStamp;
    private FrameLayout rootFrame;
    private LinearLayout controlsView;
    private android.widget.ImageView galleryThumb;
    private TextView galleryBadge;
    private Button noteChip;
    private LinearLayout lensPillView;
    private final List<TextView> lensSegments = new ArrayList<>();
    private int sessionCount;
    private String lastCaptureName;
    private boolean lastCaptureVideo;
    private long captureTakenAt;
    private final Map<String, String[]> sessionNotes =
            new ConcurrentHashMap<>();
    private static final ExecutorService FINALISE_POOL =
            Executors.newSingleThreadExecutor();
    // JPEG writes separate from finalisation: a slow stamp/hash/
    // upload of shot 1 must not delay writing shot 2 to disk.
    private static final ExecutorService WRITE_POOL =
            Executors.newSingleThreadExecutor();
    private Location lastLocation;
    private LocationManager locationManager;
    private final LocationListener locationListener =
            new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    if (loc != null && (lastLocation == null
                            || loc.getTime() >= lastLocation.getTime())) {
                        lastLocation = loc;
                    }
                }
                @Override public void onProviderEnabled(String p) {}
                @Override public void onProviderDisabled(String p) {}
                @SuppressWarnings("deprecation")
                @Override public void onStatusChanged(String p, int s,
                                                      Bundle e) {}
            };

    /** One selectable rear lens (or digital-zoom step fallback). */
    private static final class LensOption {
        final float ratio;       // relative to main lens (0.5, 1, 3)
        final String openId;     // camera id to open for this lens
        final boolean viaZoomRatio; // logical cam + CONTROL_ZOOM_RATIO
        // Physical ratio of the camera that opens for this option:
        // == ratio for a real lens, 1 for a logical camera and for
        // digital-zoom steps on the main lens. Crop maths must use
        // base, or a 2x digital pill sets base=2 and crops by 1x
        // (dead zoom — the 1.4.0 single-lens fallback bug).
        final float base;
        LensOption(float ratio, String openId, boolean viaZoomRatio) {
            this(ratio, openId, viaZoomRatio,
                    viaZoomRatio ? 1f : ratio);
        }
        LensOption(float ratio, String openId, boolean viaZoomRatio,
                   float base) {
            this.ratio = ratio;
            this.openId = openId;
            this.viaZoomRatio = viaZoomRatio;
            this.base = base;
        }
    }
    private final List<LensOption> lensOptions = new ArrayList<>();
    private String mainRearId;
    private float minZoom = 1f;
    private float zoomRatioMin = 1f;
    private float zoomRatioMax = 1f;
    private boolean useZoomRatio;
    private float currentLensBase = 1f; // ratio of physically open lens
    private String forcedCameraId;
    private int captureSequence;
    private int retryAttempts;
    private boolean cameraKnown;
    private boolean pendingOpenWanted;
    private int sessionCreatingGeneration = -1;
    private boolean startingRecording;
    private volatile int pendingWrites;
    private boolean screenLight;
    private float savedRearZoom = 1f;
    private float digitalMaxOpen = 1f;
    private int[] availableAfModes;
    private int maxAfRegions;
    private int maxAeRegions;
    private boolean oisAvailable;
    private boolean eisAvailable;
    private int[] availableNrModes;
    private int[] availableEdgeModes;
    private android.util.Range<Integer>[] aeFpsRanges;
    private MeteringRectangle focusRegion;
    private long focusRegionAt;
    private boolean focusPending;
    private boolean scaledDuringTouch;
    private float touchDownX;
    private float touchDownY;
    private View focusRingView;
    private View flashView;
    private final Set<String> usedCaptureNames = new HashSet<>();
    private boolean usedNamesLoaded;
    private int sizeFallbackLevel;
    private final Set<String> failedLensIds = new HashSet<>();
    private float discoveredZoomRatioMax = 1f;
    private Size[] jpegSizes;
    private Size[] previewSizes;
    private Size[] recorderSizes;
    private final Runnable focusTimeout = () -> {
        if (focusPending) {
            focusPending = false;
            hideFocusRing();
            updateStatusText();
            refreshPreview();
        }
    };
    private LinearLayout topBarView;

    private HandlerThread thread;
    private Handler handler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader imageReader;
    private MediaRecorder recorder;
    private boolean recording;
    private volatile boolean capturing;
    private volatile int capturingGeneration = -1;
    private volatile String capturingFileName;
    private Location capturingLocation;
    private boolean opening;
    private int openingGeneration = -1;
    private int generation;
    private boolean resumed;
    private boolean permissionRequestPending;
    private long recordingStartedAt;
    private Surface recordingSurface;
    private boolean hasFrontCamera;
    private boolean hasBackCamera;

    private String cameraId;
    private boolean frontFacing;
    private boolean hasFlash;
    private boolean torchOn;
    private int sensorOrientation = 90;
    private Rect sensorArray;
    private float maxZoom = 1f;
    private float zoom = 1f;
    private Size previewSize = new Size(1280, 720);
    private Size captureSize = new Size(1920, 1080);
    private ScaleGestureDetector scaleDetector;
    private boolean finished;
    private final Runnable recordingTick = new Runnable() {
        @Override public void run() {
            if (!recording) return;
            long secs = (System.currentTimeMillis() - recordingStartedAt) / 1000;
            statusView.setText(String.format(java.util.Locale.US,
                    "🔴 Recording %d:%02d / 3:00 · tap Stop%s",
                    secs / 60, secs % 60,
                    audioGranted() ? "" : " · no sound (mic off)"));
            mainHandler.postDelayed(this, 500);
        }
    };
    private final Runnable captureWatchdog = () -> {
        if (capturing && !finished) {
            resetCapture("Photo capture timed out — try again.");
        }
    };

    // ---------- lifecycle ----------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        fileName = getIntent().getStringExtra(EXTRA_FILE_NAME);
        videoMode = getIntent().getBooleanExtra(EXTRA_VIDEO, false);
        allowModeSwitch = getIntent().getBooleanExtra(
                EXTRA_ALLOW_MODE_SWITCH, true);
        frontFacing = getIntent().getBooleanExtra(
                EXTRA_FRONT_FACING, false);
        if (savedInstanceState != null) {
            frontFacing = savedInstanceState.getBoolean(
                    EXTRA_FRONT_FACING, frontFacing);
            zoom = savedInstanceState.getFloat("zoom", zoom);
            torchOn = savedInstanceState.getBoolean("torch_on", torchOn);
        }
        if (projectId == null || fileName == null) {
            fail("No project for this capture.");
            return;
        }
        buildUi();
        requestMissingPermissions();
    }

    /**
     * Ask for CAMERA (and, in video mode, the mic) once. A mic
     * denial never loops: after a permanent denial we stop asking
     * and record silent video, saying so in the status line.
     */
    private void requestMissingPermissions() {
        List<String> wanted = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.CAMERA);
        }
        if (videoMode && !audioGranted() && shouldAskAudio()) {
            wanted.add(Manifest.permission.RECORD_AUDIO);
            getSharedPreferences("camera_prefs", MODE_PRIVATE).edit()
                    .putBoolean("audio_asked", true).apply();
        }
        if (!wanted.isEmpty()) {
            permissionRequestPending = true;
            requestPermissions(wanted.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private boolean audioGranted() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean shouldAskAudio() {
        boolean asked = getSharedPreferences("camera_prefs", MODE_PRIVATE)
                .getBoolean("audio_asked", false);
        return !asked || shouldShowRequestPermissionRationale(
                Manifest.permission.RECORD_AUDIO);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(EXTRA_FRONT_FACING, frontFacing);
        outState.putFloat("zoom", zoom);
        outState.putBoolean("torch_on", torchOn);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) return;
        permissionRequestPending = false;
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            // Denied: MainActivity falls back to the system camera,
            // which needs no CAMERA permission from SiteCam.
            fail("Camera permission denied.");
        } else {
            // Mic denied is not fatal: video records silent and the
            // status line says so. No re-request loop.
            updateStatusText();
            openWhenReady();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (screenLight) applyScreenLight(true);
        startLocationUpdates();
        thread = new HandlerThread("sitecam-camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        if (!permissionRequestPending
                && checkSelfPermission(Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED) {
            openWhenReady();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        pendingOpenWanted = false;
        applyScreenLight(false);
        stopLocationUpdates();
        boolean wasRecording = recording;
        boolean wasStarting = startingRecording;
        closeCamera();
        if (wasStarting && !wasRecording) {
            File partial = outputFile();
            if (partial.exists()
                    && PhotoFiles.videoDurationMs(partial) <= 0) {
                partial.delete();
            }
        }
        if (thread != null) {
            thread.quitSafely();
            try {
                thread.join(500);
            } catch (InterruptedException ignored) {
            }
            thread = null;
            handler = null;
        }
        super.onPause();
        if (wasRecording && !finished) {
            // Backgrounded mid-video: finalise a playable file in
            // the background and stay in the camera (1.4.0); a
            // too-short/corrupt one is discarded. Returning to the
            // app reopens the preview for the next shot.
            File out = outputFile();
            if (out.exists() && out.length() > 0
                    && PhotoFiles.videoDurationMs(out) > 0) {
                onCaptureSaved(fileName, true);
            } else {
                out.delete();
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (recording) {
            // Back = stop, save, and leave (explicit exit).
            stopRecordingAndFinish(true);
        } else if (capturing || startingRecording || pendingWrites > 0) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        } else {
            cancelFinish();
        }
    }

    private void startLocationUpdates() {
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(
                            Manifest.permission.ACCESS_COARSE_LOCATION)
                            != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            locationManager = (LocationManager)
                    getSystemService(LOCATION_SERVICE);
            if (locationManager == null) return;
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                try {
                    Location last =
                            locationManager.getLastKnownLocation(provider);
                    if (last != null && (lastLocation == null
                            || last.getTime() > lastLocation.getTime())) {
                        lastLocation = last;
                    }
                    if (locationManager.isProviderEnabled(provider)) {
                        locationManager.requestLocationUpdates(
                                provider, 1000, 0, locationListener,
                                Looper.getMainLooper());
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void stopLocationUpdates() {
        try {
            if (locationManager != null) {
                locationManager.removeUpdates(locationListener);
            }
        } catch (Exception ignored) {
        }
    }

    /** Fresh-enough location snapshot for a capture, or null. */
    private Location locationSnapshot() {
        Location loc = lastLocation;
        if (loc == null) return null;
        long age = System.currentTimeMillis() - loc.getTime();
        return age >= -60_000 && age <= 10 * 60_000L ? loc : null;
    }

    private void cancelFinish() {
        if (finished) return;
        finished = true;
        mainHandler.removeCallbacks(recordingTick);
        // Captures taken this session were already finalised in
        // the background; report them so MainActivity refreshes
        // instead of treating the exit as a cancelled capture.
        setResult(sessionCount > 0 ? RESULT_OK : RESULT_CANCELED,
                resultIntent());
        finish();
    }

    /** Back to the project gallery without capturing. */
    private void exitToGallery() {
        if (recording) {
            stopRecordingAndFinish(true);
        } else if (capturing || startingRecording || pendingWrites > 0) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        } else {
            cancelFinish();
        }
    }

    // ---------- UI ----------

    private void buildUi() {
        FrameLayout frame = new FrameLayout(this);
        rootFrame = frame;
        frame.setBackgroundColor(Color.BLACK);
        // Keep controls clear of gesture/status bars on tall phones.
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            if (controlsView != null) {
                controlsView.setPadding(Ui.dp(this, 8), Ui.dp(this, 12),
                        Ui.dp(this, 8),
                        Ui.dp(this, 16) + insets.getSystemWindowInsetBottom());
            }
            return insets;
        });

        previewView = new TextureView(this);
        previewView.setContentDescription(videoMode
                ? "Video camera preview. Tap to focus, pinch to zoom."
                : "Camera preview. Tap to focus, pinch to zoom.");
        FrameLayout.LayoutParams previewLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
        previewLp.gravity = Gravity.CENTER;
        frame.addView(previewView, previewLp);
        frame.addOnLayoutChangeListener((v, l, top, r, b,
                ol, ot, orr, ob) -> layoutPreview());
        previewView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface,
                                                  int width, int height) {
                configureTransform(width, height);
                if (!permissionRequestPending
                        && checkSelfPermission(Manifest.permission.CAMERA)
                                == PackageManager.PERMISSION_GRANTED) {
                    openWhenReady();
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface,
                                                    int width, int height) {
                configureTransform(width, height);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                // The session surface is about to die; keeping the
                // camera open left a frozen preview that
                // openWhenReady would never repair (camera != null,
                // session != null). Close so the next surface
                // reopens cleanly. onPause already handled a
                // recording in progress.
                if (!finished) closeCamera();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
        });

        gridView = new GridView(this);
        gridView.setVisibility(AppSettings.cameraGrid(this)
                ? View.VISIBLE : View.GONE);
        FrameLayout.LayoutParams gridLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
        gridLp.gravity = Gravity.CENTER;
        frame.addView(gridView, gridLp);

        // Tap-focus ring and capture flash: immediate feedback
        // that the tap/shot registered (latency is otherwise
        // invisible until the thumbnail updates).
        focusRingView = new View(this);
        focusRingView.setBackground(Ui.oval(Color.TRANSPARENT,
                Color.WHITE, Ui.dp(this, 2)));
        focusRingView.setVisibility(View.GONE);
        focusRingView.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams ringLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 72), Ui.dp(this, 72));
        ringLp.gravity = Gravity.TOP | Gravity.START;
        frame.addView(focusRingView, ringLp);
        flashView = new View(this);
        flashView.setBackgroundColor(Color.WHITE);
        flashView.setAlpha(0f);
        flashView.setVisibility(View.GONE);
        flashView.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        frame.addView(flashView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        scaleDetector = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        scaledDuringTouch = true;
                        setZoom(zoom * detector.getScaleFactor());
                        return true;
                    }
                });
        previewView.setOnTouchListener((view, event) -> {
            scaleDetector.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    scaledDuringTouch = false;
                    touchDownX = event.getX();
                    touchDownY = event.getY();
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    scaledDuringTouch = true;
                    break;
                case MotionEvent.ACTION_UP:
                    // A pinch ends with ACTION_UP too: without the
                    // scaled/movement checks every pinch finished by
                    // refocusing wherever the last finger lifted.
                    if (!scaledDuringTouch
                            && !scaleDetector.isInProgress()
                            && Math.hypot(event.getX() - touchDownX,
                                    event.getY() - touchDownY)
                                    < Ui.dp(this, 24)) {
                        tapToFocus(event.getX(), event.getY(),
                                view.getWidth(), view.getHeight());
                    }
                    break;
                default:
                    break;
            }
            return true;
        });

        // Photo screen: dark system bars over the preview.
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        getWindow().getDecorView().setSystemUiVisibility(
                getWindow().getDecorView().getSystemUiVisibility()
                        & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        // Top bar: which project this capture belongs to, and what
        // stamp will be applied (a setting, not a GPS-fix claim —
        // MainActivity owns the live fix).
        LinearLayout topBar = new LinearLayout(this);
        topBarView = topBar;
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(Ui.dp(this, 16), Ui.dp(this, 12),
                Ui.dp(this, 16), Ui.dp(this, 12));
        topBar.setBackgroundColor(Color.argb(150, 0x0F, 0x2A, 0x43));
        Button closeButton = new Button(this);
        closeButton.setText("✕");
        closeButton.setTextSize(18);
        closeButton.setTextColor(Color.WHITE);
        // Full 48dp target: gloved hands on site.
        closeButton.setMinWidth(Ui.dp(this, 48));
        closeButton.setMinimumWidth(Ui.dp(this, 48));
        closeButton.setMinHeight(Ui.dp(this, 48));
        closeButton.setMinimumHeight(Ui.dp(this, 48));
        closeButton.setPadding(0, 0, 0, 0);
        closeButton.setBackground(Ui.oval(
                Color.argb(70, 0xFF, 0xFF, 0xFF), Color.TRANSPARENT, 0));
        closeButton.setContentDescription("Close camera, back to project");
        closeButton.setOnClickListener(v -> exitToGallery());
        topBar.addView(closeButton);
        String projectName = null;
        JSONObject project = ProjectStore.load(this, projectId);
        if (project != null) projectName = project.optString("name").trim();
        TextView projectChip = topChip("📁 " + (projectName == null
                || projectName.isEmpty() ? "SiteCam camera" : projectName));
        projectChip.setContentDescription("Capturing into project "
                + projectChip.getText().toString().substring(2).trim());
        topBar.addView(projectChip, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        gpsStamp = AppSettings.stampFormat(this).contains("gps");
        stampChip = topChip("");
        topBar.addView(stampChip);
        FrameLayout.LayoutParams topParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        topParams.gravity = Gravity.TOP;
        frame.addView(topBar, topParams);

        LinearLayout controls = new LinearLayout(this);
        controlsView = controls;
        controls.addOnLayoutChangeListener((v, l, top, r, b,
                ol, ot, orr, ob) -> layoutPreview());
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(Ui.dp(this, 8), Ui.dp(this, 12),
                Ui.dp(this, 8), Ui.dp(this, 16));
        android.graphics.drawable.GradientDrawable controlsBg =
                new android.graphics.drawable.GradientDrawable();
        controlsBg.setColor(Color.argb(215, 0x0F, 0x2A, 0x43));
        float corner = Ui.dp(this, 24);
        controlsBg.setCornerRadii(new float[]{corner, corner, corner, corner,
                0, 0, 0, 0});
        controls.setBackground(controlsBg);

        statusView = Ui.text(this, "", 15, Color.WHITE);
        statusView.setGravity(Gravity.CENTER);
        // Two lines: "no sound (mic off)" must never be cut off.
        statusView.setMaxLines(2);
        statusView.setMinLines(2);
        statusView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        controls.addView(statusView);

        LinearLayout zoomRow = new LinearLayout(this);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        zoomRow.setGravity(Gravity.CENTER_VERTICAL);
        zoomLabel = Ui.text(this, "Zoom", 14, Color.WHITE);
        zoomRow.addView(zoomLabel);
        zoomBar = new SeekBar(this);
        zoomBar.setContentDescription("Zoom");
        zoomBar.setMinHeight(Ui.dp(this, 48));
        zoomBar.setMax(100);
        zoomBar.setProgressTintList(
                android.content.res.ColorStateList.valueOf(Ui.AMBER));
        zoomBar.setThumbTintList(
                android.content.res.ColorStateList.valueOf(Color.WHITE));
        zoomBar.setEnabled(false); // until the camera reports its range
        zoomBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser && maxZoom > minZoom) {
                    setZoom((float) (minZoom * Math.pow(
                            maxZoom / minZoom, progress / 100.0)));
                }
            }

            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        zoomRow.addView(zoomBar, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        controls.addView(zoomRow);

        controls.addView(lensPill());
        noteChip = new Button(this);
        noteChip.setText("✎ Add note to last capture");
        noteChip.setTextSize(14);
        noteChip.setTextColor(Ui.NAVY);
        noteChip.setBackground(Ui.rounded(this, Color.WHITE, 20));
        noteChip.setMinHeight(Ui.dp(this, 48));
        noteChip.setPadding(Ui.dp(this, 18), Ui.dp(this, 8),
                Ui.dp(this, 18), Ui.dp(this, 8));
        noteChip.setVisibility(View.INVISIBLE);
        noteChip.setOnClickListener(v -> promptSessionNote());
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        noteLp.gravity = Gravity.CENTER_HORIZONTAL;
        noteLp.setMargins(0, 0, 0, Ui.dp(this, 8));
        noteChip.setLayoutParams(noteLp);
        controls.addView(noteChip);
        controls.addView(modePill());

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(galleryColumn(project), fixedColumnParams(72));
        torchButton = roundButton("🔦", "Torch off", v -> toggleTorch());
        torchButton.setAlpha(0.45f); // dim until flash known; tap explains
        torchLabel = (TextView) ((LinearLayout) torchButton.getParent())
                .getChildAt(1);
        row.addView((View) torchButton.getParent(), fixedColumnParams(64));
        flipButton = roundButton("⇋", "Flip camera", v -> flipCamera());
        flipButton.setAlpha(0.45f); // dim until cameras known; tap explains
        flipLabel = (TextView) ((LinearLayout) flipButton.getParent())
                .getChildAt(1);
        row.addView((View) flipButton.getParent(), fixedColumnParams(64));

        shutterButton = new Button(this);
        shutterButton.setTextSize(30);
        shutterButton.setMinWidth(0);
        shutterButton.setMinimumWidth(0);
        shutterButton.setPadding(0, 0, 0, 0);
        shutterButton.setAlpha(0.45f); // dim until preview live; tap explains
        shutterButton.setOnClickListener(v -> {
            v.performHapticFeedback(
                    android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            if (videoMode) {
                if (recording) stopRecordingAndFinish(false);
                else startRecording();
            } else {
                takePhoto();
            }
        });
        LinearLayout shutterColumn = new LinearLayout(this);
        shutterColumn.setOrientation(LinearLayout.VERTICAL);
        shutterColumn.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams shutterLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 68), Ui.dp(this, 68));
        shutterLp.gravity = Gravity.CENTER_HORIZONTAL;
        shutterButton.setLayoutParams(shutterLp);
        shutterColumn.addView(shutterButton);
        shutterLabel = Ui.text(this, "Capture", 13, Color.WHITE);
        shutterLabel.setGravity(Gravity.CENTER);
        shutterColumn.addView(shutterLabel);
        row.addView(shutterColumn, columnParams());

        Button gridButton = roundButton("▦", "Grid", v -> {
            boolean show = gridView.getVisibility() != View.VISIBLE;
            gridView.setVisibility(show ? View.VISIBLE : View.GONE);
            AppSettings.setCameraGrid(this, show);
            if (gridLabel != null) {
                gridLabel.setText(show ? "Grid on" : "Grid off");
            }
        });
        gridLabel = (TextView) ((LinearLayout) gridButton.getParent())
                .getChildAt(1);
        gridLabel.setText(gridView.getVisibility() == View.VISIBLE
                ? "Grid on" : "Grid off");
        row.addView((View) gridButton.getParent(), fixedColumnParams(64));
        controls.addView(row);

        FrameLayout.LayoutParams controlsParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        controlsParams.gravity = Gravity.BOTTOM;
        frame.addView(controls, controlsParams);
        setContentView(frame);
        updateModeUi();
    }

    /**
     * Latest-capture thumbnail, bottom-left, that returns to the
     * project gallery. Fixed 56dp frame with margins inside its
     * 72dp column, image centre-cropped and clipped to rounded
     * corners — the 1.3.0 weighted column + oval background let
     * the bitmap draw outside its frame on tall phones.
     */
    private LinearLayout galleryColumn(JSONObject project) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout thumbFrame = new FrameLayout(this);
        LinearLayout.LayoutParams frameLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 56), Ui.dp(this, 56));
        frameLp.gravity = Gravity.CENTER_HORIZONTAL;
        thumbFrame.setLayoutParams(frameLp);
        galleryThumb = new ImageView(this);
        galleryThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        galleryThumb.setBackground(Ui.rounded(this,
                Color.argb(70, 0xFF, 0xFF, 0xFF), 12, Color.WHITE, 2));
        galleryThumb.setClipToOutline(true);
        galleryThumb.setOutlineProvider(
                new android.view.ViewOutlineProvider() {
                    @Override
                    public void getOutline(View view,
                            android.graphics.Outline outline) {
                        outline.setRoundRect(0, 0, view.getWidth(),
                                view.getHeight(), Ui.dp(
                                        CameraActivity.this, 12));
                    }
                });
        galleryThumb.setImageResource(android.R.drawable.ic_menu_gallery);
        galleryThumb.setContentDescription("Gallery — back to project");
        galleryThumb.setClickable(true);
        galleryThumb.setFocusable(true);
        galleryThumb.setOnClickListener(v -> exitToGallery());
        FrameLayout.LayoutParams thumbLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
        int inset = Ui.dp(this, 2);
        thumbLp.setMargins(inset, inset, inset, inset);
        galleryThumb.setLayoutParams(thumbLp);
        thumbFrame.addView(galleryThumb);
        galleryBadge = new TextView(this);
        galleryBadge.setTextColor(Color.WHITE);
        galleryBadge.setTextSize(12);
        galleryBadge.setTypeface(Typeface.DEFAULT_BOLD);
        galleryBadge.setGravity(Gravity.CENTER);
        galleryBadge.setBackground(Ui.oval(
                Color.rgb(0x09, 0x67, 0xD2), Color.WHITE, Ui.dp(this, 1)));
        galleryBadge.setMinWidth(Ui.dp(this, 22));
        galleryBadge.setMinHeight(Ui.dp(this, 22));
        galleryBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        badgeLp.gravity = Gravity.TOP | Gravity.END;
        galleryBadge.setLayoutParams(badgeLp);
        thumbFrame.addView(galleryBadge);
        column.addView(thumbFrame);
        TextView label = Ui.text(this, "Gallery", 12, Color.WHITE);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        column.addView(label);
        org.json.JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures != null && captures.length() > 0) {
            JSONObject latest = captures.optJSONObject(captures.length() - 1);
            if (latest != null) {
                boolean isVideo = "video".equals(latest.optString("kind"))
                        || latest.optString("file_name")
                                .toLowerCase(java.util.Locale.US).endsWith(".mp4");
                ThumbCache.loadInto(galleryThumb,
                        ProjectStore.displayFile(this, projectId, latest),
                        168, isVideo);
            }
        }
        return column;
    }

    /** Refresh thumbnail + session count badge after a capture. */
    private void updateGalleryThumb(String fileName, boolean isVideo) {
        if (galleryThumb != null) {
            ThumbCache.loadInto(galleryThumb,
                    ProjectStore.childFile(
                            ProjectStore.projectDir(this, projectId),
                            fileName),
                    168, isVideo);
        }
        if (galleryBadge != null) {
            galleryBadge.setText(String.valueOf(sessionCount));
            galleryBadge.setVisibility(
                    sessionCount > 0 ? View.VISIBLE : View.GONE);
            galleryBadge.setContentDescription(sessionCount
                    + " captured this session");
        }
    }

    /** Shutter, pill selection, preview description and status. */
    private void updateModeUi() {
        if (shutterButton == null) return;
        int red = Color.rgb(0xD9, 0x2B, 0x2B);
        if (recording) {
            shutterButton.setText("■");
            shutterButton.setTextColor(red);
            shutterButton.setBackground(Ui.oval(Color.WHITE, red, Ui.dp(this, 4)));
            shutterButton.setContentDescription("Stop recording");
            shutterLabel.setText("Stop");
        } else if (videoMode) {
            shutterButton.setText("●");
            shutterButton.setTextColor(red);
            shutterButton.setBackground(Ui.oval(Color.WHITE,
                    Color.rgb(0xC9, 0xD1, 0xD9), Ui.dp(this, 4)));
            shutterButton.setContentDescription("Start recording video");
            shutterLabel.setText("Record");
        } else {
            // Solid white circle, like a phone camera shutter.
            shutterButton.setText("●");
            shutterButton.setTextColor(Color.WHITE);
            shutterButton.setBackground(Ui.oval(Color.WHITE,
                    Color.rgb(0xC9, 0xD1, 0xD9), Ui.dp(this, 4)));
            shutterButton.setContentDescription("Capture photo");
            shutterLabel.setText("Capture");
        }
        if (photoSegment != null) styleSegment(photoSegment, !videoMode);
        if (videoSegment != null) styleSegment(videoSegment, videoMode);
        if (previewView != null) {
            previewView.setContentDescription(videoMode
                    ? "Video camera preview. Tap to focus, pinch to zoom."
                    : "Camera preview. Tap to focus, pinch to zoom.");
        }
        updateStatusText();
    }

    private void updateStatusText() {
        if (statusView == null || recording) return;
        String mode = !allowModeSwitch ? "Document photo"
                : videoMode ? "Video" : "Photo";
        String silent = videoMode && !audioGranted()
                ? " · no sound (mic off)" : "";
        statusView.setText(mode
                + (frontFacing ? " · front camera"
                        : " · " + formatZoom(zoom) + " lens")
                + (sessionCount > 0
                        ? " · " + sessionCount + " saved" : "")
                + silent);
        if (stampChip != null) {
            // Photos get a burned-in stamp copy; videos carry the
            // stamp in metadata/report only — say which.
            stampChip.setText(videoMode
                    ? (gpsStamp ? "📍 GPS tagged" : "🕐 Time tagged")
                    : (gpsStamp ? "📍 GPS stamp" : "🕐 Time stamp"));
            stampChip.setContentDescription(videoMode
                    ? "Videos are tagged with date and time"
                            + (gpsStamp ? " and GPS" : "")
                            + " in their metadata"
                    : "Captures are stamped with date and time"
                            + (gpsStamp ? " and GPS" : ""));
        }
    }

    private void setModeSwitchEnabled(boolean enabled) {
        // Dimmed while recording/capturing; taps still land so the
        // click handler can explain instead of feeling dead.
        if (modePillView != null) modePillView.setAlpha(enabled ? 1f : 0.45f);
    }

    private LinearLayout.LayoutParams columnParams() {
        return new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    }

    private LinearLayout.LayoutParams fixedColumnParams(int widthDp) {
        return new LinearLayout.LayoutParams(Ui.dp(this, widthDp),
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    /**
     * Lens selector pills (0.5× ultra-wide | 1× main | 3× tele)
     * above the mode pill, like a stock camera. Rebuilt when the
     * camera reports its lenses; hidden for the front camera and
     * while recording controls would be confusing (taps explain).
     */
    private LinearLayout lensPill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        pill.setBackground(Ui.rounded(this,
                Color.argb(70, 0xFF, 0xFF, 0xFF), 24));
        pill.setPadding(Ui.dp(this, 4), Ui.dp(this, 4),
                Ui.dp(this, 4), Ui.dp(this, 4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.setMargins(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        pill.setLayoutParams(lp);
        // INVISIBLE, not GONE: reserving the row keeps the
        // letterboxed preview the same size before/after lens
        // discovery and front/back flips (no framing jump).
        pill.setVisibility(View.INVISIBLE);
        lensPillView = pill;
        return pill;
    }

    private void rebuildLensPill() {
        if (lensPillView == null) return;
        lensPillView.removeAllViews();
        lensSegments.clear();
        boolean show = !frontFacing && lensOptions.size() > 1;
        lensPillView.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
        if (!show) return;
        for (LensOption option : lensOptions) {
            TextView segment = new TextView(this);
            segment.setText(formatZoom(option.ratio));
            segment.setTextSize(15);
            segment.setTypeface(
                    Typeface.create("sans-serif-medium", Typeface.BOLD));
            segment.setGravity(Gravity.CENTER);
            segment.setMinWidth(Ui.dp(this, 56));
            segment.setMinHeight(Ui.dp(this, 48));
            segment.setPadding(Ui.dp(this, 14), Ui.dp(this, 10),
                    Ui.dp(this, 14), Ui.dp(this, 10));
            segment.setClickable(true);
            segment.setFocusable(true);
            segment.setContentDescription("Lens " + formatZoom(option.ratio)
                    + (option.ratio < 0.9f ? ", ultra-wide"
                            : option.ratio > 1.4f ? ", telephoto" : ", main"));
            segment.setOnClickListener(v -> {
                if (recording || startingRecording) {
                    Toast.makeText(this,
                            "Stop recording to switch lens.",
                            Toast.LENGTH_SHORT).show();
                } else if (capturing) {
                    Toast.makeText(this, "Capturing…",
                            Toast.LENGTH_SHORT).show();
                } else {
                    setZoom(option.ratio);
                }
            });
            lensSegments.add(segment);
            lensPillView.addView(segment);
        }
        styleLensSegments();
    }

    private void styleLensSegments() {
        for (int i = 0; i < lensSegments.size()
                && i < lensOptions.size(); i++) {
            boolean selected = Math.abs(lensOptions.get(i).ratio - zoom)
                    < 0.06f;
            TextView segment = lensSegments.get(i);
            segment.setTextColor(selected ? Ui.NAVY : Color.WHITE);
            segment.setBackground(selected
                    ? Ui.rounded(this, Color.WHITE, 20) : null);
        }
    }

    static String formatZoom(float ratio) {
        if (Math.abs(ratio - Math.round(ratio)) < 0.05f) {
            return Math.round(ratio) + "×";
        }
        return String.format(java.util.Locale.US, "%.1f×", ratio);
    }

    private TextView topChip(String label) {
        TextView chip = new TextView(this);
        chip.setText(label);
        chip.setTextSize(14);
        chip.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        chip.setTextColor(Ui.NAVY);
        chip.setSingleLine(true);
        chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chip.setBackground(Ui.rounded(this, Color.WHITE, 20));
        chip.setPadding(Ui.dp(this, 12), Ui.dp(this, 6),
                Ui.dp(this, 12), Ui.dp(this, 6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
        chip.setLayoutParams(lp);
        return chip;
    }

    /**
     * Photo/Video segmented pill, directly above the shutter like a
     * phone camera. Tapping the other side switches mode in place;
     * document captures get a single photo-only segment so there is
     * no dead Video button to discover by tapping.
     */
    private LinearLayout modePill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        pill.setBackground(Ui.rounded(this,
                Color.argb(70, 0xFF, 0xFF, 0xFF), 24));
        pill.setPadding(Ui.dp(this, 4), Ui.dp(this, 4),
                Ui.dp(this, 4), Ui.dp(this, 4));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        pillLp.gravity = Gravity.CENTER_HORIZONTAL;
        pillLp.setMargins(0, Ui.dp(this, 4), 0, Ui.dp(this, 8));
        pill.setLayoutParams(pillLp);
        modePillView = pill;
        if (!allowModeSwitch) {
            photoSegment = modeSegment("📄 Document photo", false);
            pill.addView(photoSegment);
        } else {
            photoSegment = modeSegment("📷 Photo", false);
            videoSegment = modeSegment("🎥 Video", true);
            pill.addView(photoSegment);
            pill.addView(videoSegment);
        }
        return pill;
    }

    private TextView modeSegment(String label, boolean toVideo) {
        TextView segment = new TextView(this);
        segment.setText(label);
        segment.setTextSize(16);
        segment.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        segment.setGravity(Gravity.CENTER);
        segment.setMinHeight(Ui.dp(this, 48));
        segment.setPadding(Ui.dp(this, 16), Ui.dp(this, 10),
                Ui.dp(this, 16), Ui.dp(this, 10));
        segment.setClickable(true);
        segment.setFocusable(true);
        segment.setOnClickListener(v -> {
            if (!allowModeSwitch) {
                Toast.makeText(this,
                        "Documents are captured as photos.",
                        Toast.LENGTH_SHORT).show();
            } else if (recording || startingRecording) {
                Toast.makeText(this, "Stop recording to switch mode.",
                        Toast.LENGTH_SHORT).show();
            } else if (capturing) {
                Toast.makeText(this, "Capturing…", Toast.LENGTH_SHORT).show();
            } else if (toVideo != videoMode) {
                switchMode(toVideo);
            }
        });
        return segment;
    }

    private void styleSegment(TextView segment, boolean selected) {
        segment.setTextColor(selected ? Ui.NAVY : Color.WHITE);
        segment.setBackground(selected
                ? Ui.rounded(this, Color.WHITE, 20) : null);
        String label = segment.getText().toString();
        int space = label.indexOf(' ');
        String name = space >= 0 ? label.substring(space + 1) : label;
        segment.setContentDescription(name
                + (selected ? " mode, selected" : " mode"));
    }

    /**
     * Switch Photo/Video without leaving the camera: close the
     * pipeline, mint a fresh pending file name for the new kind,
     * persist it to the same pending-capture store MainActivity
     * uses (process-death recovery follows the switch), restyle the
     * shutter/pill/status, and reopen with the right pipeline
     * (ImageReader vs MediaRecorder sizes). Front/back, zoom, torch
     * and project are preserved. The mic is asked for on first
     * entry to video; a permanent denial records silent video.
     */
    private void switchMode(boolean toVideo) {
        if (finished || recording || startingRecording || capturing
                || pendingWrites > 0 || toVideo == videoMode
                || !allowModeSwitch) {
            return;
        }
        closeCamera();
        sizeFallbackLevel = 0;
        focusRegion = null;
        videoMode = toVideo;
        fileName = uniqueCaptureName(toVideo ? "VID_" : "IMG_",
                toVideo ? ".mp4" : ".jpg");
        getSharedPreferences("pending_capture", MODE_PRIVATE).edit()
                .putString("project_id", projectId)
                .putString("file_name", fileName)
                .putBoolean("is_video", toVideo)
                .putBoolean("is_document", false)
                .putLong("started_at", System.currentTimeMillis())
                .commit();
        updateIntentExtras();
        updateModeUi();
        if (toVideo && !audioGranted() && shouldAskAudio()) {
            getSharedPreferences("camera_prefs", MODE_PRIVATE).edit()
                    .putBoolean("audio_asked", true).apply();
            permissionRequestPending = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},
                    REQ_PERMISSIONS);
            // The dialog pauses us; callback + onResume reopen.
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            openWhenReady();
        }
    }

    /** Timestamp name that cannot overwrite an existing capture. */
    private synchronized String uniqueCaptureName(String prefix, String ext) {
        // Cache the project's capture names once: re-parsing the
        // whole project JSON on the UI thread for every rapid-fire
        // shot stalled the shutter in large projects.
        if (!usedNamesLoaded) {
            usedNamesLoaded = true;
            JSONObject project = ProjectStore.load(this, projectId);
            org.json.JSONArray captures = project == null ? null
                    : project.optJSONArray("captures");
            if (captures != null) {
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c != null) {
                        usedCaptureNames.add(c.optString("file_name"));
                    }
                }
            }
        }
        java.util.Set<String> used = usedCaptureNames;
        File dir = ProjectStore.projectDir(this, projectId);
        // Sequence + random suffix: rapid captures in the same
        // millisecond must never mint the same name.
        String stem = prefix + System.currentTimeMillis()
                + "_" + (++captureSequence) + "_"
                + Integer.toHexString(
                        (int) (Math.random() * 0xFFFF));
        String name = stem + ext;
        for (int n = 1; used.contains(name)
                || new File(dir, name).exists(); n++) {
            name = stem + "_" + n + ext;
        }
        used.add(name);
        return name;
    }

    /** Keep the activity intent in step for process-death restore. */
    private void updateIntentExtras() {
        Intent intent = new Intent(this, CameraActivity.class);
        intent.putExtra(EXTRA_PROJECT_ID, projectId);
        intent.putExtra(EXTRA_FILE_NAME, fileName);
        intent.putExtra(EXTRA_VIDEO, videoMode);
        intent.putExtra(EXTRA_ALLOW_MODE_SWITCH, allowModeSwitch);
        intent.putExtra(EXTRA_FRONT_FACING, frontFacing);
        setIntent(intent);
    }

    /** Result extras telling MainActivity the final pending file. */
    private Intent resultIntent() {
        Intent result = new Intent();
        result.putExtra(EXTRA_FILE_NAME, fileName);
        result.putExtra(EXTRA_VIDEO, videoMode);
        result.putExtra(EXTRA_SESSION_COUNT, sessionCount);
        return result;
    }

    /**
     * Round translucent icon button with a label underneath.
     * Returns the button; its parent is the labelled column to add.
     */
    private Button roundButton(String icon, String label,
                               View.OnClickListener onClick) {
        Button button = new Button(this);
        button.setText(icon);
        button.setTextSize(22);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(0, 0, 0, 0);
        button.setTextColor(Color.WHITE);
        button.setBackground(Ui.oval(
                Color.argb(70, 0xFF, 0xFF, 0xFF), Color.TRANSPARENT, 0));
        button.setContentDescription(label);
        button.setOnClickListener(onClick);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams buttonLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 52), Ui.dp(this, 52));
        buttonLp.gravity = Gravity.CENTER_HORIZONTAL;
        button.setLayoutParams(buttonLp);
        column.addView(button);
        TextView labelView = Ui.text(this, label, 12, Color.WHITE);
        labelView.setGravity(Gravity.CENTER);
        labelView.setSingleLine(true);
        labelView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        column.addView(labelView);
        return button;
    }

    /** Rule-of-thirds overlay. */
    private static final class GridView extends View {
        private final Paint paint = new Paint();

        GridView(Context context) {
            super(context);
            paint.setColor(Color.argb(120, 255, 255, 255));
            paint.setStrokeWidth(2f);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            for (int i = 1; i <= 2; i++) {
                canvas.drawLine(w * i / 3f, 0, w * i / 3f, h, paint);
                canvas.drawLine(0, h * i / 3f, w, h * i / 3f, paint);
            }
        }
    }

    // ---------- camera setup ----------

    private void openWhenReady() {
        if (previewView == null || !previewView.isAvailable()) {
            // The SurfaceTextureListener calls back when ready.
            return;
        }
        if (camera != null && session == null && !recording
                && !startingRecording) {
            // Camera opened before the surface existed: create the
            // session now instead of leaving a dead preview.
            createSession(generation);
        } else {
            openCamera();
        }
    }

    private static float firstFocal(CameraCharacteristics chars) {
        float[] focals = chars.get(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return focals == null || focals.length == 0 ? 0f : focals[0];
    }

    private static long pixelArea(CameraCharacteristics chars) {
        Size size = chars.get(
                CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        return size == null ? 0
                : (long) size.getWidth() * size.getHeight();
    }

    /** Depth/IR aux cameras lack BACKWARD_COMPATIBLE and must
     *  never appear as a lens pill or the front camera. */
    private static boolean isBackwardCompatible(
            CameraCharacteristics chars) {
        int[] caps = chars.get(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) return true;
        for (int cap : caps) {
            if (cap == CameraCharacteristics
                    .REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLogicalMulti(CameraCharacteristics chars) {
        int[] caps = chars.get(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) return false;
        for (int cap : caps) {
            if (cap == CameraCharacteristics
                    .REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) {
                return true;
            }
        }
        return false;
    }

    /**
     * Build rear lens options from focal lengths. Main lens =
     * logical multi-camera if present, else the largest rear
     * sensor. Ratios are focal/mainFocal, rounded to stock-camera
     * steps (0.5/1/2/3/5) when close. Options the logical camera
     * can reach by zoom ratio use it; others open directly.
     */
    private void discoverLenses(CameraManager manager,
                                List<String> rearIds) {
        lensOptions.clear();
        mainRearId = null;
        if (rearIds.isEmpty()) return;
        try {
            String logicalId = null;
            String largestId = null;
            long largestArea = -1;
            for (String id : rearIds) {
                CameraCharacteristics chars;
                try {
                    chars = manager.getCameraCharacteristics(id);
                } catch (Exception e) {
                    continue;
                }
                if (!isBackwardCompatible(chars)) continue;
                if (logicalId == null && isLogicalMulti(chars)
                        && chars.getPhysicalCameraIds().size() > 1) {
                    logicalId = id;
                }
                long area = pixelArea(chars);
                if (area > largestArea) {
                    largestArea = area;
                    largestId = id;
                }
            }
            mainRearId = logicalId != null ? logicalId : largestId;
            CameraCharacteristics mainChars =
                    manager.getCameraCharacteristics(mainRearId);
            float mainFocal = firstFocal(mainChars);
            if (mainFocal <= 0f) return;
            java.util.Set<String> covered = new java.util.HashSet<>();
            covered.add(mainRearId);
            // Physical lenses inside the logical camera.
            if (logicalId != null) {
                android.util.Range<Float> range = null;
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    range = mainChars.get(CameraCharacteristics
                            .CONTROL_ZOOM_RATIO_RANGE);
                }
                if (range != null) {
                    discoveredZoomRatioMax = range.getUpper();
                }
                for (String physicalId : mainChars.getPhysicalCameraIds()) {
                    covered.add(physicalId);
                    CameraCharacteristics phys;
                    try {
                        phys = manager
                                .getCameraCharacteristics(physicalId);
                    } catch (Exception e) {
                        continue;
                    }
                    if (!isBackwardCompatible(phys)) continue;
                    float focal = firstFocal(phys);
                    if (focal <= 0f) continue;
                    float ratio = snapRatio(focal / mainFocal);
                    boolean viaZoom = range != null
                            && ratio >= range.getLower() - 0.05f
                            && ratio <= range.getUpper() + 0.05f;
                    addLensOption(new LensOption(ratio,
                            viaZoom ? logicalId : physicalId, viaZoom));
                }
            }
            // Standalone rear cameras not covered above (ultra-wide
            // is often separate on Samsung): open directly.
            for (String id : rearIds) {
                if (covered.contains(id)) continue;
                CameraCharacteristics chars;
                try {
                    chars = manager.getCameraCharacteristics(id);
                } catch (Exception e) {
                    continue;
                }
                if (!isBackwardCompatible(chars)) continue;
                float focal = firstFocal(chars);
                if (focal <= 0f) continue;
                float ratio = snapRatio(focal / mainFocal);
                if (ratio < 0.35f || ratio > 12f) continue;
                addLensOption(new LensOption(ratio, id, false));
            }
            if (lensOptions.isEmpty()) {
                addLensOption(new LensOption(1f, mainRearId, false));
            }
            boolean hasMain = false;
            for (LensOption option : lensOptions) {
                if (Math.abs(option.ratio - 1f) < 0.06f) hasMain = true;
            }
            if (!hasMain) {
                addLensOption(new LensOption(1f, mainRearId,
                        logicalId != null));
            }
            lensOptions.sort((a, b) -> Float.compare(a.ratio, b.ratio));
            // Single-lens fallback: honest digital zoom steps.
            if (lensOptions.size() == 1) {
                Float digital = mainChars.get(CameraCharacteristics
                        .SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
                float max = digital == null ? 1f
                        : Math.min(8f, digital);
                if (max >= 2f) {
                    addLensOption(new LensOption(2f, mainRearId, false, 1f));
                }
                if (max >= 4f) {
                    addLensOption(new LensOption(4f, mainRearId, false, 1f));
                }
                lensOptions.sort((a, b) -> Float.compare(a.ratio, b.ratio));
            }
        } catch (Exception ignored) {
            // Lens discovery is best-effort; main camera still opens.
            if (lensOptions.isEmpty() && mainRearId != null) {
                lensOptions.add(new LensOption(1f, mainRearId, false));
            }
        }
    }

    private void addLensOption(LensOption option) {
        if (failedLensIds.contains(option.openId)
                && !option.openId.equals(mainRearId)) {
            return;
        }
        for (LensOption existing : lensOptions) {
            if (Math.abs(existing.ratio - option.ratio) < 0.12f) return;
        }
        lensOptions.add(option);
    }

    /** Snap a focal ratio to a stock-camera step (Rust core). */
    static float snapRatio(float ratio) {
        try {
            return (float) Native.snapZoomRatio(ratio);
        } catch (Throwable ignored) {
            return ratio <= 0f ? 1f : Math.round(ratio * 10f) / 10f;
        }
    }

    /** Lens option whose camera should be open at this zoom. */
    private LensOption lensForZoom(float wanted) {
        LensOption best = null;
        for (LensOption option : lensOptions) {
            if (option.ratio <= wanted + 0.06f) best = option;
        }
        return best != null ? best
                : lensOptions.isEmpty() ? null : lensOptions.get(0);
    }

    private void openCamera() {
        // Guard the async open: onResume, the surface listener and
        // the permission callback can all ask, and camera stays null
        // until onOpened — without this a second call leaked an
        // ImageReader and blocked on the old semaphore, then failed
        // as "camera busy".
        if (finished || camera != null || handler == null) return;
        if (opening) {
            // A flip/lens switch raced an in-flight open: remember
            // the request instead of starting a second concurrent
            // open (HAL "max cameras" error) or dropping it (dead
            // preview). The stale callback re-opens for us.
            pendingOpenWanted = true;
            return;
        }
        pendingOpenWanted = false;
        opening = true;
        final int gen = generation;
        openingGeneration = gen;
        try {
            CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
            if (manager == null) {
                opening = false;
                fail("No camera service on this device.");
                return;
            }
            String chosen = null;
            String fallback = null;
            boolean fallbackFront = false;
            hasFrontCamera = false;
            hasBackCamera = false;
            List<String> rearIds = new ArrayList<>();
            String frontId = null;
            long frontArea = -1;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics chars;
                try {
                    chars = manager.getCameraCharacteristics(id);
                } catch (Exception e) {
                    continue;
                }
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                boolean isFront = facing != null
                        && facing == CameraCharacteristics.LENS_FACING_FRONT;
                boolean isBack = facing != null
                        && facing == CameraCharacteristics.LENS_FACING_BACK;
                // External/auxiliary/depth cameras are neither:
                // never present one as the back camera.
                if (isFront && isBackwardCompatible(chars)) {
                    hasFrontCamera = true;
                    long area = pixelArea(chars);
                    if (area > frontArea) {
                        frontArea = area;
                        frontId = id;
                    }
                }
                if (isBack) {
                    hasBackCamera = true;
                    rearIds.add(id);
                }
                if (fallback == null && (isBack || isFront)
                        && isBackwardCompatible(chars)) {
                    fallback = id;
                    fallbackFront = isFront;
                }
            }
            // Lens discovery (1.4.0): build 0.5x/1x/3x options from
            // focal lengths. Prefer the logical multi-camera (HAL
            // switches physical lenses via CONTROL_ZOOM_RATIO);
            // standalone rear cameras the logical set does not
            // cover (common for ultra-wide on Samsung) are opened
            // directly. Generic — nothing model-specific.
            discoverLenses(manager, rearIds);
            cameraKnown = true;
            if (frontFacing) {
                chosen = frontId;
                currentLensBase = 1f;
            } else if (forcedCameraId != null
                    && rearIds.contains(forcedCameraId)) {
                chosen = forcedCameraId;
            } else if (mainRearId != null) {
                chosen = mainRearId;
            }
            if (chosen == null) {
                chosen = fallback;
                frontFacing = fallbackFront;
            }
            if (chosen == null) {
                opening = false;
                fail("No camera found on this device.");
                return;
            }
            cameraId = chosen;
            CameraCharacteristics chars = manager.getCameraCharacteristics(cameraId);
            Boolean flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            hasFlash = flash != null && flash;
            // Keep torchOn as the user's intent across a lens
            // without a flash (ultra-wide): it resumes on the main
            // lens instead of being silently forgotten.
            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation == null ? 90 : orientation;
            sensorArray = chars.get(
                    CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            // Zoom range: logical cameras report a zoom-ratio
            // range (API 30+) that may start below 1 (ultra-wide);
            // otherwise digital zoom from the open lens.
            useZoomRatio = false;
            zoomRatioMin = 1f;
            zoomRatioMax = 1f;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.util.Range<Float> range = chars.get(
                        CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                if (range != null && range.getUpper() > range.getLower()) {
                    useZoomRatio = true;
                    zoomRatioMin = range.getLower();
                    zoomRatioMax = range.getUpper();
                }
            }
            Float digitalZoom = chars.get(
                    CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            float digitalMax = digitalZoom == null ? 1f
                    : Math.max(1f, Math.min(10f, digitalZoom));
            digitalMaxOpen = digitalMax;
            availableAfModes = chars.get(
                    CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            Integer afRegions = chars.get(
                    CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            Integer aeRegions = chars.get(
                    CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
            maxAfRegions = afRegions == null ? 0 : afRegions;
            maxAeRegions = aeRegions == null ? 0 : aeRegions;
            int[] oisModes = chars.get(CameraCharacteristics
                    .LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
            oisAvailable = oisModes != null && containsMode(oisModes,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
            int[] eisModes = chars.get(CameraCharacteristics
                    .CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
            eisAvailable = eisModes != null && containsMode(eisModes,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
            availableNrModes = chars.get(CameraCharacteristics
                    .NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
            availableEdgeModes = chars.get(CameraCharacteristics
                    .EDGE_AVAILABLE_EDGE_MODES);
            aeFpsRanges = chars.get(CameraCharacteristics
                    .CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
            if (frontFacing) {
                minZoom = 1f;
                maxZoom = digitalMax;
                currentLensBase = 1f;
            } else {
                minZoom = lensOptions.isEmpty() ? 1f
                        : lensOptions.get(0).ratio;
                float lensMax = lensOptions.isEmpty() ? 1f
                        : lensOptions.get(lensOptions.size() - 1).ratio;
                // Stable across lens switches: previously maxZoom
                // depended on the open lens, so the slider thumb
                // jumped on every lens change at the same zoom.
                // Physical max (option.base) — not lensMax, which
                // for single-lens digital steps is 4x and would
                // claim 4*digitalMax zoom the crop cannot reach.
                float physicalMax = 1f;
                for (LensOption option : lensOptions) {
                    physicalMax = Math.max(physicalMax, option.base);
                }
                maxZoom = Math.max(lensMax, Math.max(
                        discoveredZoomRatioMax,
                        physicalMax * digitalMax));
                maxZoom = Math.min(maxZoom, 30f);
            }
            zoom = Math.max(minZoom, Math.min(maxZoom, zoom));
            StreamConfigurationMap map = chars.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                opening = false;
                fail("This camera cannot be used by SiteCam.");
                return;
            }
            jpegSizes = map.getOutputSizes(ImageFormat.JPEG);
            previewSizes = map.getOutputSizes(SurfaceTexture.class);
            recorderSizes = map.getOutputSizes(MediaRecorder.class);
            captureSize = videoMode
                    ? chooseSize(recorderSizes,
                            sizeFallbackLevel >= 2 ? 1280 : 1920,
                            sizeFallbackLevel >= 2 ? 720 : 1080)
                    : chooseCaptureSize(jpegSizes, sensorArray,
                            sizeFallbackLevel >= 2
                                    ? 8_000_000L : 12_500_000L);
            previewSize = choosePreviewSize(previewSizes, captureSize,
                    sizeFallbackLevel >= 1 ? 1280 : 1920);
            layoutPreview();
            if (!videoMode) {
                if (imageReader != null) imageReader.close();
                imageReader = ImageReader.newInstance(captureSize.getWidth(),
                        captureSize.getHeight(), ImageFormat.JPEG, 3);
                imageReader.setOnImageAvailableListener(
                        reader -> savePhoto(reader), handler);
            }
            updateControlAvailability();
            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    if (gen != generation) {
                        // Closed/flipped/paused while opening: this
                        // device is stale, never adopt it.
                        device.close();
                        retryOpenIfWanted(gen);
                        return;
                    }
                    opening = false;
                    camera = device;
                    createSession(gen);
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    device.close();
                    if (gen != generation) {
                        retryOpenIfWanted(gen);
                        return;
                    }
                    opening = false;
                    camera = null;
                    handleCameraLost("Camera disconnected.", -1);
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    device.close();
                    if (gen != generation) {
                        retryOpenIfWanted(gen);
                        return;
                    }
                    opening = false;
                    camera = null;
                    handleCameraLost(error == CameraDevice.StateCallback
                                    .ERROR_CAMERA_IN_USE
                            || error == CameraDevice.StateCallback
                                    .ERROR_MAX_CAMERAS_IN_USE
                            ? "Camera is in use by another app."
                            : "Camera error " + error + ".", error);
                }
            }, handler);
        } catch (Exception e) {
            opening = false;
            // Busy/disabled/aux-lens failures must not eject the
            // user to the system camera (which is busy too, or
            // loses the project): retry / fall back in place.
            int reason = e instanceof CameraAccessException
                    ? ((CameraAccessException) e).getReason() : -1;
            handleCameraLost(reason == CameraAccessException.CAMERA_IN_USE
                            || reason == CameraAccessException
                                    .MAX_CAMERAS_IN_USE
                            ? "Camera is in use by another app."
                            : "Could not open the camera"
                                    + (e.getMessage() == null ? "."
                                            : ": " + e.getMessage()),
                    reason == CameraAccessException.CAMERA_IN_USE
                            ? CameraDevice.StateCallback.ERROR_CAMERA_IN_USE
                            : -1);
        }
    }

    private static boolean containsMode(int[] modes, int wanted) {
        if (modes == null) return false;
        for (int mode : modes) if (mode == wanted) return true;
        return false;
    }

    /**
     * Camera lost/busy/error: save a partial recording if one was
     * running, drop a failed auxiliary lens back to the main lens,
     * and retry in place. Only a persistent main-camera failure
     * falls through to failOrRetry's system-camera fallback; a
     * busy camera stays here with an explanation (the system
     * camera cannot open it either).
     */
    private void handleCameraLost(String message, int errorCode) {
        runOnUiThread(() -> {
            if (finished) return;
            boolean wasRecording = recording || startingRecording;
            String savedName = fileName;
            long takenAt = captureTakenAt;
            closeCamera();
            if (wasRecording) {
                File out = ProjectStore.childFile(
                        ProjectStore.projectDir(this, projectId), savedName);
                if (out.exists() && out.length() > 0
                        && PhotoFiles.videoDurationMs(out) > 0) {
                    // fileName may have been re-minted by close
                    // paths; finalise under the recorded name.
                    String current = fileName;
                    fileName = savedName;
                    onCaptureSaved(savedName, true, takenAt);
                    fileName = current.equals(savedName)
                            ? fileName : current;
                } else {
                    out.delete();
                }
                Toast.makeText(this, message
                        + " Recording stopped.", Toast.LENGTH_LONG).show();
            }
            boolean busy = errorCode == CameraDevice.StateCallback
                            .ERROR_CAMERA_IN_USE
                    || errorCode == CameraDevice.StateCallback
                            .ERROR_MAX_CAMERAS_IN_USE;
            if (busy) {
                statusView.setText(message
                        + " Close the other app, then tap the shutter.");
                updateModeUi();
                statusView.setText(message
                        + " Close the other app, then tap the shutter.");
                return;
            }
            if (dropFailedLens(message)) return;
            failOrRetry(message);
        });
    }

    /** A standalone lens that will not open/configure: remove its
     *  pill and reopen the main lens at 1x instead of failing. */
    private boolean dropFailedLens(String message) {
        if (frontFacing || forcedCameraId == null
                || forcedCameraId.equals(mainRearId)) {
            return false;
        }
        String failedId = forcedCameraId;
        failedLensIds.add(failedId);
        lensOptions.removeIf(o -> failedId.equals(o.openId));
        forcedCameraId = null;
        currentLensBase = 1f;
        zoom = Math.max(minZoom, Math.min(maxZoom, 1f));
        sizeFallbackLevel = 0;
        Toast.makeText(this, "That lens could not open — "
                + "back to the main lens.", Toast.LENGTH_LONG).show();
        statusView.setText("Switching to main lens…");
        closeCamera();
        rebuildLensPill();
        updateZoomUi();
        openCamera();
        return true;
    }

    /**
     * A stale open finished after a pause/flip/switch already asked
     * for a fresh one that may have lost the race for the hardware:
     * try once more if we are resumed and still cameraless.
     */
    private void retryOpenIfWanted(int staleGen) {
        if (openingGeneration == staleGen) opening = false;
        if (resumed && !finished && camera == null && !opening
                && pendingOpenWanted) {
            runOnUiThread(this::openWhenReady);
        }
    }

    /** Torch/flip/zoom reflect what this camera can actually do. */
    private void updateControlAvailability() {
        if (torchButton != null) {
            boolean screen = !hasFlash && frontFacing;
            torchButton.setAlpha(hasFlash || screen ? 1f : 0.45f);
            String label = screen
                    ? (screenLight ? "Light on" : "Screen light")
                    : !hasFlash ? "No torch"
                    : torchOn ? "Torch on" : "Torch off";
            torchButton.setContentDescription(label);
            if (torchLabel != null) torchLabel.setText(label);
        }
        if (flipButton != null) {
            boolean canFlip = hasFrontCamera && hasBackCamera;
            flipButton.setAlpha(canFlip ? 1f : 0.45f);
            if (flipLabel != null) {
                flipLabel.setText(canFlip ? "Flip camera" : "One camera");
            }
        }
        if (zoomBar != null) {
            zoomBar.setEnabled(maxZoom > minZoom);
            zoomBar.setAlpha(maxZoom > minZoom ? 1f : 0.45f);
        }
        updateZoomUi();
        rebuildLensPill();
        updateStatusText();
    }

    /** Largest size within the bounds, preferring a 16:9-ish shape. */
    private static Size chooseSize(Size[] sizes, int maxWidth, int maxHeight) {
        if (sizes == null || sizes.length == 0) return new Size(1280, 720);
        Size best = null;
        long bestArea = -1;
        int maxLong = Math.max(maxWidth, maxHeight);
        int maxShort = Math.min(maxWidth, maxHeight);
        for (Size size : sizes) {
            int longest = Math.max(size.getWidth(), size.getHeight());
            int shortest = Math.min(size.getWidth(), size.getHeight());
            if (longest > maxLong || shortest > maxShort) continue;
            long area = (long) size.getWidth() * size.getHeight();
            if (area > bestArea) {
                bestArea = area;
                best = size;
            }
        }
        if (best != null) return best;
        Size smallest = sizes[0];
        for (Size size : sizes) {
            if ((long) size.getWidth() * size.getHeight()
                    < (long) smallest.getWidth() * smallest.getHeight()) {
                smallest = size;
            }
        }
        return smallest;
    }

    /**
     * Capture size at the sensor's native aspect ratio (full
     * field of view), largest up to ~12MP. Picking an arbitrary
     * largest size can select a cropped sensor mode; matching
     * the active-array aspect keeps the whole scene.
     */
    private static Size chooseCaptureSize(Size[] sizes, Rect sensorArray) {
        return chooseCaptureSize(sizes, sensorArray, 12_500_000L);
    }

    private static Size chooseCaptureSize(Size[] sizes, Rect sensorArray,
                                          long maxArea) {
        if (sizes == null || sizes.length == 0) return new Size(1920, 1440);
        double sensorAspect = sensorArray == null ? 4.0 / 3.0
                : (double) sensorArray.width() / sensorArray.height();
        Size best = null;
        long bestArea = -1;
        for (Size size : sizes) {
            long area = (long) size.getWidth() * size.getHeight();
            if (area > maxArea) continue;
            double aspect = (double) size.getWidth() / size.getHeight();
            if (Math.abs(aspect - sensorAspect) > 0.02) continue;
            if (area > bestArea) {
                bestArea = area;
                best = size;
            }
        }
        return best != null ? best
                : chooseSize(sizes,
                        maxArea < 12_500_000L ? 3264 : 4032,
                        maxArea < 12_500_000L ? 2448 : 3024);
    }

    /**
     * Preview size matching the capture aspect ratio, so what is
     * framed is what is captured. Bound is by area/long side so
     * 4:3 previews (1920x1440) are not excluded by a 1080p
     * short-side cap.
     */
    private static Size choosePreviewSize(Size[] sizes, Size capture) {
        return choosePreviewSize(sizes, capture, 1920);
    }

    private static Size choosePreviewSize(Size[] sizes, Size capture,
                                          int maxLong) {
        if (sizes == null || sizes.length == 0) return new Size(1280, 720);
        double captureAspect = (double) capture.getWidth() / capture.getHeight();
        Size best = null;
        long bestArea = -1;
        for (Size size : sizes) {
            if (Math.max(size.getWidth(), size.getHeight()) > maxLong
                    || (long) size.getWidth() * size.getHeight()
                            > (long) maxLong * maxLong * 3 / 4) {
                continue;
            }
            double aspect = (double) size.getWidth() / size.getHeight();
            if (Math.abs(aspect - captureAspect) > 0.02) continue;
            long area = (long) size.getWidth() * size.getHeight();
            if (area > bestArea) {
                bestArea = area;
                best = size;
            }
        }
        return best != null ? best
                : chooseSize(sizes, maxLong, maxLong * 3 / 4);
    }

    private void createSession() {
        createSession(generation);
    }

    private void createSession(int gen) {
        if (camera == null || previewView == null
                || !previewView.isAvailable()) {
            return;
        }
        if (sessionCreatingGeneration == gen) {
            // onResume + surface-available + permission callback
            // can all ask while a session is configuring; a second
            // createCaptureSession leaked surfaces and raced the
            // repeating request.
            return;
        }
        sessionCreatingGeneration = gen;
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            texture.setDefaultBufferSize(previewSize.getWidth(),
                    previewSize.getHeight());
            if (previewView.getWidth() > 0) {
                configureTransform(previewView.getWidth(),
                        previewView.getHeight());
            }
            if (currentPreviewSurface != null) {
                currentPreviewSurface.release();
            }
            Surface previewSurface = new Surface(texture);
            currentPreviewSurface = previewSurface;
            List<Surface> surfaces = new ArrayList<>();
            surfaces.add(previewSurface);
            if (!videoMode && imageReader != null) {
                surfaces.add(imageReader.getSurface());
            }
            camera.createCaptureSession(surfaces,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession configured) {
                            if (sessionCreatingGeneration == gen) {
                                sessionCreatingGeneration = -1;
                            }
                            if (gen != generation) {
                                configured.close();
                                return;
                            }
                            session = configured;
                            startPreview(previewSurface);
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession failed) {
                            if (sessionCreatingGeneration == gen) {
                                sessionCreatingGeneration = -1;
                            }
                            failed.close();
                            if (gen != generation) return;
                            // Stream combination rejected (large
                            // preview + full-size JPEG on an aux
                            // lens): shrink preview, then capture,
                            // before giving up on this lens/camera.
                            if (sizeFallbackLevel < 2
                                    && previewSizes != null) {
                                sizeFallbackLevel++;
                                runOnUiThread(() -> {
                                    if (gen != generation
                                            || camera == null) return;
                                    captureSize = videoMode
                                            ? chooseSize(recorderSizes,
                                                    sizeFallbackLevel >= 2
                                                            ? 1280 : 1920,
                                                    sizeFallbackLevel >= 2
                                                            ? 720 : 1080)
                                            : chooseCaptureSize(jpegSizes,
                                                    sensorArray,
                                                    sizeFallbackLevel >= 2
                                                            ? 8_000_000L
                                                            : 12_500_000L);
                                    previewSize = choosePreviewSize(
                                            previewSizes, captureSize, 1280);
                                    layoutPreview();
                                    if (!videoMode) {
                                        if (imageReader != null) {
                                            imageReader.close();
                                        }
                                        imageReader = ImageReader
                                                .newInstance(
                                                        captureSize.getWidth(),
                                                        captureSize.getHeight(),
                                                        ImageFormat.JPEG, 3);
                                        imageReader
                                                .setOnImageAvailableListener(
                                                        reader -> savePhoto(reader),
                                                        handler);
                                    }
                                    createSession(gen);
                                });
                                return;
                            }
                            runOnUiThread(() -> {
                                if (!dropFailedLens(
                                        "Camera preview could not start.")) {
                                    failOrRetry(
                                            "Camera preview could not start.");
                                }
                            });
                        }
                    }, handler);
        } catch (Exception e) {
            if (sessionCreatingGeneration == gen) {
                sessionCreatingGeneration = -1;
            }
            handleCameraLost("Camera preview failed"
                    + (e.getMessage() == null ? "." : ": " + e.getMessage()),
                    -1);
        }
    }

    private CaptureRequest.Builder previewBuilder(Surface previewSurface)
            throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(
                videoMode ? CameraDevice.TEMPLATE_RECORD
                        : CameraDevice.TEMPLATE_PREVIEW);
        builder.addTarget(previewSurface);
        if (recording && recordingSurface != null) {
            builder.addTarget(recordingSurface);
        }
        applyCommonSettings(builder);
        return builder;
    }

    /** AF mode this lens actually supports: fixed-focus ultra-wide
     *  / front cameras may not offer CONTINUOUS_PICTURE, and asking
     *  for an unsupported mode can fail the whole request. */
    private int preferredAfMode(boolean wantAuto) {
        if (availableAfModes == null) {
            return wantAuto ? CaptureRequest.CONTROL_AF_MODE_AUTO
                    : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
        }
        int[] order = wantAuto
                ? new int[]{CaptureRequest.CONTROL_AF_MODE_AUTO,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO}
                : videoMode || recording
                ? new int[]{CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                        CaptureRequest.CONTROL_AF_MODE_AUTO}
                : new int[]{CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO,
                        CaptureRequest.CONTROL_AF_MODE_AUTO};
        for (int mode : order) {
            if (containsMode(availableAfModes, mode)) return mode;
        }
        return CaptureRequest.CONTROL_AF_MODE_OFF;
    }

    private void applyCommonSettings(CaptureRequest.Builder builder) {
        boolean focusActive = focusRegion != null
                && System.currentTimeMillis() - focusRegionAt < 15_000;
        builder.set(CaptureRequest.CONTROL_AF_MODE,
                preferredAfMode(focusActive));
        builder.set(CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_ON);
        if (focusActive) {
            // Tap focus must reach the still/video request too:
            // previously it only moved a preview metering region
            // that refreshPreview immediately discarded, so the
            // photo focused wherever continuous AF chose.
            if (maxAfRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS,
                        new MeteringRectangle[]{focusRegion});
            }
            if (maxAeRegions > 0) {
                builder.set(CaptureRequest.CONTROL_AE_REGIONS,
                        new MeteringRectangle[]{focusRegion});
            }
        }
        if (oisAvailable) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        }
        if (videoMode && eisAvailable) {
            // Video-only EIS (preview shows the same crop, so
            // framing stays honest); photos keep full FOV + OIS.
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        }
        android.util.Range<Integer> fps = preferredFpsRange();
        if (fps != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);
        }
        if (hasFlash) {
            builder.set(CaptureRequest.FLASH_MODE, torchOn
                    ? CaptureRequest.FLASH_MODE_TORCH
                    : CaptureRequest.FLASH_MODE_OFF);
        }
        if (useZoomRatio && android.os.Build.VERSION.SDK_INT >= 30) {
            // Logical multi-camera: HAL switches physical lenses
            // (ultra-wide/main/tele) as the ratio crosses them.
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO,
                    Math.max(zoomRatioMin, Math.min(zoomRatioMax, zoom)));
        } else {
            Rect crop = cropRegion();
            if (crop != null) {
                builder.set(CaptureRequest.SCALER_CROP_REGION, crop);
            }
        }
    }

    /** Widest AE fps range reaching 30 with a low-light floor
     *  (>=15): a fixed 30-30 range forces short exposures and
     *  noisy dark video; 15-30 lets AE lengthen the exposure. */
    private android.util.Range<Integer> preferredFpsRange() {
        if (aeFpsRanges == null) return null;
        android.util.Range<Integer> best = null;
        for (android.util.Range<Integer> range : aeFpsRanges) {
            if (range.getUpper() < 30 || range.getLower() < 15
                    || range.getLower() > 30) {
                continue;
            }
            if (best == null || range.getLower() < best.getLower()
                    || (range.getLower().equals(best.getLower())
                            && range.getUpper() < best.getUpper())) {
                best = range;
            }
        }
        return best;
    }

    /** Repeating-request callback: completes tap-focus when AF
     *  locks (or fails to), instead of cancelling it instantly. */
    private final CameraCaptureSession.CaptureCallback previewCallback =
            new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession s,
                        CaptureRequest request, TotalCaptureResult result) {
                    if (!focusPending) return;
                    Integer afState = result.get(
                            CaptureResult.CONTROL_AF_STATE);
                    if (afState == null) return;
                    if (afState == CaptureResult
                                    .CONTROL_AF_STATE_FOCUSED_LOCKED
                            || afState == CaptureResult
                                    .CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                        focusPending = false;
                        mainHandler.removeCallbacks(focusTimeout);
                        runOnUiThread(() -> {
                            hideFocusRing();
                            updateStatusText();
                        });
                        // Keep the region on the repeating request
                        // (applyCommonSettings) so focus/exposure
                        // stay where the user tapped until capture
                        // or the region ages out.
                        refreshPreview();
                    }
                }
            };

    private void hideFocusRing() {
        if (focusRingView != null) {
            focusRingView.setVisibility(View.GONE);
        }
    }

    private Rect cropRegion() {
        // Digital crop relative to the physically open lens: at
        // its native ratio (0.5x ultra-wide, 3x tele) there is no
        // crop at all — full field of view of that lens.
        float factor = currentLensBase > 0f ? zoom / currentLensBase : zoom;
        if (sensorArray == null || factor <= 1.01f) return null;
        int width = (int) (sensorArray.width() / factor);
        int height = (int) (sensorArray.height() / factor);
        int left = sensorArray.left + (sensorArray.width() - width) / 2;
        int top = sensorArray.top + (sensorArray.height() - height) / 2;
        return new Rect(left, top, left + width, top + height);
    }

    private Surface currentPreviewSurface;

    private void startPreview(Surface previewSurface) {
        currentPreviewSurface = previewSurface;
        try {
            session.setRepeatingRequest(
                    previewBuilder(previewSurface).build(),
                    previewCallback, handler);
            runOnUiThread(() -> {
                retryAttempts = 0;
                // Zoom requested while this lens was opening may
                // now belong to a different lens: re-evaluate once
                // instead of leaving the wrong lens open.
                if (!frontFacing && !recording && !capturing) {
                    LensOption target = lensForZoom(zoom);
                    if (target != null && cameraId != null
                            && !target.openId.equals(cameraId)) {
                        setZoom(zoom);
                    }
                }
                shutterButton.setAlpha(1f);
                updateStatusText();
            });
        } catch (Exception e) {
            handleCameraLost("Camera preview failed"
                    + (e.getMessage() == null ? "." : ": " + e.getMessage()),
                    -1);
        }
    }

    /** Re-issue the repeating request (torch/zoom/focus changes).
     *  While recording the request carries both surfaces, so torch
     *  and zoom genuinely apply to the video, not just the label. */
    private void refreshPreview() {
        if (session == null || camera == null || currentPreviewSurface == null) {
            return;
        }
        try {
            session.setRepeatingRequest(
                    previewBuilder(currentPreviewSurface).build(),
                    previewCallback, handler);
        } catch (Exception ignored) {
            // A transient preview refresh failure is not fatal.
        }
    }

    private void closeCamera() {
        generation++; // invalidate in-flight open/session callbacks
        sessionCreatingGeneration = -1;
        focusPending = false;
        mainHandler.removeCallbacks(focusTimeout);
        hideFocusRing();
        // opening stays true while an open is in flight: clearing
        // it let flip/lens-switch start a second concurrent open.
        // The stale callback clears it and honours pendingOpenWanted.
        // A capture interrupted by backgrounding/flip/mode-switch
        // must not leave a dead shutter on return: the in-flight
        // image is discarded by the generation check in savePhoto.
        capturing = false;
        capturingGeneration = -1;
        capturingFileName = null;
        setModeSwitchEnabled(true);
        mainHandler.removeCallbacks(recordingTick);
        mainHandler.removeCallbacks(captureWatchdog);
        try {
            if (recording || startingRecording) stopRecorderQuietly();
            startingRecording = false;
            if (session != null) {
                session.close();
                session = null;
            }
            if (camera != null) {
                camera.close();
                camera = null;
            }
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
            if (recorder != null) {
                recorder.release();
                recorder = null;
            }
            if (recordingSurface != null) {
                recordingSurface.release();
                recordingSurface = null;
            }
            if (currentPreviewSurface != null) {
                currentPreviewSurface.release();
                currentPreviewSurface = null;
            }
        } catch (Exception ignored) {
        }
        if (shutterButton != null && !recording) {
            shutterButton.setAlpha(0.45f);
        }
    }

    // ---------- controls ----------

    private void toggleTorch() {
        if (!cameraKnown) {
            Toast.makeText(this, "Camera is still starting…",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (!hasFlash && frontFacing) {
            // Front cameras have no LED: use the letterbox bars as
            // a screen light at full brightness instead of a dead
            // control. Works for photo and video preview alike.
            screenLight = !screenLight;
            applyScreenLight(screenLight);
            updateControlAvailability();
            return;
        }
        if (!hasFlash) {
            Toast.makeText(this, "This lens has no torch — "
                    + "the main lens does.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        torchOn = !torchOn;
        torchButton.setContentDescription(
                torchOn ? "Torch on" : "Torch off");
        if (torchLabel != null) {
            torchLabel.setText(torchOn ? "Torch on" : "Torch off");
        }
        refreshPreview();
    }

    private void applyScreenLight(boolean on) {
        if (rootFrame != null) {
            rootFrame.setBackgroundColor(on ? Color.WHITE : Color.BLACK);
        }
        android.view.WindowManager.LayoutParams attrs =
                getWindow().getAttributes();
        attrs.screenBrightness = on ? 1f : -1f;
        getWindow().setAttributes(attrs);
    }

    private void flipCamera() {
        if (recording) {
            Toast.makeText(this, "Stop recording to flip camera.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (capturing || startingRecording || pendingWrites > 0) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!cameraKnown) {
            Toast.makeText(this, "Camera is still starting…",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (!hasFrontCamera || !hasBackCamera) {
            Toast.makeText(this, "This device has one camera.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (!frontFacing) savedRearZoom = zoom;
        frontFacing = !frontFacing;
        torchOn = false;
        screenLight = false;
        applyScreenLight(false);
        focusRegion = null;
        sizeFallbackLevel = 0;
        if (torchLabel != null) torchLabel.setText("Torch off");
        if (torchButton != null) {
            torchButton.setContentDescription("Torch off");
        }
        // Restore the rear lens/zoom the user left instead of
        // always resetting to 1x after a front-camera shot.
        zoom = frontFacing ? 1f : savedRearZoom;
        minZoom = 1f;
        forcedCameraId = null;
        if (!frontFacing) {
            LensOption target = lensForZoom(zoom);
            if (target != null) {
                forcedCameraId = target.openId.equals(mainRearId)
                        ? null : target.openId;
                currentLensBase = target.base;
            } else {
                currentLensBase = 1f;
            }
        } else {
            currentLensBase = 1f;
        }
        updateZoomUi();
        rebuildLensPill();
        updateIntentExtras();
        closeCamera();
        statusView.setText(frontFacing
                ? "Switching to front camera…" : "Switching to back camera…");
        openCamera();
    }

    private void setZoom(float wanted) {
        if (capturing) {
            // Pinch/slider during a still capture used to close
            // the camera for a lens switch and discard the shot.
            updateZoomUi();
            return;
        }
        float clamped = Math.max(minZoom, Math.min(maxZoom, wanted));
        if (recording || startingRecording) {
            // No lens switch mid-video: clamp to what the open
            // lens can actually crop/zoom to, so the label never
            // claims 3x while the video shows a 6x digital crop
            // (or an out-of-range crop the HAL rejects).
            float cap = useZoomRatio ? zoomRatioMax
                    : currentLensBase * digitalMaxOpen;
            float floor = useZoomRatio ? zoomRatioMin
                    : currentLensBase;
            clamped = Math.max(floor,
                    Math.min(clamped, Math.max(floor, cap)));
            if (Math.abs(clamped - zoom) < 0.01f) {
                updateZoomUi();
                styleLensSegments();
                return;
            }
            zoom = clamped;
            updateZoomUi();
            styleLensSegments();
            refreshPreview();
            return;
        }
        if (Math.abs(clamped - zoom) < 0.01f && camera != null
                && !opening) {
            // Still verify the open lens matches (post-open
            // re-evaluation calls setZoom(zoom) deliberately).
            LensOption current = frontFacing ? null : lensForZoom(zoom);
            if (current == null || cameraId == null
                    || current.openId.equals(cameraId)) {
                styleLensSegments();
                return;
            }
        }
        zoom = clamped;
        updateZoomUi();
        styleLensSegments();
        updateStatusText();
        if (frontFacing) {
            refreshPreview();
            return;
        }
        LensOption target = lensForZoom(zoom);
        if (target == null) {
            refreshPreview();
            return;
        }
        boolean needsSwitch = cameraId != null
                && !target.openId.equals(cameraId);
        if (needsSwitch && opening) {
            // Lens switch already in flight: just record the
            // wanted zoom. Repeated pinch events previously each
            // closed/reopened the camera, invalidating the
            // previous open so the lens never arrived. startPreview
            // re-evaluates against the final zoom.
            return;
        }
        if (needsSwitch) {
            // Hysteresis around a standalone lens boundary:
            // pinching 3.0 -> 2.9 must not reopen the main lens
            // for a 2.9x digital crop, then reopen tele at 3.0.
            // Stay on the open lens until clearly below it
            // (pill taps to 1x/0.5x still switch immediately).
            boolean switchingDown = target.ratio < currentLensBase;
            if (switchingDown && zoom > currentLensBase * 0.8f
                    && !useZoomRatio) {
                refreshPreview();
                return;
            }
            forcedCameraId = target.openId.equals(mainRearId)
                    ? null : target.openId;
            currentLensBase = target.base;
            focusRegion = null;
            sizeFallbackLevel = 0;
            closeCamera();
            statusView.setText("Switching lens "
                    + formatZoom(target.ratio) + "…");
            openCamera();
            return;
        }
        currentLensBase = target.base;
        refreshPreview();
    }

    private void updateZoomUi() {
        if (zoomBar != null && maxZoom > minZoom) {
            // Log scale: equal travel per doubling, like stock.
            double fraction = Math.log(zoom / minZoom)
                    / Math.log(maxZoom / minZoom);
            zoomBar.setProgress((int) Math.round(
                    Math.max(0, Math.min(1, fraction)) * 100));
        }
        if (zoomLabel != null) {
            zoomLabel.setText(maxZoom > minZoom
                    ? "Zoom " + formatZoom(zoom) : "Zoom n/a");
        }
    }

    private void tapToFocus(float x, float y, int viewWidth, int viewHeight) {
        if (session == null || camera == null || sensorArray == null
                || viewWidth <= 0 || viewHeight <= 0
                || currentPreviewSurface == null || capturing) {
            return;
        }
        if (maxAfRegions <= 0 && maxAeRegions <= 0) {
            Toast.makeText(this,
                    "This lens has fixed focus.", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            float fractionX = Math.max(0f, Math.min(1f, x / viewWidth));
            float fractionY = Math.max(0f, Math.min(1f, y / viewHeight));
            // Map through the current crop/zoom region so taps
            // focus where the user actually tapped at any lens.
            // Portrait preview, landscape sensor (orientation 90
            // rear / 270 front are the phone norm; 0/180 handled
            // for completeness).
            Rect visible = cropRegion();
            if (visible == null) visible = sensorArray;
            float sensorFx;
            float sensorFy;
            if (frontFacing) {
                sensorFx = fractionY;
                sensorFy = fractionX;
            } else if (sensorOrientation == 0) {
                sensorFx = fractionX;
                sensorFy = fractionY;
            } else if (sensorOrientation == 180) {
                sensorFx = 1f - fractionX;
                sensorFy = 1f - fractionY;
            } else if (sensorOrientation == 270) {
                sensorFx = 1f - fractionY;
                sensorFy = fractionX;
            } else { // 90, typical rear
                sensorFx = fractionY;
                sensorFy = 1f - fractionX;
            }
            int centreX = visible.left + (int) (sensorFx * visible.width());
            int centreY = visible.top + (int) (sensorFy * visible.height());
            int half = Math.max(40, sensorArray.width() / 20);
            Rect region = new Rect(
                    Math.max(sensorArray.left, centreX - half),
                    Math.max(sensorArray.top, centreY - half),
                    Math.min(sensorArray.right, centreX + half),
                    Math.min(sensorArray.bottom, centreY + half));
            if (region.width() <= 0 || region.height() <= 0) return;
            focusRegion = new MeteringRectangle(region,
                    MeteringRectangle.METERING_WEIGHT_MAX);
            focusRegionAt = System.currentTimeMillis();
            focusPending = true;
            showFocusRing(x, y);
            CaptureRequest.Builder builder =
                    previewBuilder(currentPreviewSurface);
            // Repeating request carries the regions; a single
            // capture carries the AF trigger edge (a trigger in
            // the repeating request would retrigger every frame).
            // previewCallback completes focus on AF lock, and
            // applyCommonSettings keeps the region for the still.
            // Previously one capture + immediate refreshPreview
            // cancelled AF before it could lock.
            session.setRepeatingRequest(builder.build(),
                    previewCallback, handler);
            if (!recording) {
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                        CaptureRequest.CONTROL_AF_TRIGGER_START);
                session.capture(builder.build(), null, handler);
            }
            mainHandler.removeCallbacks(focusTimeout);
            mainHandler.postDelayed(focusTimeout, 3000);
            if (!recording) statusView.setText("Focusing…");
        } catch (Exception ignored) {
            focusPending = false;
            hideFocusRing();
            // Focus is best-effort; continuous AF remains.
        }
    }

    private void showFocusRing(float x, float y) {
        if (focusRingView == null || previewView == null) return;
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) focusRingView.getLayoutParams();
        int size = Ui.dp(this, 72);
        lp.leftMargin = previewView.getLeft() + (int) x - size / 2;
        lp.topMargin = previewView.getTop() + (int) y - size / 2;
        focusRingView.setLayoutParams(lp);
        focusRingView.setVisibility(View.VISIBLE);
        focusRingView.setAlpha(1f);
    }

    private void flashCaptureFeedback() {
        if (flashView == null) return;
        flashView.setVisibility(View.VISIBLE);
        flashView.setAlpha(0.55f);
        flashView.animate().alpha(0f).setDuration(180)
                .withEndAction(() -> flashView.setVisibility(View.GONE))
                .start();
    }

    // ---------- photo ----------

    private void takePhoto() {
        if (capturing) return;
        if (pendingWrites >= 3) {
            Toast.makeText(this, "Saving previous shots…",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (camera == null || session == null || imageReader == null) {
            // Busy/lost camera: shutter doubles as the retry the
            // status line promises, not a dead button.
            Toast.makeText(this, opening
                    ? "Camera is still starting…"
                    : "Retrying camera…", Toast.LENGTH_SHORT).show();
            if (!opening) openWhenReady();
            return;
        }
        flashCaptureFeedback();
        capturing = true;
        capturingGeneration = generation;
        capturingFileName = fileName;
        capturingLocation = locationSnapshot();
        captureTakenAt = System.currentTimeMillis() / 1000;
        shutterButton.setAlpha(0.45f);
        setModeSwitchEnabled(false);
        statusView.setText("Capturing…");
        mainHandler.postDelayed(captureWatchdog, 12000);
        try {
            CaptureRequest.Builder builder = camera.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(imageReader.getSurface());
            applyCommonSettings(builder);
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation());
            builder.set(CaptureRequest.JPEG_QUALITY,
                    (byte) (!allowModeSwitch ? 98 : 95));
            if (availableNrModes != null && containsMode(availableNrModes,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)) {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE,
                        CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
            }
            if (availableEdgeModes != null && containsMode(availableEdgeModes,
                    CaptureRequest.EDGE_MODE_HIGH_QUALITY)) {
                builder.set(CaptureRequest.EDGE_MODE,
                        CaptureRequest.EDGE_MODE_HIGH_QUALITY);
            }
            Location loc = capturingLocation;
            if (loc != null) {
                // Embed GPS in the original JPEG EXIF as well as
                // the stamp/sidecar, so the file stands alone.
                builder.set(CaptureRequest.JPEG_GPS_LOCATION, loc);
            }
            // No stopRepeating: preview keeps running so the next
            // shot can be framed immediately (stay-in-camera).
            session.capture(builder.build(),
                    new CameraCaptureSession.CaptureCallback() {
                        @Override
                        public void onCaptureCompleted(CameraCaptureSession s,
                                                       CaptureRequest request,
                                                       TotalCaptureResult result) {
                            // The JPEG itself arrives via ImageReader.
                        }

                        @Override
                        public void onCaptureFailed(CameraCaptureSession s,
                                CaptureRequest request,
                                android.hardware.camera2.CaptureFailure failure) {
                            runOnUiThread(() -> resetCapture(
                                    "Photo capture failed — try again."));
                        }
                    }, handler);
        } catch (Exception e) {
            resetCapture("Photo capture failed — try again.");
        }
    }

    /** Capture failed/timed out: stay in the camera, ready to retry,
     *  instead of a dead shutter or a surprise system-camera jump. */
    private void resetCapture(String message) {
        mainHandler.removeCallbacks(captureWatchdog);
        capturing = false;
        capturingGeneration = -1; // a late image is discarded
        if (finished) return;
        shutterButton.setAlpha(
                camera != null && session != null ? 1f : 0.45f);
        setModeSwitchEnabled(true);
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        updateStatusText();
        refreshPreview();
    }

    private int jpegOrientation() {
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        int deviceDegrees;
        switch (rotation) {
            case Surface.ROTATION_90: deviceDegrees = 90; break;
            case Surface.ROTATION_180: deviceDegrees = 180; break;
            case Surface.ROTATION_270: deviceDegrees = 270; break;
            default: deviceDegrees = 0; break;
        }
        if (frontFacing) {
            return (sensorOrientation + deviceDegrees) % 360;
        }
        return (sensorOrientation - deviceDegrees + 360) % 360;
    }

    private void savePhoto(ImageReader reader) {
        Image image = null;
        byte[] bytes;
        String savedName;
        long takenAt;
        try {
            image = reader.acquireNextImage();
            if (image == null) return;
            // A late image from a timed-out/switched capture must
            // not land in the new mode's pending file. Drain any
            // other queued images too, or a full ImageReader
            // (maxImages) rejects every later capture.
            if (capturingGeneration != generation
                    || capturingFileName == null
                    || !capturingFileName.equals(fileName)) {
                image.close();
                image = null;
                drainReader(reader);
                return;
            }
            if (image.getPlanes().length == 0) {
                throw new IllegalStateException("no image");
            }
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            savedName = capturingFileName;
            takenAt = captureTakenAt;
        } catch (Exception e) {
            drainReader(reader);
            runOnUiThread(() -> resetCapture(
                    "Could not save the photo — check storage and try again."));
            return;
        } finally {
            if (image != null) image.close();
        }
        if (bytes.length == 0) {
            runOnUiThread(() -> resetCapture(
                    "Could not save the photo — check storage and try again."));
            return;
        }
        mainHandler.removeCallbacks(captureWatchdog);
        if (!allowModeSwitch) {
            // Document capture: write synchronously, then return
            // for the document screen as before.
            File out = ProjectStore.childFile(
                    ProjectStore.projectDir(this, projectId), savedName);
            try (FileOutputStream stream = new FileOutputStream(out)) {
                stream.write(bytes);
            } catch (Exception e) {
                out.delete();
                runOnUiThread(() -> resetCapture(
                        "Could not save the photo — check storage and try again."));
                return;
            }
            capturing = false;
            runOnUiThread(() -> {
                sessionCount++;
                succeed();
            });
            return;
        }
        // Rapid-fire: the JPEG bytes are copied and the Image is
        // closed, so re-arm the shutter immediately and write the
        // file on a write pool. Previously the camera handler
        // thread wrote + fsync'd a 12MP JPEG while capturing=true,
        // blocking preview callbacks and the next shot. Exit/flip/
        // mode-switch still wait for pendingWrites (see guards).
        // Mint the next pending name BEFORE re-arming the shutter,
        // on this handler thread: minting in a posted UI runnable
        // left a window where a rapid second tap captured into
        // the first shot's name and was then discarded as stale.
        Location loc = capturingLocation;
        mintNextPending(false);
        capturing = false;
        capturingGeneration = -1;
        capturingFileName = null;
        pendingWrites++;
        runOnUiThread(() -> {
            if (!capturing && camera != null && session != null) {
                shutterButton.setAlpha(1f);
                statusView.setText("Saved ✓ · ready for the next shot");
            }
            if (!capturing) setModeSwitchEnabled(true);
            refreshPreview();
        });
        WRITE_POOL.execute(() -> {
            File out = ProjectStore.childFile(
                    ProjectStore.projectDir(this, projectId), savedName);
            boolean written = false;
            try (FileOutputStream stream = new FileOutputStream(out)) {
                stream.write(bytes);
                written = out.length() > 0;
            } catch (Exception ignored) {
            }
            if (!written) {
                out.delete();
                runOnUiThread(() -> {
                    pendingWrites = Math.max(0, pendingWrites - 1);
                    Toast.makeText(this,
                            "Could not save the photo — check storage.",
                            Toast.LENGTH_LONG).show();
                });
                return;
            }
            runOnUiThread(() -> {
                pendingWrites = Math.max(0, pendingWrites - 1);
                onCaptureSaved(savedName, false, takenAt, true, loc);
            });
        });
    }

    private void drainReader(ImageReader reader) {
        try {
            Image extra;
            while ((extra = reader.acquireNextImage()) != null) {
                extra.close();
            }
        } catch (Exception ignored) {
        }
    }

    /** Mint + persist the next pending capture name. */
    private void mintNextPending(boolean isVideo) {
        fileName = uniqueCaptureName(isVideo ? "VID_" : "IMG_",
                isVideo ? ".mp4" : ".jpg");
        getSharedPreferences("pending_capture", MODE_PRIVATE).edit()
                .putString("project_id", projectId)
                .putString("file_name", fileName)
                .putBoolean("is_video", isVideo)
                .putBoolean("is_document", false)
                .putLong("taken_at", System.currentTimeMillis() / 1000)
                .putLong("started_at", System.currentTimeMillis())
                .commit();
        updateIntentExtras();
    }

    // ---------- video ----------

    private void startRecording() {
        if (recording || startingRecording) return;
        if (camera == null || session == null
                || currentPreviewSurface == null) {
            Toast.makeText(this, opening
                    ? "Camera is still starting…"
                    : "Retrying camera…", Toast.LENGTH_SHORT).show();
            if (!opening) openWhenReady();
            return;
        }
        // Guard the async session creation: a second shutter tap
        // previously built a second MediaRecorder over the same
        // file and leaked the first; flip/mode/back also raced it.
        startingRecording = true;
        shutterButton.setAlpha(0.45f);
        statusView.setText("Starting recording…");
        final int gen = generation;
        captureTakenAt = System.currentTimeMillis() / 1000;
        try {
            recorder = new MediaRecorder();
            boolean withAudio = audioGranted();
            if (withAudio) {
                // CAMCORDER tunes mic gain/processing for video
                // (and the mic matching the camera orientation).
                recorder.setAudioSource(
                        MediaRecorder.AudioSource.CAMCORDER);
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setOutputFile(outputFile().getAbsolutePath());
            // Bitrate scaled to the actual frame size (~0.12
            // bits/pixel/frame, clamped): 10Mbps was wasteful at
            // 720p front and thin for detailed 1080p site video.
            long pixels = (long) captureSize.getWidth()
                    * captureSize.getHeight();
            int bitRate = (int) Math.max(4_000_000L,
                    Math.min(17_000_000L, pixels * 30L * 12L / 100L));
            recorder.setVideoEncodingBitRate(bitRate);
            recorder.setVideoFrameRate(30);
            recorder.setVideoSize(captureSize.getWidth(), captureSize.getHeight());
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            if (withAudio) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setAudioEncodingBitRate(128_000);
                recorder.setAudioSamplingRate(48_000);
            }
            recorder.setOrientationHint(jpegOrientation());
            recorder.setMaxDuration(180_000);
            recorder.setOnInfoListener((mr, what, extra) -> {
                if (what == MediaRecorder
                        .MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    runOnUiThread(() -> stopRecordingAndFinish(false));
                }
            });
            recorder.setOnErrorListener((mr, what, extra) ->
                    runOnUiThread(() -> {
                        if (recording) stopRecordingAndFinish(false);
                    }));
            recorder.prepare();
            recordingSurface = recorder.getSurface();
            final Surface recorderSurface = recordingSurface;

            session.close();
            session = null;
            sessionCreatingGeneration = gen;
            List<Surface> surfaces = Arrays.asList(
                    currentPreviewSurface, recorderSurface);
            camera.createCaptureSession(surfaces,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession configured) {
                            if (gen != generation) {
                                configured.close();
                                return;
                            }
                            session = configured;
                            sessionCreatingGeneration = -1;
                            try {
                                CaptureRequest.Builder builder =
                                        camera.createCaptureRequest(
                                                CameraDevice.TEMPLATE_RECORD);
                                builder.addTarget(currentPreviewSurface);
                                builder.addTarget(recorderSurface);
                                applyCommonSettings(builder);
                                session.setRepeatingRequest(builder.build(),
                                        previewCallback, handler);
                                recorder.start();
                                startingRecording = false;
                                recording = true;
                                recordingStartedAt = System.currentTimeMillis();
                                runOnUiThread(() -> {
                                    updateModeUi();
                                    setModeSwitchEnabled(false);
                                    if (flipButton != null) {
                                        flipButton.setAlpha(0.45f);
                                    }
                                    mainHandler.removeCallbacks(recordingTick);
                                    recordingTick.run();
                                });
                            } catch (Exception e) {
                                runOnUiThread(() -> recoverRecordingFailure(
                                        "Video recording failed"
                                                + (e.getMessage() == null ? "."
                                                        : ": " + e.getMessage())));
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession failed) {
                            failed.close();
                            if (sessionCreatingGeneration == gen) {
                                sessionCreatingGeneration = -1;
                            }
                            if (gen == generation) {
                                runOnUiThread(() -> {
                                    // Smaller preview/video combo
                                    // may configure where 1080p +
                                    // 1080p did not.
                                    if (sizeFallbackLevel < 2) {
                                        sizeFallbackLevel++;
                                        startingRecording = false;
                                        closeCamera();
                                        openCamera();
                                        Toast.makeText(
                                                CameraActivity.this,
                                                "Video size reduced — "
                                                        + "tap Record again.",
                                                Toast.LENGTH_LONG).show();
                                    } else {
                                        recoverRecordingFailure(
                                                "Video recording could "
                                                        + "not start.");
                                    }
                                });
                            }
                        }
                    }, handler);
        } catch (Exception e) {
            recoverRecordingFailure("Video recording failed"
                    + (e.getMessage() == null ? "." : ": " + e.getMessage()));
        }
    }

    /** Recording pipeline failed: stay in the camera and reopen
     *  the preview for a retry instead of ejecting to the system
     *  camera app and losing the project framing. */
    private void recoverRecordingFailure(String message) {
        startingRecording = false;
        recording = false;
        mainHandler.removeCallbacks(recordingTick);
        Toast.makeText(this, message + " Try again.",
                Toast.LENGTH_LONG).show();
        setModeSwitchEnabled(true);
        updateModeUi();
        closeCamera();
        openCamera();
    }

    /**
     * Stop recording. Valid video is finalised in the background
     * and the camera stays open (1.4.0), unless exitAfterSave
     * (Back/close) asks to leave once saved. Too-short/corrupt
     * recordings are deleted and the user stays to retry.
     */
    private void stopRecordingAndFinish(boolean exitAfterSave) {
        if (!recording) return;
        mainHandler.removeCallbacks(recordingTick);
        stopRecorderQuietly();
        File out = outputFile();
        String savedName = fileName;
        long takenAt = captureTakenAt;
        if (out.exists() && out.length() > 0
                && PhotoFiles.videoDurationMs(out) > 0) {
            onCaptureSaved(savedName, true, takenAt);
            if (exitAfterSave) {
                cancelFinish();
            } else {
                reopenPreviewAfterRecording();
            }
            return;
        }
        out.delete();
        if (exitAfterSave) {
            cancelFinish();
            return;
        }
        Toast.makeText(this,
                "Recording was too short — nothing saved. Try again.",
                Toast.LENGTH_LONG).show();
        setModeSwitchEnabled(true);
        updateModeUi();
        updateControlAvailability();
        reopenPreviewAfterRecording();
    }

    /**
     * Back to preview on the same open camera/lens after a
     * recording: closing and reopening the whole camera (lens
     * rediscovery included) left a second of black preview and a
     * fresh chance for a busy/lens failure between clips.
     */
    private void reopenPreviewAfterRecording() {
        startingRecording = false;
        try {
            if (session != null) {
                session.close();
                session = null;
            }
            if (recorder != null) {
                recorder.release();
                recorder = null;
            }
            if (recordingSurface != null) {
                recordingSurface.release();
                recordingSurface = null;
            }
        } catch (Exception ignored) {
        }
        if (camera != null && previewView != null
                && previewView.isAvailable()) {
            shutterButton.setAlpha(0.45f);
            createSession(generation);
        } else {
            closeCamera();
            openCamera();
        }
    }

    /**
     * A capture file is safely on disk: stay in the camera, mint
     * the next pending name, update thumbnail/badge/note chip,
     * and finalise (stamp/GPS/hash/upload) in the background.
     * The unfinalised file is recorded in a persistent queue so
     * process death before finalisation recovers it next launch
     * instead of orphaning it.
     */
    private void onCaptureSaved(String savedName, boolean isVideo) {
        onCaptureSaved(savedName, isVideo,
                System.currentTimeMillis() / 1000);
    }

    private void onCaptureSaved(String savedName, boolean isVideo,
                                long takenAt) {
        onCaptureSaved(savedName, isVideo, takenAt, false);
    }

    private void onCaptureSaved(String savedName, boolean isVideo,
                                long takenAt, boolean alreadyMinted) {
        onCaptureSaved(savedName, isVideo, takenAt, alreadyMinted, null);
    }

    private void onCaptureSaved(String savedName, boolean isVideo,
                                long takenAt, boolean alreadyMinted,
                                Location locOverride) {
        sessionCount++;
        lastCaptureName = savedName;
        lastCaptureVideo = isVideo;
        Location loc = locOverride != null
                ? locOverride : locationSnapshot();
        queueForFinalise(savedName, isVideo, takenAt, loc);
        if (!alreadyMinted) {
            // Mint the next pending file so the next shutter press
            // never overwrites this capture. (Rapid-fire photos
            // mint earlier, in savePhoto, to re-arm the shutter.)
            mintNextPending(isVideo);
        }
        updateGalleryThumb(savedName, isVideo);
        if (noteChip != null) noteChip.setVisibility(View.VISIBLE);
        setModeSwitchEnabled(true);
        updateModeUi();
        if (!capturing) {
            statusView.setText("Saved ✓ · ready for the next shot");
        }
        // Resume the repeating preview stopped for still capture.
        if (!isVideo) refreshPreview();
        if (shutterButton != null && camera != null && session != null
                && !isVideo && !capturing) {
            shutterButton.setAlpha(1f);
        }
        finaliseAsync(savedName, isVideo, takenAt, loc);
    }

    private static final Object QUEUE_LOCK = new Object();

    private void queueForFinalise(String name, boolean isVideo,
                                  long takenAt, Location loc) {
      synchronized (QUEUE_LOCK) {
        try {
            org.json.JSONArray queue = new org.json.JSONArray(
                    getSharedPreferences("camera_queue", MODE_PRIVATE)
                            .getString("queue", "[]"));
            JSONObject entry = new JSONObject();
            entry.put("project_id", projectId);
            entry.put("file_name", name);
            entry.put("is_video", isVideo);
            entry.put("taken_at", takenAt);
            if (loc != null) {
                entry.put("latitude", loc.getLatitude());
                entry.put("longitude", loc.getLongitude());
                if (loc.hasAccuracy()) {
                    entry.put("accuracy", (double) loc.getAccuracy());
                }
            }
            queue.put(entry);
            getSharedPreferences("camera_queue", MODE_PRIVATE).edit()
                    .putString("queue", queue.toString()).commit();
        } catch (Exception ignored) {
        }
      }
    }

    private void dequeueFinalised(String name) {
      synchronized (QUEUE_LOCK) {
        try {
            org.json.JSONArray queue = new org.json.JSONArray(
                    getSharedPreferences("camera_queue", MODE_PRIVATE)
                            .getString("queue", "[]"));
            org.json.JSONArray kept = new org.json.JSONArray();
            for (int i = 0; i < queue.length(); i++) {
                JSONObject entry = queue.optJSONObject(i);
                if (entry != null && !name.equals(
                        entry.optString("file_name"))) {
                    kept.put(entry);
                }
            }
            getSharedPreferences("camera_queue", MODE_PRIVATE).edit()
                    .putString("queue", kept.toString()).commit();
        } catch (Exception ignored) {
        }
      }
    }

    private void finaliseAsync(String name, boolean isVideo,
                               long takenAt, Location loc) {
        Context appContext = getApplicationContext();
        FINALISE_POOL.execute(() -> {
            String[] noteTags = sessionNotes.get(name);
            CaptureFinaliser.Result result = CaptureFinaliser.finalise(
                    appContext, projectId, name,
                    noteTags == null ? "" : noteTags[0],
                    noteTags == null ? "" : noteTags[1],
                    takenAt, loc, isVideo);
            if (result.ok) {
                dequeueFinalised(name);
                // Note added while finalising: apply it now.
                String[] late = sessionNotes.get(name);
                if (late != null && noteTags == null) {
                    CaptureFinaliser.updateNoteTags(appContext,
                            projectId, name, late[0], late[1]);
                }
            }
            runOnUiThread(() -> {
                if (!finished && !result.ok) {
                    Toast.makeText(this, result.message,
                            Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    /**
     * Optional note/tags for the last capture, in a dialog over
     * the camera — never a forced prompt that kicks the user out
     * of the camera page (the 1.3.0 behaviour John rejected).
     */
    private void promptSessionNote() {
        if (lastCaptureName == null) return;
        String target = lastCaptureName;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(Ui.dp(this, 8), Ui.dp(this, 8),
                Ui.dp(this, 8), Ui.dp(this, 8));
        android.widget.EditText note =
                new android.widget.EditText(this);
        note.setHint("Note (e.g. Before: old boiler still in)");
        android.widget.EditText tags =
                new android.widget.EditText(this);
        tags.setHint("Tags, comma separated (e.g. before, boiler)");
        form.addView(note);
        form.addView(tags);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Note for last capture")
                .setView(form)
                .setPositiveButton("Save note", (d, w) -> {
                    String noteText = note.getText().toString().trim();
                    String tagsText = tags.getText().toString();
                    sessionNotes.put(target,
                            new String[]{noteText, tagsText});
                    Context appContext = getApplicationContext();
                    // Queued behind finalisation on the same pool,
                    // so by execution the capture is in the project
                    // (or finalisation failed): report honestly
                    // instead of always claiming "Note saved."
                    FINALISE_POOL.execute(() -> {
                        boolean applied = CaptureFinaliser
                                .updateNoteTags(appContext,
                                        projectId, target,
                                        noteText, tagsText);
                        runOnUiThread(() -> Toast.makeText(this,
                                applied ? "Note saved."
                                        : "Note could not be saved — "
                                                + "the capture is still "
                                                + "being recovered.",
                                Toast.LENGTH_SHORT).show());
                    });
                    if (noteChip != null) {
                        noteChip.setVisibility(View.INVISIBLE);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Returns true if the recorder stopped cleanly. */
    private boolean stopRecorderQuietly() {
        boolean ok = false;
        if (recorder != null) {
            try {
                if (recording) {
                    recorder.stop();
                    ok = true;
                }
            } catch (Exception ignored) {
                // Stopping too soon can throw; the file check decides.
            }
            try {
                recorder.reset();
            } catch (Exception ignored) {
            }
        }
        recording = false;
        return ok;
    }

    // ---------- results ----------

    private File outputFile() {
        return ProjectStore.childFile(ProjectStore.projectDir(this, projectId), fileName);
    }

    private void succeed() {
        if (finished) return;
        finished = true;
        mainHandler.removeCallbacks(recordingTick);
        mainHandler.removeCallbacks(captureWatchdog);
        setResult(RESULT_OK, resultIntent());
        finish();
    }

    /**
     * Transient camera failure: retry in place twice before
     * giving up to the system-camera fallback. A HAL hiccup must
     * not eject the user from the camera page.
     */
    private void failOrRetry(String message) {
        if (finished) return;
        startingRecording = false;
        if (dropFailedLens(message)) return;
        if (retryAttempts < 2 && resumed
                && checkSelfPermission(Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED) {
            retryAttempts++;
            runOnUiThread(() -> {
                statusView.setText(message + " Retrying…");
                closeCamera();
                mainHandler.postDelayed(() -> {
                    if (resumed && !finished) openCamera();
                }, 600);
            });
            return;
        }
        fail(message);
    }

    /** Finish with an error flag so MainActivity uses the system camera. */
    private void fail(String message) {
        if (finished) return;
        finished = true;
        mainHandler.removeCallbacks(recordingTick);
        mainHandler.removeCallbacks(captureWatchdog);
        Intent result = resultIntent();
        result.putExtra(EXTRA_CAMERA_ERROR, message);
        setResult(RESULT_CANCELED, result);
        runOnUiThread(() -> {
            Toast.makeText(this, message + " Opening the system camera…",
                    Toast.LENGTH_LONG).show();
            finish();
        });
    }

    // ---------- preview layout (full FOV, letterboxed) ----------

    /**
     * Size the preview (and grid) to the capture aspect ratio,
     * fitted inside the screen and centred — never fill-cropped.
     * 1.3.0 used ScaleToFit.FILL + a max() post-scale, which
     * zoomed the 4:3 preview to fill a tall phone screen and cut
     * the field of view versus the stock camera. Letterbox bars
     * top/bottom are the honest full-FOV view; controls overlay
     * the bottom bar.
     */
    private void layoutPreview() {
        if (rootFrame == null || previewView == null) return;
        int frameW = rootFrame.getWidth();
        int frameH = rootFrame.getHeight();
        if (frameW <= 0 || frameH <= 0) return;
        // Displayed preview aspect: buffer is landscape, activity
        // is portrait, so width/height swap.
        double aspect = (double) previewSize.getHeight()
                / previewSize.getWidth();
        int topInset = topBarView != null && topBarView.getHeight() > 0
                ? topBarView.getHeight() : Ui.dp(this, 72);
        int bottomInset = controlsView != null
                && controlsView.getHeight() > 0
                ? controlsView.getHeight() : Ui.dp(this, 270);
        int availH = Math.max(Ui.dp(this, 200),
                frameH - topInset - bottomInset);
        int width = frameW;
        int height = (int) Math.round(width / aspect);
        if (height > availH) {
            height = availH;
            width = (int) Math.round(height * aspect);
        }
        int topMargin = topInset + Math.max(0, (availH - height) / 2);
        for (View view : new View[]{previewView, gridView}) {
            if (view == null) continue;
            FrameLayout.LayoutParams lp =
                    (FrameLayout.LayoutParams) view.getLayoutParams();
            if (lp.width != width || lp.height != height
                    || lp.topMargin != topMargin) {
                lp.width = width;
                lp.height = height;
                lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                lp.topMargin = topMargin;
                view.setLayoutParams(lp);
            }
        }
        previewView.setTransform(new Matrix());
    }

    private void configureTransform(int viewWidth, int viewHeight) {
        layoutPreview();
    }
}
