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
import android.view.KeyEvent;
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
 * Camera redesign (1.8.0 "Lens"), highly inspired by the
 * CompanyCam camera patterns found in the 2026-12-21 REA
 * investigation (clean-room: layout/UX patterns only, no code,
 * assets, icons or text copied): full-width preview with minimal
 * floating chrome on gradient scrims (no bottom sheet), canonical
 * capture row (session tray thumbnail left, big ring shutter
 * centre, flip right, Done pill when the session has captures),
 * Photo/Video/Scan/Walkthrough mode pills above the shutter,
 * small lens circles, header close/project/flash/grid/options,
 * captures land in a session tray with bulk tag/delete and a
 * Done summary instead of a forced per-shot review, flash
 * off/on/auto/torch cycle, 4:3/16:9 aspect, volume-key shutter,
 * voice-note dictation after capture when armed.
 *
 * Stay-in-camera (1.4.0): each capture is finalised in the
 * background (stamp/GPS/hash/upload via CaptureFinaliser) and the
 * camera stays open for the next shot, like CompanyCam/stock
 * camera. Only explicit close/back/gallery exits; document
 * captures still return immediately for the document screen.
 * Preview fills the screen width at the capture aspect ratio
 * (full sensor field of view, no fill-crop; see layoutPreview),
 * and rear lens pills (0.5x/1x/3x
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
    /** Result: the capture is a document scan for DocumentActivity. */
    static final String EXTRA_DOCUMENT = "document";
    private static final int REQ_VOICE_NOTE = 42;
    private static final String EXTRA_FRONT_FACING = "front_facing";

    private static final int REQ_PERMISSIONS = 41;

    private String projectId;
    private volatile String fileName;
    private boolean videoMode;
    private boolean allowModeSwitch;

    private TextureView previewView;
    private GridView gridView;
    private TextView statusView;
    private FrameLayout shutterButton;
    private View shutterInner;
    private ImageButton torchButton; // flash cycle (off/on/auto/torch)
    private ImageButton flipButton;
    private ImageButton gridButton;
    private TextView zoomPill;
    private TextView photoSegment;
    private TextView videoSegment;
    private TextView scanSegment;
    private TextView walkSegment;
    private LinearLayout modePillView;
    private TextView stampChip;
    private TextView projectChip;
    private Button doneButton;
    private Button voiceChip;
    private boolean gpsStamp;
    private FrameLayout rootFrame;
    private LinearLayout controlsView;
    private android.widget.ImageView galleryThumb;
    private TextView galleryBadge;
    private Button noteChip;
    /** Scan mode: next capture goes to the document screen. */
    private boolean scanMode;
    /** Flash cycle: 0 off, 1 on, 2 auto, 3 torch (persisted). */
    private int flashMode;
    private boolean aspect169;
    private boolean voiceNoteArmed;
    private int[] availableAeModes;
    private int topInsetPx;
    private int bottomInsetPx;
    /** This session's captures: {projectId, fileName, "1"=video}. */
    private final List<String[]> sessionCaptures = new ArrayList<>();
    private LinearLayout lensPillView;
    private final List<TextView> lensSegments = new ArrayList<>();
    private int sessionCount;
    private String lastCaptureName;
    private String lastCaptureProjectId;
    /** A document scan was actually captured (not just scan mode). */
    private boolean scanCaptured;
    private String scanFileName;
    /** Done pressed: merge/finish in flight, camera is closed
     *  for business (no shutter/mode/exit/repeat Done). */
    private boolean finishing;
    /** Armed voice note identity + single-flight guard. */
    private String pendingVoiceProjectId;
    private String pendingVoiceName;
    private boolean voiceNoteInFlight;
    private boolean walkthroughCreating;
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
    /** User turned the front screen light off: a camera reopen
     *  must not relight it from the rear flash preference. */
    private boolean screenLightSuppressed;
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
                    "● Recording %d:%02d / 3:00%s",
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
        flashMode = AppSettings.cameraFlashMode(this);
        aspect169 = AppSettings.cameraAspect169(this);
        torchOn = flashMode == 3;
        if (videoMode && (flashMode == 1 || flashMode == 2)) {
            // Flash-on/auto cannot fire for video; torch is the
            // honest video equivalent.
            flashMode = 3;
            torchOn = true;
        }
        if (savedInstanceState != null) {
            frontFacing = savedInstanceState.getBoolean(
                    EXTRA_FRONT_FACING, frontFacing);
            zoom = savedInstanceState.getFloat("zoom", zoom);
            flashMode = savedInstanceState.getInt("flash_mode", flashMode);
            torchOn = flashMode == 3;
            scanMode = savedInstanceState.getBoolean("scan_mode", scanMode);
            voiceNoteArmed = savedInstanceState.getBoolean(
                    "voice_armed", voiceNoteArmed);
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
        outState.putInt("flash_mode", flashMode);
        outState.putBoolean("scan_mode", scanMode);
        outState.putBoolean("voice_armed", voiceNoteArmed);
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
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_VOICE_NOTE) return;
        String spoken = null;
        if (resultCode == RESULT_OK && data != null) {
            java.util.ArrayList<String> results = data
                    .getStringArrayListExtra(
                            android.speech.RecognizerIntent.EXTRA_RESULTS);
            if (results != null && !results.isEmpty()) {
                spoken = results.get(0);
            }
        }
        String voicePid = pendingVoiceProjectId;
        String voiceName = pendingVoiceName;
        pendingVoiceProjectId = null;
        pendingVoiceName = null;
        voiceNoteInFlight = false;
        if (spoken != null && !spoken.trim().isEmpty()
                && voicePid != null && voiceName != null) {
            // The capture the dictation was armed for, even if
            // the project switched while the recogniser was up.
            applyDictatedNote(voicePid, voiceName, spoken.trim());
        } else if (resultCode != RESULT_CANCELED && !finished) {
            Toast.makeText(this, "No voice note heard.",
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** Append a dictated note to a capture (queued behind its
     *  finalisation on the same pool, so the capture exists). */
    private void applyDictatedNote(String pid, String name,
                                   String spoken) {
        Context appContext = getApplicationContext();
        FINALISE_POOL.execute(() -> {
            boolean applied = false;
            JSONObject updated = null;
            synchronized (ProjectStore.LOCK) {
                JSONObject project = ProjectStore.load(appContext, pid);
                org.json.JSONArray captures = project == null ? null
                        : project.optJSONArray("captures");
                if (captures != null) {
                    for (int i = 0; i < captures.length(); i++) {
                        JSONObject c = captures.optJSONObject(i);
                        if (c != null && name.equals(
                                c.optString("file_name"))) {
                            String existing = c.optString("note").trim();
                            try {
                                c.put("note", existing.isEmpty()
                                        ? spoken
                                        : existing + " " + spoken);
                                ProjectStore.save(appContext, project);
                                updated = c;
                                applied = true;
                                try {
                                    ProjectStore.writeSidecar(
                                            appContext, pid, c);
                                } catch (Exception sidecarFailed) {
                                    // project.json committed.
                                }
                            } catch (Exception ignored) {
                            }
                            break;
                        }
                    }
                }
            }
            if (updated != null) {
                // Sidecar changed: re-queue auto-upload so the
                // server copy gets the note too.
                ProjectStore.maybeAutoUpload(appContext, pid, updated);
            }
            final boolean ok = applied;
            runOnUiThread(() -> {
                if (!finished) {
                    Toast.makeText(this,
                            ok ? "Voice note saved."
                                    : "Voice note could not be saved yet.",
                            Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    /**
     * Volume-key shutter (default on, options toggle): either
     * volume key captures / starts / stops, like stock cameras
     * and the CompanyCam volumeButtonCapture pattern. Consumed
     * so the volume UI does not cover the preview.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
                && AppSettings.cameraVolumeCapture(this)
                && event.getRepeatCount() == 0
                && hasWindowFocus()) {
            if (videoMode) {
                if (recording) stopRecordingAndFinish(false);
                else startRecording();
            } else {
                takePhoto();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
                && AppSettings.cameraVolumeCapture(this)) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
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
        if (finishing) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        } else if (recording) {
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
        if (finishing) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        } else if (recording) {
            stopRecordingAndFinish(true);
        } else if (capturing || startingRecording || pendingWrites > 0) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
        } else {
            cancelFinish();
        }
    }

    // ---------- UI ----------

    /**
     * 1.8.0 layout: full-width preview, floating chrome on
     * gradient scrims, no panel stack. Top: close / project pill
     * (tap = switch project) / flash / grid / options. Bottom:
     * lens circles (only when >1 lens), mode pills, canonical
     * capture row (tray thumbnail left, big shutter centre, flip
     * right, Done pill above flip when the session has captures).
     * Nothing reserves blank rows: hidden controls are GONE and
     * the preview size never depends on the chrome.
     */
    private void buildUi() {
        FrameLayout frame = new FrameLayout(this);
        rootFrame = frame;
        frame.setBackgroundColor(Color.BLACK);
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            topInsetPx = insets.getSystemWindowInsetTop();
            bottomInsetPx = insets.getSystemWindowInsetBottom();
            if (topBarView != null) {
                topBarView.setPadding(Ui.dp(this, 12),
                        Ui.dp(this, 8) + topInsetPx,
                        Ui.dp(this, 12), Ui.dp(this, 4));
            }
            if (controlsView != null) {
                controlsView.setPadding(Ui.dp(this, 16), Ui.dp(this, 4),
                        Ui.dp(this, 16),
                        Ui.dp(this, 14) + bottomInsetPx);
            }
            return insets;
        });

        previewView = new TextureView(this);
        previewView.setContentDescription(videoMode
                ? "Video camera preview. Tap to focus, pinch to zoom, "
                        + "swipe sideways to switch mode."
                : "Camera preview. Tap to focus, pinch to zoom, "
                        + "swipe sideways to switch mode.");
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
                    float dx = event.getX() - touchDownX;
                    float dy = event.getY() - touchDownY;
                    if (!scaledDuringTouch
                            && !scaleDetector.isInProgress()
                            && Math.abs(dx) > Ui.dp(this, 72)
                            && Math.abs(dx) > 2 * Math.abs(dy)) {
                        // Sideways swipe switches mode, like a
                        // stock camera mode picker.
                        cycleMode(dx < 0 ? 1 : -1);
                    } else if (!scaledDuringTouch
                            && !scaleDetector.isInProgress()
                            && Math.hypot(dx, dy) < Ui.dp(this, 24)) {
                        // A pinch ends with ACTION_UP too: without
                        // the scaled/movement checks every pinch
                        // finished by refocusing wherever the last
                        // finger lifted.
                        tapToFocus(event.getX(), event.getY(),
                                view.getWidth(), view.getHeight());
                    }
                    break;
                default:
                    break;
            }
            return true;
        });

        // Dark system bars over the preview.
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        getWindow().getDecorView().setSystemUiVisibility(
                getWindow().getDecorView().getSystemUiVisibility()
                        & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        // Gradient scrims so white chrome stays readable over a
        // bright scene without a solid panel stealing preview.
        frame.addView(scrim(true), scrimParams(true, 132));
        frame.addView(scrim(false), scrimParams(false, 300));

        // ---- top bar: close / project / flash / grid / options
        LinearLayout topBar = new LinearLayout(this);
        topBarView = topBar;
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(Ui.dp(this, 12), Ui.dp(this, 8),
                Ui.dp(this, 12), Ui.dp(this, 4));
        topBar.addView(iconButton(R.drawable.ic_cam_close,
                "Close camera, back to project", v -> exitToGallery()));
        JSONObject project = ProjectStore.load(this, projectId);
        projectChip = new TextView(this);
        projectChip.setTextSize(15);
        projectChip.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        projectChip.setTextColor(Ui.NAVY);
        projectChip.setSingleLine(true);
        projectChip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        projectChip.setGravity(Gravity.CENTER);
        projectChip.setBackground(ripplePill(Color.WHITE));
        projectChip.setPadding(Ui.dp(this, 16), Ui.dp(this, 10),
                Ui.dp(this, 16), Ui.dp(this, 10));
        projectChip.setMinHeight(Ui.dp(this, 48));
        projectChip.setClickable(true);
        projectChip.setFocusable(true);
        Ui.asButton(projectChip);
        projectChip.setOnClickListener(v -> showProjectPicker());
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        chipLp.setMargins(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0);
        topBar.addView(projectChip, chipLp);
        updateProjectChip(project);
        torchButton = iconButton(flashIcon(),
                "Flash off. Tap to change flash mode.",
                v -> cycleFlash());
        torchButton.setAlpha(0.45f); // dim until flash known
        topBar.addView(torchButton);
        gridButton = iconButton(R.drawable.ic_cam_grid,
                "Grid overlay", v -> toggleGrid());
        topBar.addView(gridButton);
        topBar.addView(iconButton(R.drawable.ic_cam_options,
                "Camera options", v -> showCameraOptions()));
        FrameLayout.LayoutParams topParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        topParams.gravity = Gravity.TOP;
        frame.addView(topBar, topParams);

        // Tiny stamp indicator under the top bar (tap = options,
        // where the stamp toggle lives).
        gpsStamp = AppSettings.stampFormat(this).contains("gps");
        stampChip = new TextView(this);
        stampChip.setTextSize(12);
        stampChip.setTextColor(Color.WHITE);
        stampChip.setBackground(Ui.rounded(this,
                Color.argb(110, 0, 0, 0), 14));
        stampChip.setPadding(Ui.dp(this, 10), Ui.dp(this, 5),
                Ui.dp(this, 10), Ui.dp(this, 5));
        stampChip.setClickable(true);
        stampChip.setFocusable(true);
        Ui.asButton(stampChip);
        stampChip.setOnClickListener(v -> showCameraOptions());
        FrameLayout.LayoutParams stampLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        stampLp.gravity = Gravity.TOP | Gravity.START;
        stampLp.setMargins(Ui.dp(this, 16), Ui.dp(this, 64), 0, 0);
        frame.addView(stampChip, stampLp);

        // Status / recording pill, centred under the top bar.
        statusView = Ui.text(this, "", 14, Color.WHITE);
        statusView.setGravity(Gravity.CENTER);
        statusView.setSingleLine(true);
        statusView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        statusView.setBackground(Ui.rounded(this,
                Color.argb(110, 0, 0, 0), 16));
        statusView.setPadding(Ui.dp(this, 14), Ui.dp(this, 6),
                Ui.dp(this, 14), Ui.dp(this, 6));
        // No live region: the recording timer updates twice a
        // second and would spam TalkBack. Recording start/stop
        // and saves announce once via announceForAccessibility.
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        statusLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        statusLp.setMargins(Ui.dp(this, 104), Ui.dp(this, 64),
                Ui.dp(this, 104), 0);
        frame.addView(statusView, statusLp);

        // Zoom indicator pill: only while pinching / just after.
        zoomPill = Ui.text(this, "", 14, Color.WHITE);
        zoomPill.setGravity(Gravity.CENTER);
        zoomPill.setBackground(Ui.rounded(this,
                Color.argb(140, 0, 0, 0), 16));
        zoomPill.setPadding(Ui.dp(this, 14), Ui.dp(this, 6),
                Ui.dp(this, 14), Ui.dp(this, 6));
        zoomPill.setVisibility(View.GONE);
        zoomPill.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams zoomLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        zoomLp.gravity = Gravity.CENTER;
        frame.addView(zoomPill, zoomLp);

        // ---- bottom chrome (transparent, floats on the scrim)
        LinearLayout controls = new LinearLayout(this);
        controlsView = controls;
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(Ui.dp(this, 16), Ui.dp(this, 4),
                Ui.dp(this, 16), Ui.dp(this, 14));

        // Post-capture chips: note + voice-note toggle. No
        // reserved row — GONE until relevant, overlay only.
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER);
        noteChip = chipButton("Add note", R.drawable.ic_cam_note,
                v -> promptSessionNote());
        noteChip.setVisibility(View.GONE);
        chips.addView(noteChip);
        voiceChip = chipButton("Voice note", R.drawable.ic_cam_mic,
                v -> toggleVoiceNote());
        LinearLayout.LayoutParams voiceLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        voiceLp.setMargins(Ui.dp(this, 8), 0, 0, 0);
        voiceChip.setLayoutParams(voiceLp);
        chips.addView(voiceChip);
        controls.addView(chips);
        styleVoiceChip();

        controls.addView(lensPill());
        controls.addView(modePill());

        // Canonical capture row: tray left, shutter centre,
        // flip right, Done pill above flip.
        FrameLayout row = new FrameLayout(this);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Ui.dp(this, 118)));
        FrameLayout tray = trayThumb(project);
        FrameLayout.LayoutParams trayLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 64), Ui.dp(this, 64));
        trayLp.gravity = Gravity.BOTTOM | Gravity.START;
        trayLp.bottomMargin = Ui.dp(this, 8);
        row.addView(tray, trayLp);

        shutterButton = new FrameLayout(this);
        shutterButton.setClickable(true);
        shutterButton.setFocusable(true);
        Ui.asButton(shutterButton);
        shutterButton.setBackground(Ui.oval(Color.TRANSPARENT,
                Color.WHITE, Ui.dp(this, 5)));
        shutterButton.setAlpha(0.45f); // dim until preview live
        shutterInner = new View(this);
        shutterInner.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        shutterButton.addView(shutterInner);
        shutterButton.setOnClickListener(v -> {
            v.performHapticFeedback(
                    android.view.HapticFeedbackConstants.KEYBOARD_TAP);
            v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(70)
                    .withEndAction(() -> v.animate().scaleX(1f)
                            .scaleY(1f).setDuration(120).start())
                    .start();
            if (videoMode) {
                if (recording) stopRecordingAndFinish(false);
                else startRecording();
            } else {
                takePhoto();
            }
        });
        FrameLayout.LayoutParams shutterLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 80), Ui.dp(this, 80));
        shutterLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        row.addView(shutterButton, shutterLp);

        flipButton = iconButton(R.drawable.ic_cam_flip,
                "Flip camera", v -> flipCamera());
        flipButton.setAlpha(0.45f); // dim until cameras known
        FrameLayout.LayoutParams flipLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 52), Ui.dp(this, 52));
        flipLp.gravity = Gravity.BOTTOM | Gravity.END;
        flipLp.bottomMargin = Ui.dp(this, 6);
        row.addView(flipButton, flipLp);

        doneButton = chipButton("Done", R.drawable.ic_cam_check,
                v -> showDoneFlow());
        doneButton.setVisibility(View.GONE);
        FrameLayout.LayoutParams doneLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Ui.dp(this, 48));
        doneLp.gravity = Gravity.TOP | Gravity.END;
        row.addView(doneButton, doneLp);
        controls.addView(row);

        FrameLayout.LayoutParams controlsParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        controlsParams.gravity = Gravity.BOTTOM;
        frame.addView(controls, controlsParams);
        setContentView(frame);
        updateModeUi();
        updateFlashUi();
        updateGridUi();
    }

    /** Black-to-transparent gradient scrim (top or bottom). */
    private View scrim(boolean top) {
        View view = new View(this);
        android.graphics.drawable.GradientDrawable gradient =
                new android.graphics.drawable.GradientDrawable(
                        top ? android.graphics.drawable.GradientDrawable
                                .Orientation.TOP_BOTTOM
                                : android.graphics.drawable.GradientDrawable
                                .Orientation.BOTTOM_TOP,
                        new int[]{Color.argb(150, 0, 0, 0),
                                Color.TRANSPARENT});
        view.setBackground(gradient);
        view.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    private FrameLayout.LayoutParams scrimParams(boolean top, int heightDp) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, heightDp));
        lp.gravity = top ? Gravity.TOP : Gravity.BOTTOM;
        return lp;
    }

    /** Ripple-clipped pill background for floating white chips. */
    private android.graphics.drawable.Drawable ripplePill(int fill) {
        android.graphics.drawable.GradientDrawable content =
                Ui.rounded(this, fill, 24);
        android.graphics.drawable.GradientDrawable mask =
                Ui.rounded(this, Color.WHITE, 24);
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(
                        Color.argb(60, 0x09, 0x67, 0xD2)),
                content, mask);
    }

    /** 48dp translucent circle icon button with ripple. */
    private ImageButton iconButton(int iconRes, String description,
                                   View.OnClickListener onClick) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(iconRes);
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setPadding(Ui.dp(this, 11), Ui.dp(this, 11),
                Ui.dp(this, 11), Ui.dp(this, 11));
        android.graphics.drawable.GradientDrawable content = Ui.oval(
                Color.argb(90, 0, 0, 0), Color.TRANSPARENT, 0);
        android.graphics.drawable.GradientDrawable mask = Ui.oval(
                Color.WHITE, Color.TRANSPARENT, 0);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(
                        Color.argb(90, 0xFF, 0xFF, 0xFF)),
                content, mask));
        button.setContentDescription(description);
        button.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                Ui.dp(this, 48), Ui.dp(this, 48));
        lp.setMargins(Ui.dp(this, 2), 0, Ui.dp(this, 2), 0);
        button.setLayoutParams(lp);
        return button;
    }

    /** White pill chip button (Done / note / voice) with an
     *  original outline icon, tinted to the chip text colour. */
    private Button chipButton(String label, int iconRes,
                              View.OnClickListener onClick) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        button.setTextColor(Ui.NAVY);
        button.setBackground(ripplePill(Color.WHITE));
        button.setMinHeight(Ui.dp(this, 48));
        button.setMinimumHeight(Ui.dp(this, 48));
        button.setPadding(Ui.dp(this, 20), Ui.dp(this, 8),
                Ui.dp(this, 20), Ui.dp(this, 8));
        button.setContentDescription(label);
        button.setOnClickListener(onClick);
        android.graphics.drawable.Drawable icon =
                getDrawable(iconRes);
        if (icon != null) {
            icon = icon.mutate();
            icon.setTint(Ui.NAVY);
            int size = Ui.dp(this, 20);
            icon.setBounds(0, 0, size, size);
            button.setCompoundDrawables(icon, null, null, null);
            button.setCompoundDrawablePadding(Ui.dp(this, 6));
        }
        return button;
    }

    private void updateProjectChip(JSONObject project) {
        if (projectChip == null) return;
        String name = project == null ? ""
                : project.optString("name").trim();
        if (name.isEmpty()) name = "SiteCam camera";
        projectChip.setText(name);
        projectChip.setContentDescription("Capturing into project "
                + name + ". Tap to switch project.");
    }

    private void toggleGrid() {
        boolean show = gridView.getVisibility() != View.VISIBLE;
        gridView.setVisibility(show ? View.VISIBLE : View.GONE);
        AppSettings.setCameraGrid(this, show);
        updateGridUi();
    }

    private void updateGridUi() {
        if (gridButton == null) return;
        boolean on = gridView != null
                && gridView.getVisibility() == View.VISIBLE;
        gridButton.setSelected(on);
        gridButton.setAlpha(on ? 1f : 0.65f);
        gridButton.setContentDescription(on
                ? "Grid overlay on. Tap to hide grid."
                : "Grid overlay off. Tap to show grid.");
    }

    /**
     * Session tray thumbnail, bottom-left: latest capture (or the
     * project's latest before the first shot), 56dp rounded and
     * clipped inside a 64dp target, session count badge. Tap
     * opens the session tray — captures accumulate there instead
     * of a forced per-shot review.
     */
    private FrameLayout trayThumb(JSONObject project) {
        FrameLayout thumbFrame = new FrameLayout(this);
        galleryThumb = new ImageView(this);
        galleryThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        galleryThumb.setBackground(Ui.rounded(this,
                Color.argb(90, 0, 0, 0), 12, Color.WHITE, 2));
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
        galleryThumb.setImageResource(R.drawable.ic_cam_gallery);
        galleryThumb.setPadding(Ui.dp(this, 14), Ui.dp(this, 14),
                Ui.dp(this, 14), Ui.dp(this, 14));
        galleryThumb.setContentDescription(
                "Session tray. Tap to review this session's captures.");
        galleryThumb.setClickable(true);
        galleryThumb.setFocusable(true);
        Ui.asButton(galleryThumb);
        galleryThumb.setOnClickListener(v -> showTray());
        FrameLayout.LayoutParams thumbLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 56), Ui.dp(this, 56));
        thumbLp.gravity = Gravity.CENTER;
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
        loadLatestThumb(project);
        return thumbFrame;
    }

    /** Show the project's latest capture in the tray thumbnail. */
    private void loadLatestThumb(JSONObject project) {
        if (galleryThumb == null) return;
        org.json.JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures != null && captures.length() > 0) {
            JSONObject latest = captures.optJSONObject(captures.length() - 1);
            if (latest != null) {
                boolean isVideo = "video".equals(latest.optString("kind"))
                        || latest.optString("file_name")
                                .toLowerCase(java.util.Locale.US).endsWith(".mp4");
                galleryThumb.setPadding(0, 0, 0, 0);
                ThumbCache.loadInto(galleryThumb,
                        ProjectStore.displayFile(this, projectId, latest),
                        168, isVideo);
                return;
            }
        }
        galleryThumb.setPadding(Ui.dp(this, 14), Ui.dp(this, 14),
                Ui.dp(this, 14), Ui.dp(this, 14));
        galleryThumb.setImageResource(R.drawable.ic_cam_gallery);
    }

    /** Refresh thumbnail + session badge + Done after a capture. */
    private void updateGalleryThumb(String pid, String fileName,
                                    boolean isVideo) {
        if (galleryThumb != null) {
            galleryThumb.setPadding(0, 0, 0, 0);
            ThumbCache.loadInto(galleryThumb,
                    ProjectStore.childFile(
                            ProjectStore.projectDir(this, pid),
                            fileName),
                    168, isVideo);
            // Pop-in so the new capture landing in the tray is
            // visible without leaving the camera.
            galleryThumb.setScaleX(0.6f);
            galleryThumb.setScaleY(0.6f);
            galleryThumb.animate().scaleX(1f).scaleY(1f)
                    .setDuration(220).start();
        }
        updateSessionUi();
    }

    /** Badge, Done pill and tray description follow the session. */
    private void updateSessionUi() {
        if (galleryBadge != null) {
            galleryBadge.setText(String.valueOf(sessionCount));
            galleryBadge.setVisibility(
                    sessionCount > 0 ? View.VISIBLE : View.GONE);
            galleryBadge.setContentDescription(sessionCount
                    + " captured this session");
        }
        if (doneButton != null) {
            doneButton.setVisibility(sessionCount > 0 && !recording
                    ? View.VISIBLE : View.GONE);
            doneButton.setText("Done (" + sessionCount + ")");
            doneButton.setContentDescription("Done. "
                    + sessionCount + " capture"
                    + (sessionCount == 1 ? "" : "s")
                    + " saved this session. Tap to finish.");
        }
        if (galleryThumb != null) {
            galleryThumb.setContentDescription(sessionCount > 0
                    ? "Session tray, " + sessionCount
                            + " capture" + (sessionCount == 1 ? "" : "s")
                            + ". Tap to review, tag or delete."
                    : "Session tray. Tap to review this session's "
                            + "captures.");
        }
    }

    /** Shutter disc, pill selection, preview description, status. */
    private void updateModeUi() {
        if (shutterButton == null) return;
        int red = Color.rgb(0xD9, 0x2B, 0x2B);
        FrameLayout.LayoutParams innerLp;
        if (recording) {
            // Red rounded square = stop, inside the white ring.
            innerLp = new FrameLayout.LayoutParams(
                    Ui.dp(this, 34), Ui.dp(this, 34));
            shutterInner.setBackground(Ui.rounded(this, red, 8));
            shutterButton.setContentDescription("Stop recording");
        } else if (videoMode) {
            innerLp = new FrameLayout.LayoutParams(
                    Ui.dp(this, 62), Ui.dp(this, 62));
            shutterInner.setBackground(Ui.oval(red, red, 0));
            shutterButton.setContentDescription("Start recording video");
        } else {
            innerLp = new FrameLayout.LayoutParams(
                    Ui.dp(this, 62), Ui.dp(this, 62));
            shutterInner.setBackground(Ui.oval(Color.WHITE,
                    Color.WHITE, 0));
            shutterButton.setContentDescription(scanMode
                    ? "Capture document scan" : "Capture photo");
        }
        innerLp.gravity = Gravity.CENTER;
        shutterInner.setLayoutParams(innerLp);
        if (photoSegment != null) {
            styleSegment(photoSegment, !videoMode && !scanMode);
        }
        if (videoSegment != null) styleSegment(videoSegment, videoMode);
        if (scanSegment != null) styleSegment(scanSegment, scanMode);
        if (walkSegment != null) styleSegment(walkSegment, false);
        if (previewView != null) {
            previewView.setContentDescription(videoMode
                    ? "Video camera preview. Tap to focus, pinch to zoom, "
                            + "swipe sideways to switch mode."
                    : scanMode
                    ? "Document scan preview. Tap to focus, pinch to zoom."
                    : "Camera preview. Tap to focus, pinch to zoom, "
                            + "swipe sideways to switch mode.");
        }
        if (voiceChip != null) {
            voiceChip.setVisibility(videoMode ? View.GONE : View.VISIBLE);
        }
        updateSessionUi();
        updateStatusText();
    }

    private void updateStatusText() {
        if (statusView == null || recording) return;
        String mode = scanMode ? "Scan"
                : !allowModeSwitch ? "Document photo"
                : videoMode ? "Video" : "Photo";
        String silent = videoMode && !audioGranted()
                ? " · no sound (mic off)" : "";
        statusView.setText(mode
                + (frontFacing ? " · front"
                        : " · " + formatZoom(zoom))
                + (sessionCount > 0
                        ? " · " + sessionCount + " saved" : "")
                + silent);
        if (stampChip != null) {
            boolean stampOn = AppSettings.stampEnabled(this);
            stampChip.setText(!stampOn ? "Stamp off"
                    : videoMode
                    ? (gpsStamp ? "GPS tagged" : "Time tagged")
                    : (gpsStamp ? "GPS stamp" : "Time stamp"));
            stampChip.setContentDescription(!stampOn
                    ? "Photo stamp is off. Tap for camera options."
                    : videoMode
                    ? "Videos are tagged with date and time"
                            + (gpsStamp ? " and GPS" : "")
                            + " in their metadata. Tap for options."
                    : "Captures are stamped with date and time"
                            + (gpsStamp ? " and GPS" : "")
                            + ". Tap for options.");
        }
    }

    private void setModeSwitchEnabled(boolean enabled) {
        // Dimmed while recording/capturing; taps still land so the
        // click handler can explain instead of feeling dead.
        if (modePillView != null) modePillView.setAlpha(enabled ? 1f : 0.45f);
    }

    /**
     * Lens selector circles (0.5× ultra-wide | 1× main | 3× tele)
     * above the mode pills. GONE when there is only one lens or
     * the front camera is open — no reserved blank row, and the
     * preview size never depends on it.
     */
    private LinearLayout lensPill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.setMargins(0, Ui.dp(this, 2), 0, Ui.dp(this, 2));
        pill.setLayoutParams(lp);
        pill.setVisibility(View.GONE);
        lensPillView = pill;
        return pill;
    }

    private void rebuildLensPill() {
        if (lensPillView == null) return;
        lensPillView.removeAllViews();
        lensSegments.clear();
        boolean show = !frontFacing && lensOptions.size() > 1;
        lensPillView.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        for (LensOption option : lensOptions) {
            TextView segment = new TextView(this);
            segment.setText(formatZoom(option.ratio));
            segment.setTextSize(14);
            segment.setTypeface(
                    Typeface.create("sans-serif-medium", Typeface.BOLD));
            segment.setGravity(Gravity.CENTER);
            segment.setMinWidth(Ui.dp(this, 48));
            segment.setMinHeight(Ui.dp(this, 48));
            segment.setClickable(true);
            segment.setFocusable(true);
            Ui.asButton(segment);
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
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 48), Ui.dp(this, 48));
            lp.setMargins(Ui.dp(this, 3), 0, Ui.dp(this, 3), 0);
            segment.setLayoutParams(lp);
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
            segment.setSelected(selected);
            segment.setTextColor(selected ? Ui.NAVY : Color.WHITE);
            segment.setBackground(Ui.oval(selected ? Color.WHITE
                    : Color.argb(110, 0, 0, 0), Color.TRANSPARENT, 0));
            String base = segment.getContentDescription() == null ? ""
                    : segment.getContentDescription().toString()
                            .replace(", selected", "");
            segment.setContentDescription(base
                    + (selected ? ", selected" : ""));
        }
    }

    static String formatZoom(float ratio) {
        if (Math.abs(ratio - Math.round(ratio)) < 0.05f) {
            return Math.round(ratio) + "×";
        }
        return String.format(java.util.Locale.US, "%.1f×", ratio);
    }

    /**
     * Mode pills directly above the shutter: Photo | Video |
     * Scan | Walkthrough. Photo/Video/Scan switch the capture
     * mode in place; Walkthrough opens the project's walkthrough
     * flow (existing sequences, or a new one from this session).
     * Document-entry captures get a single Scan pill so there is
     * no dead mode to discover by tapping.
     */
    private LinearLayout modePill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        pillLp.gravity = Gravity.CENTER_HORIZONTAL;
        pillLp.setMargins(0, Ui.dp(this, 2), 0, Ui.dp(this, 6));
        pill.setLayoutParams(pillLp);
        modePillView = pill;
        if (!allowModeSwitch) {
            scanMode = true;
            scanSegment = modeSegment("Scan", 2);
            pill.addView(scanSegment);
        } else {
            photoSegment = modeSegment("Photo", 0);
            videoSegment = modeSegment("Video", 1);
            scanSegment = modeSegment("Scan", 2);
            walkSegment = modeSegment("Walkthrough", 3);
            pill.addView(photoSegment);
            pill.addView(videoSegment);
            pill.addView(scanSegment);
            pill.addView(walkSegment);
        }
        return pill;
    }

    /** Mode ids: 0 photo, 1 video, 2 scan, 3 walkthrough. */
    private TextView modeSegment(String label, int mode) {
        TextView segment = new TextView(this);
        segment.setText(label);
        segment.setTextSize(15);
        segment.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        segment.setGravity(Gravity.CENTER);
        segment.setMinHeight(Ui.dp(this, 48));
        segment.setPadding(Ui.dp(this, 12), Ui.dp(this, 10),
                Ui.dp(this, 14), Ui.dp(this, 10));
        segment.setClickable(true);
        segment.setFocusable(true);
        Ui.asButton(segment);
        segment.setOnClickListener(v -> selectMode(mode));
        return segment;
    }

    private void styleSegment(TextView segment, boolean selected) {
        segment.setSelected(selected);
        segment.setTextColor(selected ? Ui.NAVY : Color.WHITE);
        segment.setBackground(selected ? ripplePill(Color.WHITE)
                : Ui.rounded(this, Color.argb(90, 0, 0, 0), 24));
        String name = segment.getText().toString();
        segment.setContentDescription(name + " mode"
                + (selected ? ", selected" : ""));
    }

    private int currentMode() {
        return scanMode ? 2 : videoMode ? 1 : 0;
    }

    /** Sideways preview swipe cycles Photo/Video/Scan. */
    private void cycleMode(int direction) {
        if (!allowModeSwitch || recording || startingRecording
                || capturing) {
            return;
        }
        int next = (currentMode() + direction + 3) % 3;
        selectMode(next);
    }

    private void selectMode(int mode) {
        if (finishing) return;
        if (mode == 3) {
            if (recording || startingRecording) {
                Toast.makeText(this,
                        "Stop recording to open walkthroughs.",
                        Toast.LENGTH_SHORT).show();
            } else if (capturing || pendingWrites > 0) {
                Toast.makeText(this, "Saving…",
                        Toast.LENGTH_SHORT).show();
            } else {
                showWalkthroughPicker();
            }
            return;
        }
        if (!allowModeSwitch) {
            Toast.makeText(this,
                    "Documents are captured as scans.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (recording || startingRecording) {
            Toast.makeText(this, "Stop recording to switch mode.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (capturing || pendingWrites > 0) {
            Toast.makeText(this, "Capturing…",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (mode == currentMode()) return;
        if (mode == 1) {
            switchMode(true);
        } else if (videoMode) {
            // Leaving video for photo/scan reopens the pipeline.
            scanMode = mode == 2;
            switchMode(false);
        } else {
            // Photo <-> Scan share the still pipeline: only the
            // pending file kind changes, no camera reopen.
            scanMode = mode == 2;
            mintPendingForMode();
            updateModeUi();
        }
        if (modePillView != null) {
            modePillView.setAlpha(0.4f);
            modePillView.animate().alpha(1f).setDuration(200).start();
        }
    }

    /** Mint + persist the pending name for the current mode. */
    private void mintPendingForMode() {
        fileName = uniqueCaptureName(
                scanMode ? "DOC_" : videoMode ? "VID_" : "IMG_",
                videoMode && !scanMode ? ".mp4" : ".jpg");
        getSharedPreferences("pending_capture", MODE_PRIVATE).edit()
                .putString("project_id", projectId)
                .putString("file_name", fileName)
                .putBoolean("is_video", videoMode && !scanMode)
                .putBoolean("is_document", scanMode || !allowModeSwitch)
                .putLong("started_at", System.currentTimeMillis())
                .commit();
        updateIntentExtras();
    }

    /**
     * Switch Photo/Video without leaving the camera: close the
     * pipeline, mint a fresh pending file name for the new kind,
     * persist it to the same pending-capture store MainActivity
     * uses (process-death recovery follows the switch), restyle
     * the shutter/pills/status, and reopen with the right
     * pipeline (ImageReader vs MediaRecorder sizes). Front/back,
     * zoom, flash and project are preserved. The mic is asked
     * for on first entry to video; a permanent denial records
     * silent video.
     */
    private void switchMode(boolean toVideo) {
        if (finished || recording || startingRecording || capturing
                || pendingWrites > 0 || !allowModeSwitch) {
            return;
        }
        if (toVideo == videoMode && !scanMode) return;
        closeCamera();
        sizeFallbackLevel = 0;
        focusRegion = null;
        videoMode = toVideo;
        if (toVideo) {
            scanMode = false;
            if (flashMode == 1 || flashMode == 2) {
                // Flash-on/auto cannot fire for video: torch in
                // memory only — the saved photo flash preference
                // must survive a trip through video mode.
                flashMode = 3;
                torchOn = true;
                updateFlashUi();
            }
        } else {
            // Back to photo/scan: restore the saved photo flash
            // preference (video torch toggles never overwrote it).
            flashMode = AppSettings.cameraFlashMode(this);
            torchOn = flashMode == 3;
            updateFlashUi();
        }
        mintPendingForMode();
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
        result.putExtra(EXTRA_PROJECT_ID, projectId);
        result.putExtra(EXTRA_FILE_NAME,
                scanCaptured && scanFileName != null
                        ? scanFileName : fileName);
        result.putExtra(EXTRA_VIDEO, videoMode && !scanMode);
        // Document only when a scan was actually captured:
        // ending a session while merely in Scan mode must not
        // route MainActivity to the document screen for a
        // never-written DOC_ pending name.
        result.putExtra(EXTRA_DOCUMENT, scanCaptured);
        result.putExtra(EXTRA_SESSION_COUNT, sessionCount);
        return result;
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

    // ---------- flash / options / project / tray / done ----------

    private int flashIcon() {
        if (frontFacing && !hasFlash) {
            return screenLight ? R.drawable.ic_cam_flash_torch
                    : R.drawable.ic_cam_flash_off;
        }
        switch (flashMode) {
            case 1: return R.drawable.ic_cam_flash_on;
            case 2: return R.drawable.ic_cam_flash_auto;
            case 3: return R.drawable.ic_cam_flash_torch;
            default: return R.drawable.ic_cam_flash_off;
        }
    }

    private String flashName() {
        if (frontFacing && !hasFlash) {
            return screenLight ? "Screen light on"
                    : "Screen light off";
        }
        switch (flashMode) {
            case 1: return "Flash on";
            case 2: return "Flash auto";
            case 3: return frontFacing && !hasFlash
                    ? "Screen light on" : "Torch on";
            default: return "Flash off";
        }
    }

    private void updateFlashUi() {
        if (torchButton == null) return;
        torchButton.setImageResource(flashIcon());
        torchButton.setSelected(frontFacing && !hasFlash
                ? screenLight : flashMode != 0);
        boolean usable = hasFlash || frontFacing;
        torchButton.setAlpha(cameraKnown && usable ? 1f : 0.45f);
        torchButton.setContentDescription(flashName()
                + ". Tap to change flash mode"
                + (videoMode ? " (off or torch for video)." : "."));
    }

    /**
     * Flash cycle off -> on -> auto -> torch (video: off/torch;
     * front camera without an LED: screen light). Honest states:
     * a lens with no flash says so instead of pretending.
     */
    private void cycleFlash() {
        if (!cameraKnown) {
            Toast.makeText(this, "Camera is still starting…",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (!hasFlash && frontFacing) {
            // Screen light only: never overwrite the saved rear
            // photo flash preference.
            screenLight = !screenLight;
            screenLightSuppressed = !screenLight;
            torchOn = false;
            applyScreenLight(screenLight);
            updateFlashUi();
            Toast.makeText(this, flashName(), Toast.LENGTH_SHORT).show();
            return;
        }
        if (!hasFlash) {
            Toast.makeText(this, "This lens has no flash — "
                    + "the main lens does.", Toast.LENGTH_SHORT).show();
            return;
        }
        flashMode = videoMode
                ? (flashMode == 3 ? 0 : 3)
                : (flashMode + 1) % 4;
        torchOn = flashMode == 3;
        // Only photo flash is persisted; video torch is a
        // session state that must not clobber flash on/auto.
        if (!videoMode) {
            AppSettings.setCameraFlashMode(this, flashMode);
        }
        updateFlashUi();
        Toast.makeText(this, flashName(), Toast.LENGTH_SHORT).show();
        refreshPreview();
    }

    /** Camera options sheet: aspect, stamp, volume shutter, grid,
     *  voice-note arming. Every row shows its current state. */
    private void showCameraOptions() {
        boolean stampOn = AppSettings.stampEnabled(this);
        boolean volume = AppSettings.cameraVolumeCapture(this);
        boolean grid = gridView != null
                && gridView.getVisibility() == View.VISIBLE;
        String[] items = {
                "Photo aspect: " + (aspect169 ? "16:9" : "4:3")
                        + " — tap for " + (aspect169 ? "4:3" : "16:9"),
                "Date/GPS stamp: " + (stampOn ? "on" : "off"),
                "Volume-key shutter: " + (volume ? "on" : "off"),
                "Grid overlay: " + (grid ? "on" : "off"),
                "Voice note after capture: "
                        + (voiceNoteArmed ? "on" : "off"),
                "Flash: " + flashName(),
        };
        new android.app.AlertDialog.Builder(this)
                .setTitle("Camera options")
                .setItems(items, (dialog, which) -> {
                    switch (which) {
                        case 0: toggleAspect(); break;
                        case 1:
                            AppSettings.setStampEnabled(this, !stampOn);
                            gpsStamp = AppSettings.stampFormat(this)
                                    .contains("gps");
                            updateStatusText();
                            Toast.makeText(this, !stampOn
                                    ? "Stamp on — new photos get a "
                                            + "stamped copy."
                                    : "Stamp off — originals only, "
                                            + "GPS stays in metadata.",
                                    Toast.LENGTH_SHORT).show();
                            break;
                        case 2:
                            AppSettings.setCameraVolumeCapture(
                                    this, !volume);
                            Toast.makeText(this, !volume
                                    ? "Volume keys now take photos."
                                    : "Volume keys back to volume.",
                                    Toast.LENGTH_SHORT).show();
                            break;
                        case 3: toggleGrid(); break;
                        case 4: toggleVoiceNote(); break;
                        default: cycleFlash(); break;
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** 4:3 (full sensor) <-> 16:9 photo capture. Reopens the
     *  pipeline so capture + preview sizes match the aspect. */
    private void toggleAspect() {
        if (recording || startingRecording || capturing
                || pendingWrites > 0) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
            return;
        }
        aspect169 = !aspect169;
        AppSettings.setCameraAspect169(this, aspect169);
        Toast.makeText(this, aspect169
                ? "16:9 photos (video is always 16:9)."
                : "4:3 photos — full sensor field of view.",
                Toast.LENGTH_SHORT).show();
        if (!videoMode) {
            closeCamera();
            sizeFallbackLevel = 0;
            focusRegion = null;
            openCamera();
        }
    }

    private void toggleVoiceNote() {
        voiceNoteArmed = !voiceNoteArmed;
        styleVoiceChip();
        Toast.makeText(this, voiceNoteArmed
                ? "Voice note on — dictate a note after each capture."
                : "Voice note off.", Toast.LENGTH_SHORT).show();
    }

    private void styleVoiceChip() {
        if (voiceChip == null) return;
        voiceChip.setSelected(voiceNoteArmed);
        voiceChip.setText(voiceNoteArmed ? "Voice note on" : "Voice note");
        voiceChip.setTextColor(voiceNoteArmed ? Color.WHITE : Ui.NAVY);
        voiceChip.setBackground(ripplePill(voiceNoteArmed
                ? Ui.ACCENT : Color.WHITE));
        android.graphics.drawable.Drawable[] icons =
                voiceChip.getCompoundDrawables();
        if (icons[0] != null) {
            icons[0].setTint(voiceNoteArmed ? Color.WHITE : Ui.NAVY);
        }
        voiceChip.setContentDescription(voiceNoteArmed
                ? "Voice note after capture, on. Tap to turn off."
                : "Voice note after capture, off. Tap to dictate a "
                        + "note after each capture.");
    }

    /** Dictate a note for the capture just saved (armed chip). */
    private void launchVoiceNote() {
        Intent intent = new Intent(
                android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(android.speech.RecognizerIntent
                .EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT,
                "Say a note for this capture");
        intent.putExtra(android.speech.RecognizerIntent
                .EXTRA_PREFER_OFFLINE, true);
        try {
            startActivityForResult(intent, REQ_VOICE_NOTE);
        } catch (Exception e) {
            voiceNoteArmed = false;
            voiceNoteInFlight = false;
            pendingVoiceProjectId = null;
            pendingVoiceName = null;
            styleVoiceChip();
            Toast.makeText(this,
                    "No speech recogniser on this phone — "
                            + "voice note turned off.",
                    Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Switch the capture project without leaving the camera
     * (suggested/confirmed project pattern). Session captures
     * already saved stay in their project; the next pending
     * file is minted in the new one.
     */
    private void showProjectPicker() {
        if (finishing || recording || startingRecording || capturing
                || pendingWrites > 0) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
            return;
        }
        File[] dirs = ProjectStore.projectsDir(this).listFiles();
        List<String[]> projects = new ArrayList<>(); // id, label
        if (dirs != null) {
            java.util.Arrays.sort(dirs, (a, b) ->
                    a.getName().compareToIgnoreCase(b.getName()));
            for (File dir : dirs) {
                if (!dir.isDirectory()) continue;
                JSONObject project = ProjectStore.load(this, dir.getName());
                if (project == null) continue;
                if ("archived".equals(ProjectStore.statusOf(project))) {
                    continue;
                }
                String name = project.optString("name").trim();
                if (name.isEmpty()) name = "Untitled project";
                int count = project.optJSONArray("captures") == null
                        ? 0 : project.optJSONArray("captures").length();
                projects.add(new String[]{dir.getName(),
                        name + "  (" + count + " capture"
                                + (count == 1 ? "" : "s") + ")"
                                + (dir.getName().equals(projectId)
                                        ? "  ✓ current" : "")});
            }
        }
        if (projects.isEmpty()) {
            Toast.makeText(this, "No other projects on this phone.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[projects.size()];
        for (int i = 0; i < projects.size(); i++) {
            labels[i] = projects.get(i)[1];
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Capture into project")
                .setItems(labels, (dialog, which) -> {
                    String newId = projects.get(which)[0];
                    if (newId.equals(projectId)) return;
                    projectId = newId;
                    usedNamesLoaded = false;
                    usedCaptureNames.clear();
                    lastCaptureName = null;
                    lastCaptureProjectId = null;
                    if (noteChip != null) {
                        noteChip.setVisibility(View.GONE);
                    }
                    mintPendingForMode();
                    JSONObject project = ProjectStore.load(this, projectId);
                    updateProjectChip(project);
                    loadLatestThumb(project);
                    updateStatusText();
                    Toast.makeText(this, "Now capturing into "
                            + projectChip.getText() + ".",
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private JSONObject findCaptureByFile(String pid, String name) {
        JSONObject project = ProjectStore.load(this, pid);
        org.json.JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures == null) return null;
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c != null && name.equals(c.optString("file_name"))) {
                return c;
            }
        }
        return null;
    }

    private String uploadSummary() {
        try {
            int[] counts = UploadQueue.counts(this, projectId);
            int waiting = counts[0] + counts[1];
            if (waiting > 0) {
                return waiting + " waiting to upload";
            }
            if (counts[3] > 0) {
                return counts[3] + " upload"
                        + (counts[3] == 1 ? "" : "s") + " failed";
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    /**
     * Session tray: this session's captures in a grid with
     * per-item note/tag/markup/voice/delete, bulk Tag all /
     * Delete all, and the upload-pending count. Captures land
     * here instead of a forced review after every shot.
     */
    private void showTray() {
        if (recording || startingRecording) {
            Toast.makeText(this, "Stop recording to open the tray.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (finishing || capturing || pendingWrites > 0) {
            // A capture still writing is not in the tray yet;
            // opening now would hide it (and bulk actions would
            // miss it).
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
            return;
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(Ui.dp(this, 16), Ui.dp(this, 8),
                Ui.dp(this, 16), Ui.dp(this, 8));
        String uploads = uploadSummary();
        TextView header = Ui.text(this,
                sessionCaptures.isEmpty()
                        ? "No captures yet this session. Shots you take "
                                + "land here — keep shooting, review "
                                + "when you are ready."
                        : sessionCaptures.size() + " capture"
                                + (sessionCaptures.size() == 1 ? "" : "s")
                                + " this session"
                                + (uploads.isEmpty() ? ""
                                        : " · " + uploads),
                15, Ui.TEXT);
        root.addView(header);
        android.widget.ScrollView scroll =
                new android.widget.ScrollView(this);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout row = null;
        for (int i = 0; i < sessionCaptures.size(); i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                grid.addView(row);
            }
            final String[] item = sessionCaptures.get(i);
            boolean isVideo = "1".equals(item[2]);
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setPadding(Ui.dp(this, 4), Ui.dp(this, 4),
                    Ui.dp(this, 4), Ui.dp(this, 4));
            ImageView thumb = new ImageView(this);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setBackground(Ui.rounded(this, Ui.DIVIDER, 10));
            thumb.setClipToOutline(true);
            thumb.setOutlineProvider(
                    new android.view.ViewOutlineProvider() {
                        @Override
                        public void getOutline(View view,
                                android.graphics.Outline outline) {
                            outline.setRoundRect(0, 0, view.getWidth(),
                                    view.getHeight(),
                                    Ui.dp(CameraActivity.this, 10));
                        }
                    });
            ThumbCache.loadInto(thumb, ProjectStore.childFile(
                    ProjectStore.projectDir(this, item[0]), item[1]),
                    240, isVideo);
            thumb.setContentDescription((isVideo ? "Video " : "Photo ")
                    + item[1] + ". Tap for note, tag, markup or delete.");
            thumb.setClickable(true);
            thumb.setFocusable(true);
            Ui.asButton(thumb);
            thumb.setOnClickListener(v -> showTrayItem(item));
            cell.addView(thumb, new LinearLayout.LayoutParams(
                    Ui.dp(this, 92), Ui.dp(this, 92)));
            TextView label = Ui.text(this,
                    isVideo ? "Video" : "Photo", 12, Ui.MUTED);
            label.setGravity(Gravity.CENTER);
            cell.addView(label);
            row.addView(cell);
        }
        scroll.addView(grid);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Ui.dp(this, 340)));
        android.app.AlertDialog.Builder builder =
                new android.app.AlertDialog.Builder(this)
                        .setTitle("Session tray")
                        .setView(root)
                        .setNegativeButton("Keep shooting", null);
        if (!sessionCaptures.isEmpty()) {
            builder.setNeutralButton("Tag all",
                    (d, w) -> promptTagAll());
            builder.setPositiveButton("Delete all",
                    (d, w) -> confirmDeleteAll());
        } else {
            builder.setPositiveButton("Open project gallery",
                    (d, w) -> exitToGallery());
        }
        builder.show();
    }

    private void showTrayItem(String[] item) {
        boolean isVideo = "1".equals(item[2]);
        String[] actions = isVideo
                ? new String[]{"Open in viewer (voice note, tags)",
                        "Add note / tags", "Delete"}
                : new String[]{"Open in viewer (voice note, tags)",
                        "Add note / tags", "Markup", "Delete"};
        new android.app.AlertDialog.Builder(this)
                .setTitle(isVideo ? "Video capture" : "Photo capture")
                .setItems(actions, (dialog, which) -> {
                    String action = actions[which];
                    if (action.startsWith("Open")) {
                        openCaptureInViewer(item);
                    } else if (action.startsWith("Add")) {
                        promptSessionNote(item[0], item[1]);
                    } else if (action.equals("Markup")) {
                        openCaptureInMarkup(item);
                    } else {
                        confirmDeleteItem(item);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void openCaptureInViewer(String[] item) {
        JSONObject capture = findCaptureByFile(item[0], item[1]);
        if (capture == null) {
            Toast.makeText(this,
                    "Still saving — try again in a moment.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(this, PhotoViewerActivity.class);
        intent.putExtra(PhotoViewerActivity.EXTRA_PROJECT_ID, item[0]);
        intent.putExtra(PhotoViewerActivity.EXTRA_CAPTURE_ID,
                capture.optString("id"));
        startActivity(intent);
    }

    private void openCaptureInMarkup(String[] item) {
        JSONObject capture = findCaptureByFile(item[0], item[1]);
        if (capture == null) {
            Toast.makeText(this,
                    "Still saving — try again in a moment.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(this, MarkupActivity.class);
        intent.putExtra(MarkupActivity.EXTRA_PROJECT_ID, item[0]);
        intent.putExtra(MarkupActivity.EXTRA_CAPTURE_ID,
                capture.optString("id"));
        startActivity(intent);
    }

    private void confirmDeleteItem(String[] item) {
        if (!CrewStore.canWrite(this)) {
            Toast.makeText(this,
                    "Your crew role is view-only.", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Delete this capture?")
                .setMessage("The file and its stamped copy are "
                        + "deleted from the project.")
                .setPositiveButton("Delete", (d, w) -> deleteSessionItems(
                        java.util.Collections.singletonList(item)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDeleteAll() {
        if (sessionCaptures.isEmpty()) {
            Toast.makeText(this, "No session captures to delete.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (!CrewStore.canWrite(this)) {
            Toast.makeText(this,
                    "Your crew role is view-only.", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Delete all " + sessionCaptures.size()
                        + " session captures?")
                .setMessage("Every capture from this session is "
                        + "deleted from its project. This cannot "
                        + "be undone.")
                .setPositiveButton("Delete all", (d, w) ->
                        deleteSessionItems(
                                new ArrayList<>(sessionCaptures)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Delete queued behind finalisation, so captures exist. */
    private void deleteSessionItems(List<String[]> items) {
        if (items.isEmpty()) return;
        Context appContext = getApplicationContext();
        FINALISE_POOL.execute(() -> {
            List<String[]> removed = new ArrayList<>();
            for (String[] item : items) {
                JSONObject capture = findCaptureByFile(item[0], item[1]);
                if (capture != null) {
                    if (ProjectStore.deleteCapture(
                            appContext, item[0],
                            capture.optString("id"))) {
                        removed.add(item);
                    }
                    // Found but not deleted: keep it in the tray
                    // and say so — never claim a delete that
                    // did not happen.
                } else {
                    // Finalisation failed, so there is no project
                    // entry: delete the raw file and drop the
                    // recovery-queue entry, or the capture would
                    // resurrect on next launch.
                    File dir = ProjectStore.projectDir(
                            appContext, item[0]);
                    ProjectStore.childFile(dir, item[1]).delete();
                    ProjectStore.childFile(dir, item[1] + ".json")
                            .delete();
                    dequeueFinalised(item[0], item[1]);
                    removed.add(item);
                }
                if (removed.contains(item)) {
                    sessionNotes.remove(item[0] + "\n" + item[1]);
                }
            }
            final int count = removed.size();
            final int failed = items.size() - count;
            runOnUiThread(() -> {
                sessionCaptures.removeAll(removed);
                sessionCount = sessionCaptures.size();
                if (lastCaptureName != null
                        && sessionCaptures.stream().noneMatch(
                                i -> i[0].equals(lastCaptureProjectId)
                                        && i[1].equals(lastCaptureName))) {
                    // Reassign only within the current project:
                    // the note chip must never pair a capture
                    // from another project with this one.
                    String[] last = null;
                    for (String[] i : sessionCaptures) {
                        if (i[0].equals(projectId)) last = i;
                    }
                    lastCaptureName = last == null ? null : last[1];
                    lastCaptureProjectId =
                            last == null ? null : last[0];
                }
                if (noteChip != null && lastCaptureName == null) {
                    noteChip.setVisibility(View.GONE);
                }
                loadLatestThumb(ProjectStore.load(this, projectId));
                updateSessionUi();
                updateStatusText();
                Toast.makeText(this, count + " capture"
                        + (count == 1 ? "" : "s") + " deleted."
                        + (failed > 0
                                ? " " + failed + " could not be deleted."
                                : ""),
                        Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void promptTagAll() {
        if (!CrewStore.canWrite(this)) {
            Toast.makeText(this,
                    "Your crew role is view-only.", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        android.widget.EditText tags = new android.widget.EditText(this);
        tags.setHint("Tags for all session captures (e.g. before, boiler)");
        new android.app.AlertDialog.Builder(this)
                .setTitle("Tag all " + sessionCaptures.size()
                        + " captures")
                .setView(tags)
                .setPositiveButton("Tag all", (d, w) -> {
                    String csv = tags.getText().toString().trim();
                    if (!csv.isEmpty()) {
                        int total = sessionCaptures.size();
                        mergeTagsIntoSession(csv, "", applied ->
                                Toast.makeText(this, applied > 0
                                        ? "Tags added to " + applied
                                                + " of " + total
                                                + " captures."
                                        : "Tags could not be added — "
                                                + "captures are still "
                                                + "saving.",
                                        Toast.LENGTH_SHORT).show());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Merge tags (and optionally append a note) into every
     *  session capture, queued behind finalisation. */
    private void mergeTagsIntoSession(String tagsCsv, String noteAppend,
                                      java.util.function.IntConsumer done) {
        List<String[]> items = new ArrayList<>(sessionCaptures);
        Context appContext = getApplicationContext();
        FINALISE_POOL.execute(() -> {
            org.json.JSONArray newTags = ProjectStore.parseTags(tagsCsv);
            int applied = 0;
            for (String[] item : items) {
                JSONObject updatedCapture = null;
                synchronized (ProjectStore.LOCK) {
                    JSONObject project =
                            ProjectStore.load(appContext, item[0]);
                    org.json.JSONArray captures = project == null ? null
                            : project.optJSONArray("captures");
                    if (captures == null) continue;
                    for (int i = 0; i < captures.length(); i++) {
                        JSONObject c = captures.optJSONObject(i);
                        if (c == null || !item[1].equals(
                                c.optString("file_name"))) {
                            continue;
                        }
                        try {
                            org.json.JSONArray existing =
                                    c.optJSONArray("tags");
                            java.util.Set<String> merged =
                                    new java.util.LinkedHashSet<>();
                            if (existing != null) {
                                for (int j = 0; j < existing.length(); j++) {
                                    merged.add(existing.optString(j));
                                }
                            }
                            for (int j = 0; j < newTags.length(); j++) {
                                merged.add(newTags.optString(j));
                            }
                            c.put("tags",
                                    new org.json.JSONArray(merged));
                            if (noteAppend != null
                                    && !noteAppend.trim().isEmpty()) {
                                String existingNote =
                                        c.optString("note").trim();
                                c.put("note", existingNote.isEmpty()
                                        ? noteAppend.trim()
                                        : existingNote + " "
                                                + noteAppend.trim());
                            }
                            ProjectStore.save(appContext, project);
                            applied++;
                            updatedCapture = c;
                            try {
                                ProjectStore.writeSidecar(
                                        appContext, item[0], c);
                            } catch (Exception sidecarFailed) {
                                // project.json committed; the
                                // edit counts as applied.
                            }
                        } catch (Exception ignored) {
                        }
                        break;
                    }
                }
                if (updatedCapture != null) {
                    // Sidecar changed: re-queue auto-upload.
                    ProjectStore.maybeAutoUpload(
                            appContext, item[0], updatedCapture);
                }
            }
            final int count = applied;
            if (done != null) runOnUiThread(() -> done.accept(count));
        });
    }

    /**
     * Done: session summary with optional session tag/note
     * applied to every capture, then back to the project.
     */
    private void showDoneFlow() {
        if (finishing) return;
        if (recording || startingRecording) {
            Toast.makeText(this, "Stop recording first.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (capturing || pendingWrites > 0) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
            return;
        }
        String uploads = uploadSummary();
        // Session captures may span projects (project pill):
        // say so instead of claiming all went to the current one.
        java.util.Set<String> sessionProjects =
                new java.util.HashSet<>();
        for (String[] item : sessionCaptures) {
            sessionProjects.add(item[0]);
        }
        String savedWhere = sessionProjects.size() <= 1
                ? " saved to " + projectChip.getText() + "."
                : " saved across " + sessionProjects.size()
                        + " projects (current: "
                        + projectChip.getText() + ").";
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(Ui.dp(this, 16), Ui.dp(this, 8),
                Ui.dp(this, 16), Ui.dp(this, 8));
        form.addView(Ui.text(this,
                sessionCount + " capture"
                        + (sessionCount == 1 ? "" : "s")
                        + savedWhere
                        + (uploads.isEmpty() ? "" : "\n" + uploads + "."),
                15, Ui.TEXT));
        android.widget.EditText tags = new android.widget.EditText(this);
        tags.setHint("Session tags for all (optional)");
        form.addView(tags);
        android.widget.EditText note = new android.widget.EditText(this);
        note.setHint("Session note for all (optional)");
        form.addView(note);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Done capturing?")
                .setView(form)
                .setPositiveButton("Finish", (d, w) -> {
                    if (finishing) return;
                    // Close the camera for business while the
                    // merge runs: no shutter/mode/exit/repeat
                    // Done can interleave and orphan a capture
                    // or double-append the session note.
                    finishing = true;
                    String csv = tags.getText().toString().trim();
                    String text = note.getText().toString().trim();
                    if (csv.isEmpty() && text.isEmpty()) {
                        cancelFinish();
                    } else {
                        int total = sessionCaptures.size();
                        mergeTagsIntoSession(csv, text, applied -> {
                            if (applied < total) {
                                Toast.makeText(this,
                                        "Session tag/note applied to "
                                                + applied + " of "
                                                + total + " captures — "
                                                + "the rest were still "
                                                + "saving.",
                                        Toast.LENGTH_LONG).show();
                            }
                            cancelFinish();
                        });
                    }
                })
                .setNeutralButton("Review tray", (d, w) -> showTray())
                .setNegativeButton("Keep shooting", null)
                .show();
    }

    /**
     * Walkthrough mode entry: play an existing walkthrough, or
     * build a new one from this session's captures in order.
     */
    private void showWalkthroughPicker() {
        JSONObject project = ProjectStore.load(this, projectId);
        org.json.JSONArray sequences = project == null ? null
                : project.optJSONArray("sequences");
        List<String[]> options = new ArrayList<>(); // id or "", label
        if (sequences != null) {
            for (int i = 0; i < sequences.length(); i++) {
                JSONObject seq = sequences.optJSONObject(i);
                if (seq == null) continue;
                int count = seq.optJSONArray("capture_ids") == null
                        ? 0 : seq.optJSONArray("capture_ids").length();
                options.add(new String[]{seq.optString("id"),
                        "Play: " + seq.optString("name")
                                + " (" + count + ")"});
            }
        }
        boolean hasSession = sessionCaptures.stream()
                .anyMatch(i -> i[0].equals(projectId));
        if (hasSession) {
            options.add(new String[]{"",
                    "New walkthrough from this session"});
        }
        if (options.isEmpty()) {
            Toast.makeText(this,
                    "No walkthroughs yet — take some captures, then "
                            + "build one from the session here or in "
                            + "the project Photos tab.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String[] labels = new String[options.size()];
        for (int i = 0; i < options.size(); i++) {
            labels[i] = options.get(i)[1];
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Walkthrough")
                .setItems(labels, (dialog, which) -> {
                    String id = options.get(which)[0];
                    if (finished || finishing) return;
                    if (!id.isEmpty()) {
                        Intent intent = new Intent(this,
                                WalkthroughActivity.class);
                        intent.putExtra(
                                WalkthroughActivity.EXTRA_PROJECT_ID,
                                projectId);
                        intent.putExtra(
                                WalkthroughActivity.EXTRA_SEQUENCE_ID, id);
                        startActivity(intent);
                    } else {
                        promptNewWalkthrough();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void promptNewWalkthrough() {
        if (!CrewStore.canWrite(this)) {
            Toast.makeText(this,
                    "Your crew role is view-only.", Toast.LENGTH_SHORT)
                    .show();
            return;
        }
        android.widget.EditText name = new android.widget.EditText(this);
        name.setHint("Walkthrough name (e.g. Arrival to handover)");
        new android.app.AlertDialog.Builder(this)
                .setTitle("New walkthrough from this session")
                .setView(name)
                .setPositiveButton("Create", (d, w) -> {
                    String sequenceName = name.getText().toString().trim();
                    if (sequenceName.isEmpty()) {
                        Toast.makeText(this,
                                "Give the walkthrough a name first.",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    createWalkthroughFromSession(sequenceName);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void createWalkthroughFromSession(String sequenceName) {
        if (walkthroughCreating || finished || finishing) return;
        walkthroughCreating = true;
        List<String[]> items = new ArrayList<>();
        for (String[] item : sessionCaptures) {
            if (item[0].equals(projectId)) items.add(item);
        }
        Context appContext = getApplicationContext();
        String pid = projectId;
        FINALISE_POOL.execute(() -> {
            String sequenceId = null;
            synchronized (ProjectStore.LOCK) {
                JSONObject project = ProjectStore.load(appContext, pid);
                if (project != null) {
                    try {
                        org.json.JSONArray ids = new org.json.JSONArray();
                        for (String[] item : items) {
                            JSONObject c = findCaptureByFile(pid, item[1]);
                            if (c != null) ids.put(c.optString("id"));
                        }
                        if (ids.length() > 0) {
                            org.json.JSONArray sequences =
                                    project.optJSONArray("sequences");
                            if (sequences == null) {
                                sequences = new org.json.JSONArray();
                                project.put("sequences", sequences);
                            }
                            JSONObject sequence = new JSONObject();
                            sequenceId = java.util.UUID.randomUUID()
                                    .toString();
                            sequence.put("id", sequenceId);
                            sequence.put("name", sequenceName);
                            sequence.put("capture_ids", ids);
                            sequence.put("created_at",
                                    System.currentTimeMillis() / 1000);
                            sequences.put(sequence);
                            ProjectStore.save(appContext, project);
                        }
                    } catch (Exception ignored) {
                        sequenceId = null;
                    }
                }
            }
            final String createdId = sequenceId;
            runOnUiThread(() -> {
                walkthroughCreating = false;
                if (finished || finishing) return;
                if (createdId == null) {
                    Toast.makeText(this,
                            "Walkthrough could not be created yet — "
                                    + "captures may still be saving.",
                            Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "Walkthrough created.",
                            Toast.LENGTH_SHORT).show();
                    Intent intent = new Intent(this,
                            WalkthroughActivity.class);
                    intent.putExtra(WalkthroughActivity.EXTRA_PROJECT_ID,
                            pid);
                    intent.putExtra(WalkthroughActivity.EXTRA_SEQUENCE_ID,
                            createdId);
                    startActivity(intent);
                }
            });
        });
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
            if (frontFacing && !hasFlash && flashMode != 0
                    && !screenLight && !screenLightSuppressed) {
                // Flash on/auto/torch intent on a front camera
                // with no LED = screen light (never a dead
                // armed-but-nothing state). The saved rear
                // flash preference itself is untouched.
                screenLight = true;
                runOnUiThread(() -> {
                    applyScreenLight(true);
                    updateFlashUi();
                });
            }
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
            availableAeModes = chars.get(
                    CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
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
                    : aspect169
                    ? chooseAspectSize(jpegSizes, 16.0 / 9.0,
                            sizeFallbackLevel >= 2
                                    ? 8_000_000L : 12_500_000L)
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

    /** Flash/flip reflect what this camera can actually do. */
    private void updateControlAvailability() {
        updateFlashUi();
        if (flipButton != null) {
            boolean canFlip = hasFrontCamera && hasBackCamera;
            flipButton.setAlpha(canFlip ? 1f : 0.45f);
            flipButton.setContentDescription(canFlip
                    ? "Flip camera" : "One camera only");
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

    /** Largest size at a chosen aspect (16:9 photo mode). */
    private static Size chooseAspectSize(Size[] sizes, double aspect,
                                         long maxArea) {
        if (sizes == null || sizes.length == 0) return new Size(1920, 1080);
        Size best = null;
        long bestArea = -1;
        for (Size size : sizes) {
            long area = (long) size.getWidth() * size.getHeight();
            if (area > maxArea) continue;
            double sizeAspect = (double) size.getWidth() / size.getHeight();
            if (Math.abs(sizeAspect - aspect) > 0.02) continue;
            if (area > bestArea) {
                bestArea = area;
                best = size;
            }
        }
        return best != null ? best
                : chooseSize(sizes, 1920, 1080);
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
                                            : aspect169
                                            ? chooseAspectSize(jpegSizes,
                                                    16.0 / 9.0,
                                                    sizeFallbackLevel >= 2
                                                            ? 8_000_000L
                                                            : 12_500_000L)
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
        applyCommonSettings(builder, false);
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

    private boolean aeModeAvailable(int mode) {
        return availableAeModes == null
                || containsMode(availableAeModes, mode);
    }

    private void applyCommonSettings(CaptureRequest.Builder builder,
                                     boolean stillCapture) {
        boolean focusActive = focusRegion != null
                && System.currentTimeMillis() - focusRegionAt < 15_000;
        builder.set(CaptureRequest.CONTROL_AF_MODE,
                preferredAfMode(focusActive));
        // Flash cycle (1.8.0): torch lights the preview/video;
        // on/auto arm the AE flash modes and fire a single flash
        // on the still request only (never in the repeating
        // preview). Unsupported AE modes fall back to plain AE.
        int aeMode = CaptureRequest.CONTROL_AE_MODE_ON;
        if (hasFlash && flashMode == 1
                && aeModeAvailable(
                        CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)) {
            aeMode = CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH;
        } else if (hasFlash && flashMode == 2
                && aeModeAvailable(
                        CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)) {
            aeMode = CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH;
        }
        builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode);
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
            builder.set(CaptureRequest.FLASH_MODE,
                    flashMode == 3
                            ? CaptureRequest.FLASH_MODE_TORCH
                            : stillCapture && flashMode != 0
                            ? CaptureRequest.FLASH_MODE_SINGLE
                            : CaptureRequest.FLASH_MODE_OFF);
        }
        if (useZoomRatio && android.os.Build.VERSION.SDK_INT >= 30) {
            // CONTROL_ZOOM_RATIO is relative to the OPEN camera.
            // On the logical multi-camera (base 1) the HAL
            // switches physical lenses as the ratio crosses
            // them; on a standalone tele (base 3) passing the
            // global zoom would stack 3x on 3x for ~9x while
            // the label says 3x — divide by the open lens base.
            float ratio = currentLensBase > 0f
                    ? zoom / currentLensBase : zoom;
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO,
                    Math.max(zoomRatioMin,
                            Math.min(zoomRatioMax, ratio)));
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
        if (finishing) return;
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
        // Flash intent survives the flip; screen light does not
        // (it is a front-camera-only substitute for an LED).
        screenLight = false;
        screenLightSuppressed = false;
        applyScreenLight(false);
        if (flipButton != null) {
            flipButton.animate().rotationBy(180f).setDuration(300)
                    .start();
        }
        focusRegion = null;
        sizeFallbackLevel = 0;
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
            float cap = useZoomRatio
                    ? currentLensBase * zoomRatioMax
                    : currentLensBase * digitalMaxOpen;
            float floor = useZoomRatio
                    ? currentLensBase * zoomRatioMin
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
            showZoomPill();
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
        showZoomPill();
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

    /** Zoom pill flashes while pinching / after a lens tap;
     *  lens circles + status carry the resting state. */
    private void updateZoomUi() {
        styleLensSegments();
    }

    private void showZoomPill() {
        if (zoomPill == null) return;
        zoomPill.setText(formatZoom(zoom));
        zoomPill.setVisibility(View.VISIBLE);
        zoomPill.setAlpha(1f);
        zoomPill.animate().cancel();
        zoomPill.animate().alpha(0f).setStartDelay(800)
                .setDuration(300)
                .withEndAction(() -> zoomPill.setVisibility(View.GONE))
                .start();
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
            // Map display fractions to sensor fractions through
            // the total rotation (portrait and landscape, front
            // mirrored), then through the zoom crop region.
            int deviceDegrees = deviceDegrees();
            float sensorFx;
            float sensorFy;
            if (frontFacing) {
                int total = (sensorOrientation + deviceDegrees) % 360;
                switch (total) {
                    case 0:
                        sensorFx = 1f - fractionX;
                        sensorFy = fractionY;
                        break;
                    case 90:
                        sensorFx = 1f - fractionY;
                        sensorFy = 1f - fractionX;
                        break;
                    case 180:
                        sensorFx = fractionX;
                        sensorFy = 1f - fractionY;
                        break;
                    default: // 270, typical front portrait
                        sensorFx = fractionY;
                        sensorFy = fractionX;
                        break;
                }
            } else {
                int total = (sensorOrientation - deviceDegrees
                        + 360) % 360;
                switch (total) {
                    case 0:
                        sensorFx = fractionX;
                        sensorFy = fractionY;
                        break;
                    case 180:
                        sensorFx = 1f - fractionX;
                        sensorFy = 1f - fractionY;
                        break;
                    case 270:
                        sensorFx = 1f - fractionY;
                        sensorFy = fractionX;
                        break;
                    default: // 90, typical rear portrait
                        sensorFx = fractionY;
                        sensorFy = 1f - fractionX;
                        break;
                }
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
        focusRingView.setScaleX(1.5f);
        focusRingView.setScaleY(1.5f);
        focusRingView.animate().scaleX(1f).scaleY(1f)
                .setDuration(180).start();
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
        if (finishing || capturing) return;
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
            applyCommonSettings(builder, true);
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

    private int deviceDegrees() {
        switch (getWindowManager().getDefaultDisplay().getRotation()) {
            case Surface.ROTATION_90: return 90;
            case Surface.ROTATION_180: return 180;
            case Surface.ROTATION_270: return 270;
            default: return 0;
        }
    }

    private int jpegOrientation() {
        int deviceDegrees = deviceDegrees();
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
        if (!allowModeSwitch || scanMode) {
            // Document/scan capture: write synchronously, then
            // return for the document screen as before.
            final String scanPid = projectId;
            File out = ProjectStore.childFile(
                    ProjectStore.projectDir(this, scanPid), savedName);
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
                sessionCaptures.add(new String[]{scanPid, savedName,
                        "0"});
                scanCaptured = true;
                scanFileName = savedName;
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
        final String capturePid = projectId;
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
            // The project this shot was taken into, captured
            // before the async write — never the mutable
            // projectId at execution time.
            File out = ProjectStore.childFile(
                    ProjectStore.projectDir(this, capturePid), savedName);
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
                onCaptureSaved(capturePid, savedName, false, takenAt,
                        true, loc);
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
        mintPendingForMode();
    }

    // ---------- video ----------

    private void startRecording() {
        if (finishing || recording || startingRecording) return;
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
                                applyCommonSettings(builder, false);
                                session.setRepeatingRequest(builder.build(),
                                        previewCallback, handler);
                                recorder.start();
                                startingRecording = false;
                                recording = true;
                                recordingStartedAt = System.currentTimeMillis();
                                runOnUiThread(() -> {
                                    statusView.announceForAccessibility(
                                            "Recording started");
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
        onCaptureSaved(projectId, savedName, isVideo, takenAt,
                alreadyMinted, locOverride);
    }

    private void onCaptureSaved(String pid, String savedName,
                                boolean isVideo, long takenAt,
                                boolean alreadyMinted,
                                Location locOverride) {
        sessionCount++;
        sessionCaptures.add(new String[]{pid, savedName,
                isVideo ? "1" : "0"});
        lastCaptureName = savedName;
        lastCaptureProjectId = pid;
        lastCaptureVideo = isVideo;
        Location loc = locOverride != null
                ? locOverride : locationSnapshot();
        queueForFinalise(pid, savedName, isVideo, takenAt, loc);
        if (!alreadyMinted && pid.equals(projectId)) {
            // Mint the next pending file so the next shutter press
            // never overwrites this capture. (Rapid-fire photos
            // mint earlier, in savePhoto, to re-arm the shutter.)
            mintNextPending(isVideo);
        }
        updateGalleryThumb(pid, savedName, isVideo);
        if (statusView != null) {
            statusView.announceForAccessibility(
                    (isVideo ? "Video" : "Photo") + " saved. "
                            + sessionCount + " this session.");
        }
        if (noteChip != null) noteChip.setVisibility(View.VISIBLE);
        if (voiceNoteArmed && !isVideo && !finished
                && !voiceNoteInFlight) {
            // Armed voice note: dictate now, camera resumes
            // after. Identity is captured now and only one
            // dictation runs at a time.
            voiceNoteInFlight = true;
            pendingVoiceProjectId = pid;
            pendingVoiceName = savedName;
            mainHandler.postDelayed(() -> {
                if (finished || finishing || !resumed) {
                    voiceNoteInFlight = false;
                    pendingVoiceProjectId = null;
                    pendingVoiceName = null;
                    return;
                }
                launchVoiceNote();
            }, 350);
        }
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
        finaliseAsync(pid, savedName, isVideo, takenAt, loc);
    }

    private static final Object QUEUE_LOCK = new Object();

    private void queueForFinalise(String pid, String name,
                                  boolean isVideo, long takenAt,
                                  Location loc) {
      synchronized (QUEUE_LOCK) {
        try {
            org.json.JSONArray queue = new org.json.JSONArray(
                    getSharedPreferences("camera_queue", MODE_PRIVATE)
                            .getString("queue", "[]"));
            JSONObject entry = new JSONObject();
            entry.put("project_id", pid);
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

    private void dequeueFinalised(String pid, String name) {
      synchronized (QUEUE_LOCK) {
        try {
            org.json.JSONArray queue = new org.json.JSONArray(
                    getSharedPreferences("camera_queue", MODE_PRIVATE)
                            .getString("queue", "[]"));
            org.json.JSONArray kept = new org.json.JSONArray();
            for (int i = 0; i < queue.length(); i++) {
                JSONObject entry = queue.optJSONObject(i);
                if (entry != null && !(pid.equals(
                        entry.optString("project_id"))
                        && name.equals(
                                entry.optString("file_name")))) {
                    kept.put(entry);
                }
            }
            getSharedPreferences("camera_queue", MODE_PRIVATE).edit()
                    .putString("queue", kept.toString()).commit();
        } catch (Exception ignored) {
        }
      }
    }

    private void finaliseAsync(String pid, String name,
                               boolean isVideo, long takenAt,
                               Location loc) {
        Context appContext = getApplicationContext();
        FINALISE_POOL.execute(() -> {
            // pid was captured when the shot was taken: a
            // project switch before this runs must not finalise
            // the capture into the wrong project.
            String key = pid + "\n" + name;
            String[] noteTags = sessionNotes.get(key);
            CaptureFinaliser.Result result = CaptureFinaliser.finalise(
                    appContext, pid, name,
                    noteTags == null ? "" : noteTags[0],
                    noteTags == null ? "" : noteTags[1],
                    takenAt, loc, isVideo);
            if (result.ok) {
                dequeueFinalised(pid, name);
                // Note added while finalising: apply it now.
                String[] late = sessionNotes.get(key);
                if (late != null && noteTags == null) {
                    CaptureFinaliser.updateNoteTags(appContext,
                            pid, name, late[0], late[1]);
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
        promptSessionNote(lastCaptureProjectId != null
                ? lastCaptureProjectId : projectId, lastCaptureName);
    }

    private void promptSessionNote(String pid, String target) {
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
        JSONObject existing = findCaptureByFile(pid, target);
        if (existing != null) {
            note.setText(existing.optString("note"));
            org.json.JSONArray existingTags =
                    existing.optJSONArray("tags");
            if (existingTags != null) {
                StringBuilder csv = new StringBuilder();
                for (int i = 0; i < existingTags.length(); i++) {
                    if (csv.length() > 0) csv.append(", ");
                    csv.append(existingTags.optString(i));
                }
                tags.setText(csv.toString());
            }
        }
        form.addView(note);
        form.addView(tags);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Note / tags for capture")
                .setView(form)
                .setPositiveButton("Save note", (d, w) -> {
                    String noteText = note.getText().toString().trim();
                    String tagsText = tags.getText().toString();
                    sessionNotes.put(pid + "\n" + target,
                            new String[]{noteText, tagsText});
                    Context appContext = getApplicationContext();
                    // Queued behind finalisation on the same pool,
                    // so by execution the capture is in the project
                    // (or finalisation failed): report honestly
                    // instead of always claiming "Note saved."
                    FINALISE_POOL.execute(() -> {
                        boolean applied = CaptureFinaliser
                                .updateNoteTags(appContext,
                                        pid, target,
                                        noteText, tagsText);
                        runOnUiThread(() -> Toast.makeText(this,
                                applied ? "Note saved."
                                        : "Note could not be saved — "
                                                + "the capture is still "
                                                + "being recovered.",
                                Toast.LENGTH_SHORT).show());
                    });
                    if (noteChip != null
                            && target.equals(lastCaptureName)
                            && pid.equals(lastCaptureProjectId)) {
                        noteChip.setVisibility(View.GONE);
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
        // With captures already saved this session, MainActivity
        // takes the session branch and never opens the system
        // camera — do not claim it will.
        boolean hasSession = sessionCount > 0;
        if (!hasSession) {
            result.putExtra(EXTRA_CAMERA_ERROR, message);
        }
        setResult(RESULT_CANCELED, result);
        runOnUiThread(() -> {
            Toast.makeText(this, hasSession
                    ? message + " Your " + sessionCount
                            + " capture"
                            + (sessionCount == 1 ? "" : "s")
                            + " this session are saved."
                    : message + " Opening the system camera…",
                    Toast.LENGTH_LONG).show();
            finish();
        });
    }

    // ---------- preview layout (full width, honest FOV) ----------

    /**
     * Size the preview (and grid) to the capture aspect ratio,
     * filling the screen width in portrait (full height in
     * landscape), centred, never stretched and never cropped.
     *
     * Crop accounting (1.8.0): preview buffer aspect == capture
     * aspect (choosePreviewSize matches captureSize; 4:3 native
     * or 16:9 by the aspect toggle, video 16:9), and the view
     * rect uses that same aspect, so the identity transform
     * shows exactly the framing the capture will have — every
     * pixel of the sensor field of view, no fill-crop. On a tall
     * phone a 4:3 preview is full-width with black bars above/
     * below; the floating chrome and gradient scrims sit over
     * those bars and the preview edges instead of a panel
     * shrinking the preview to ~255dp wide (the 1.7.0 fault).
     * 16:9 fills more of the height. The grid shares the rect,
     * and tap-to-focus fractions map straight through the
     * current zoom crop region, so focus lands where tapped at
     * any lens/zoom/aspect.
     */
    private void layoutPreview() {
        if (rootFrame == null || previewView == null) return;
        int frameW = rootFrame.getWidth();
        int frameH = rootFrame.getHeight();
        if (frameW <= 0 || frameH <= 0) return;
        // Displayed aspect: buffer is landscape; in portrait the
        // displayed image swaps width/height, in landscape not.
        boolean landscape = frameW > frameH;
        double aspect = landscape
                ? (double) previewSize.getWidth() / previewSize.getHeight()
                : (double) previewSize.getHeight() / previewSize.getWidth();
        int width = frameW;
        int height = (int) Math.round(width / aspect);
        if (height > frameH) {
            height = frameH;
            width = (int) Math.round(height * aspect);
        }
        int topMargin = Math.max(0, (frameH - height) / 2);
        int leftMargin = Math.max(0, (frameW - width) / 2);
        for (View view : new View[]{previewView, gridView}) {
            if (view == null) continue;
            FrameLayout.LayoutParams lp =
                    (FrameLayout.LayoutParams) view.getLayoutParams();
            if (lp.width != width || lp.height != height
                    || lp.topMargin != topMargin
                    || lp.leftMargin != leftMargin) {
                lp.width = width;
                lp.height = height;
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.topMargin = topMargin;
                lp.leftMargin = leftMargin;
                view.setLayoutParams(lp);
            }
        }
        previewView.setTransform(new Matrix());
        // Keep the stamp/status pills below the (inset) top bar.
        if (stampChip != null) {
            FrameLayout.LayoutParams lp =
                    (FrameLayout.LayoutParams) stampChip.getLayoutParams();
            int want = Ui.dp(this, 64) + topInsetPx;
            if (lp.topMargin != want) {
                lp.topMargin = want;
                stampChip.setLayoutParams(lp);
            }
        }
        if (statusView != null) {
            FrameLayout.LayoutParams lp =
                    (FrameLayout.LayoutParams) statusView.getLayoutParams();
            int want = Ui.dp(this, 64) + topInsetPx;
            if (lp.topMargin != want) {
                lp.topMargin = want;
                statusView.setLayoutParams(lp);
            }
        }
    }

    private void configureTransform(int viewWidth, int viewHeight) {
        layoutPreview();
    }
}
