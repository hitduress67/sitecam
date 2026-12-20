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
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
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

/**
 * In-app camera (0.6.0) on the Camera2 API: photo (JPEG via
 * ImageReader) and video (MediaRecorder), torch, pinch/slider zoom,
 * front/back switch, rule-of-thirds grid and tap-to-focus.
 *
 * The file is written straight into the project folder under the
 * name MainActivity chose, so the existing stamp/GPS/hash/upload
 * pipeline runs unchanged on the result. Photo/Video switch in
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
    private static final String EXTRA_FRONT_FACING = "front_facing";

    private static final int REQ_PERMISSIONS = 41;

    private String projectId;
    private String fileName;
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

    private HandlerThread thread;
    private Handler handler;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader imageReader;
    private MediaRecorder recorder;
    private boolean recording;
    private boolean capturing;
    private int capturingGeneration = -1;
    private String capturingFileName;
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
        boolean wasRecording = recording;
        closeCamera();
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
            // Backgrounded mid-video: the file was finalised in
            // closeCamera. Hand a playable file to the normal
            // pipeline; a too-short/corrupt one is discarded as a
            // plain cancel rather than saved or falling back to the
            // system camera behind the user's back.
            File out = outputFile();
            if (out.exists() && out.length() > 0
                    && PhotoFiles.videoDurationMs(out) > 0) {
                succeed();
            } else {
                out.delete();
                cancelFinish();
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (recording) {
            stopRecordingAndFinish(true);
        } else if (capturing) {
            Toast.makeText(this, "Capturing…", Toast.LENGTH_SHORT).show();
        } else {
            cancelFinish();
        }
    }

    private void cancelFinish() {
        if (finished) return;
        finished = true;
        mainHandler.removeCallbacks(recordingTick);
        setResult(RESULT_CANCELED, resultIntent());
        finish();
    }

    /** Back to the project gallery without capturing. */
    private void exitToGallery() {
        if (recording) {
            Toast.makeText(this, "Stop recording first, then tap ✕ to "
                    + "go back.",
                    Toast.LENGTH_SHORT).show();
        } else if (capturing) {
            Toast.makeText(this, "Capturing…", Toast.LENGTH_SHORT).show();
        } else {
            cancelFinish();
        }
    }

    // ---------- UI ----------

    private void buildUi() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);

        previewView = new TextureView(this);
        previewView.setContentDescription(videoMode
                ? "Video camera preview. Tap to focus, pinch to zoom."
                : "Camera preview. Tap to focus, pinch to zoom.");
        frame.addView(previewView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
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
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
        });

        gridView = new GridView(this);
        gridView.setVisibility(AppSettings.cameraGrid(this)
                ? View.VISIBLE : View.GONE);
        frame.addView(gridView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        scaleDetector = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        setZoom(zoom * detector.getScaleFactor());
                        return true;
                    }
                });
        previewView.setOnTouchListener((view, event) -> {
            scaleDetector.onTouchEvent(event);
            if (event.getAction() == MotionEvent.ACTION_UP
                    && !scaleDetector.isInProgress()) {
                tapToFocus(event.getX(), event.getY(),
                        view.getWidth(), view.getHeight());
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
                if (fromUser && maxZoom > 1f) {
                    setZoom(1f + (maxZoom - 1f) * progress / 100f);
                }
            }

            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        zoomRow.addView(zoomBar, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        controls.addView(zoomRow);

        controls.addView(modePill());

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(galleryColumn(project), columnParams());
        torchButton = roundButton("🔦", "Torch off", v -> toggleTorch());
        torchButton.setEnabled(false); // until flash availability is known
        torchButton.setAlpha(0.45f);
        torchLabel = (TextView) ((LinearLayout) torchButton.getParent())
                .getChildAt(1);
        row.addView((View) torchButton.getParent(), columnParams());
        flipButton = roundButton("⇋", "Flip camera", v -> flipCamera());
        flipButton.setEnabled(false); // until camera list is known
        flipButton.setAlpha(0.45f);
        flipLabel = (TextView) ((LinearLayout) flipButton.getParent())
                .getChildAt(1);
        row.addView((View) flipButton.getParent(), columnParams());

        shutterButton = new Button(this);
        shutterButton.setTextSize(30);
        shutterButton.setMinWidth(0);
        shutterButton.setMinimumWidth(0);
        shutterButton.setPadding(0, 0, 0, 0);
        shutterButton.setEnabled(false); // until the preview is live
        shutterButton.setAlpha(0.45f);
        shutterButton.setOnClickListener(v -> {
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
        row.addView((View) gridButton.getParent(), columnParams());
        controls.addView(row);

        FrameLayout.LayoutParams controlsParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        controlsParams.gravity = Gravity.BOTTOM;
        frame.addView(controls, controlsParams);
        setContentView(frame);
        updateModeUi();
    }

    /** Latest-capture thumbnail that returns to the project gallery. */
    private LinearLayout galleryColumn(JSONObject project) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageButton thumb = new ImageButton(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setPadding(Ui.dp(this, 3), Ui.dp(this, 3),
                Ui.dp(this, 3), Ui.dp(this, 3));
        thumb.setBackground(Ui.oval(
                Color.argb(70, 0xFF, 0xFF, 0xFF), Color.WHITE, Ui.dp(this, 2)));
        thumb.setImageResource(android.R.drawable.ic_menu_gallery);
        thumb.setContentDescription("Gallery — back to project");
        thumb.setOnClickListener(v -> exitToGallery());
        LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 52), Ui.dp(this, 52));
        thumbLp.gravity = Gravity.CENTER_HORIZONTAL;
        thumb.setLayoutParams(thumbLp);
        column.addView(thumb);
        TextView label = Ui.text(this, "Gallery", 12, Color.WHITE);
        label.setGravity(Gravity.CENTER);
        column.addView(label);
        org.json.JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures != null && captures.length() > 0) {
            JSONObject latest = captures.optJSONObject(captures.length() - 1);
            if (latest != null) {
                boolean isVideo = "video".equals(latest.optString("kind"))
                        || latest.optString("file_name")
                                .toLowerCase(java.util.Locale.US).endsWith(".mp4");
                ThumbCache.loadInto(thumb,
                        ProjectStore.displayFile(this, projectId, latest),
                        144, isVideo);
            }
        }
        return column;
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
                + (frontFacing ? " · front camera" : " · back camera")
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
        segment.setPadding(Ui.dp(this, 22), Ui.dp(this, 10),
                Ui.dp(this, 22), Ui.dp(this, 10));
        segment.setClickable(true);
        segment.setFocusable(true);
        segment.setOnClickListener(v -> {
            if (!allowModeSwitch) {
                Toast.makeText(this,
                        "Documents are captured as photos.",
                        Toast.LENGTH_SHORT).show();
            } else if (recording) {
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
        if (finished || recording || capturing || toVideo == videoMode
                || !allowModeSwitch) {
            return;
        }
        closeCamera();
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
    private String uniqueCaptureName(String prefix, String ext) {
        java.util.Set<String> used = new java.util.HashSet<>();
        JSONObject project = ProjectStore.load(this, projectId);
        org.json.JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c != null) used.add(c.optString("file_name"));
            }
        }
        File dir = ProjectStore.projectDir(this, projectId);
        String stem = prefix + System.currentTimeMillis();
        String name = stem + ext;
        for (int n = 1; used.contains(name)
                || new File(dir, name).exists(); n++) {
            name = stem + "_" + n + ext;
        }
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
        if (camera != null && session == null && !recording) {
            // Camera opened before the surface existed: create the
            // session now instead of leaving a dead preview.
            createSession(generation);
        } else {
            openCamera();
        }
    }

    private void openCamera() {
        // Guard the async open: onResume, the surface listener and
        // the permission callback can all ask, and camera stays null
        // until onOpened — without this a second call leaked an
        // ImageReader and blocked on the old semaphore, then failed
        // as "camera busy".
        if (finished || opening || camera != null || handler == null) return;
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
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                boolean isFront = facing != null
                        && facing == CameraCharacteristics.LENS_FACING_FRONT;
                boolean isBack = facing != null
                        && facing == CameraCharacteristics.LENS_FACING_BACK;
                // External/auxiliary/depth cameras are neither:
                // never present one as the back camera.
                if (isFront) hasFrontCamera = true;
                if (isBack) hasBackCamera = true;
                if (fallback == null || (isBack && !fallbackFront
                        && !frontFacing)) {
                    if (fallback == null || isBack || isFront) {
                        fallback = id;
                        fallbackFront = isFront;
                    }
                }
                if (chosen == null && ((frontFacing && isFront)
                        || (!frontFacing && isBack))) {
                    chosen = id;
                }
            }
            if (chosen == null) {
                chosen = fallback;
                // Only one facing exists: report the camera we
                // actually opened, not the one we asked for.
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
            if (torchOn && !hasFlash) torchOn = false;
            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation == null ? 90 : orientation;
            sensorArray = chars.get(
                    CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Float digitalZoom = chars.get(
                    CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxZoom = digitalZoom == null ? 1f
                    : Math.max(1f, Math.min(8f, digitalZoom));
            zoom = Math.max(1f, Math.min(maxZoom, zoom));
            StreamConfigurationMap map = chars.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                opening = false;
                fail("This camera cannot be used by SiteCam.");
                return;
            }
            captureSize = videoMode
                    ? chooseSize(map.getOutputSizes(MediaRecorder.class), 1920, 1080)
                    : chooseSize(map.getOutputSizes(ImageFormat.JPEG), 4032, 3024);
            previewSize = choosePreviewSize(
                    map.getOutputSizes(SurfaceTexture.class), captureSize);
            if (!videoMode) {
                if (imageReader != null) imageReader.close();
                imageReader = ImageReader.newInstance(captureSize.getWidth(),
                        captureSize.getHeight(), ImageFormat.JPEG, 2);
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
                    fail("Camera disconnected.");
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
                    fail("Camera error " + error + ".");
                }
            }, handler);
        } catch (Exception e) {
            opening = false;
            fail("Could not open the camera"
                    + (e.getMessage() == null ? "." : ": " + e.getMessage()));
        }
    }

    /**
     * A stale open finished after a pause/flip/switch already asked
     * for a fresh one that may have lost the race for the hardware:
     * try once more if we are resumed and still cameraless.
     */
    private void retryOpenIfWanted(int staleGen) {
        if (openingGeneration == staleGen) opening = false;
        if (resumed && !finished && camera == null && !opening) {
            runOnUiThread(this::openWhenReady);
        }
    }

    /** Torch/flip/zoom reflect what this camera can actually do. */
    private void updateControlAvailability() {
        if (torchButton != null) {
            torchButton.setEnabled(hasFlash);
            torchButton.setAlpha(hasFlash ? 1f : 0.45f);
            torchButton.setContentDescription(!hasFlash ? "No torch"
                    : torchOn ? "Torch on" : "Torch off");
            if (torchLabel != null) {
                torchLabel.setText(!hasFlash ? "No torch"
                        : torchOn ? "Torch on" : "Torch off");
            }
        }
        if (flipButton != null) {
            boolean canFlip = hasFrontCamera && hasBackCamera;
            flipButton.setEnabled(canFlip);
            flipButton.setAlpha(canFlip ? 1f : 0.45f);
            if (flipLabel != null) {
                flipLabel.setText(canFlip ? "Flip camera" : "One camera");
            }
        }
        if (zoomBar != null) {
            zoomBar.setEnabled(maxZoom > 1f);
            zoomBar.setAlpha(maxZoom > 1f ? 1f : 0.45f);
            if (maxZoom > 1f) {
                zoomBar.setProgress(
                        Math.round((zoom - 1f) / (maxZoom - 1f) * 100));
            }
        }
        if (zoomLabel != null) {
            zoomLabel.setText(maxZoom > 1f
                    ? String.format(java.util.Locale.US, "Zoom %.1f×", zoom)
                    : "Zoom n/a");
        }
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
     * Preview size matching the capture aspect ratio (within the
     * 1080p bound), so what is framed is what is captured instead
     * of a 16:9 preview hiding the edges of a 4:3 photo.
     */
    private static Size choosePreviewSize(Size[] sizes, Size capture) {
        if (sizes == null || sizes.length == 0) return new Size(1280, 720);
        double captureAspect = (double) capture.getWidth() / capture.getHeight();
        Size best = null;
        long bestArea = -1;
        for (Size size : sizes) {
            if (Math.max(size.getWidth(), size.getHeight()) > 1920
                    || Math.min(size.getWidth(), size.getHeight()) > 1080) {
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
        return best != null ? best : chooseSize(sizes, 1920, 1080);
    }

    private void createSession() {
        createSession(generation);
    }

    private void createSession(int gen) {
        if (camera == null || previewView == null
                || !previewView.isAvailable()) {
            return;
        }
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
                            if (gen != generation) {
                                configured.close();
                                return;
                            }
                            session = configured;
                            startPreview(previewSurface);
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession failed) {
                            if (gen == generation) {
                                fail("Camera preview could not start.");
                            }
                        }
                    }, handler);
        } catch (Exception e) {
            fail("Camera preview failed"
                    + (e.getMessage() == null ? "." : ": " + e.getMessage()));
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

    private void applyCommonSettings(CaptureRequest.Builder builder) {
        builder.set(CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        builder.set(CaptureRequest.CONTROL_AE_MODE,
                CaptureRequest.CONTROL_AE_MODE_ON);
        if (hasFlash) {
            builder.set(CaptureRequest.FLASH_MODE, torchOn
                    ? CaptureRequest.FLASH_MODE_TORCH
                    : CaptureRequest.FLASH_MODE_OFF);
        }
        Rect crop = cropRegion();
        if (crop != null) {
            builder.set(CaptureRequest.SCALER_CROP_REGION, crop);
        }
    }

    private Rect cropRegion() {
        if (sensorArray == null || zoom <= 1.01f) return null;
        int width = (int) (sensorArray.width() / zoom);
        int height = (int) (sensorArray.height() / zoom);
        int left = sensorArray.left + (sensorArray.width() - width) / 2;
        int top = sensorArray.top + (sensorArray.height() - height) / 2;
        return new Rect(left, top, left + width, top + height);
    }

    private Surface currentPreviewSurface;

    private void startPreview(Surface previewSurface) {
        currentPreviewSurface = previewSurface;
        try {
            session.setRepeatingRequest(
                    previewBuilder(previewSurface).build(), null, handler);
            runOnUiThread(() -> {
                shutterButton.setEnabled(true);
                shutterButton.setAlpha(1f);
                updateStatusText();
            });
        } catch (Exception e) {
            fail("Camera preview failed"
                    + (e.getMessage() == null ? "." : ": " + e.getMessage()));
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
                    previewBuilder(currentPreviewSurface).build(), null, handler);
        } catch (Exception ignored) {
            // A transient preview refresh failure is not fatal.
        }
    }

    private void closeCamera() {
        generation++; // invalidate in-flight open/session callbacks
        opening = false;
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
            if (recording) stopRecorderQuietly();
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
            shutterButton.setEnabled(false);
            shutterButton.setAlpha(0.45f);
        }
    }

    // ---------- controls ----------

    private void toggleTorch() {
        if (!hasFlash) {
            Toast.makeText(this, "This camera has no torch — flip to the "
                    + "back camera for flash.",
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

    private void flipCamera() {
        if (recording) {
            Toast.makeText(this, "Stop recording to flip camera.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (capturing) {
            Toast.makeText(this, "Capturing…", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!hasFrontCamera || !hasBackCamera) {
            Toast.makeText(this, "This device has one camera.",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        frontFacing = !frontFacing;
        torchOn = false;
        if (torchLabel != null) torchLabel.setText("Torch off");
        if (torchButton != null) {
            torchButton.setContentDescription("Torch off");
        }
        zoom = 1f;
        zoomBar.setProgress(0);
        if (zoomLabel != null) zoomLabel.setText("Zoom 1.0×");
        updateIntentExtras();
        closeCamera();
        statusView.setText(frontFacing
                ? "Switching to front camera…" : "Switching to back camera…");
        openCamera();
    }

    private void setZoom(float wanted) {
        float clamped = Math.max(1f, Math.min(maxZoom, wanted));
        if (Math.abs(clamped - zoom) < 0.01f) return;
        zoom = clamped;
        if (maxZoom > 1f) {
            zoomBar.setProgress(Math.round((zoom - 1f) / (maxZoom - 1f) * 100));
        }
        if (zoomLabel != null) {
            zoomLabel.setText(String.format(java.util.Locale.US,
                    "Zoom %.1f×", zoom));
        }
        refreshPreview();
    }

    private void tapToFocus(float x, float y, int viewWidth, int viewHeight) {
        if (session == null || camera == null || sensorArray == null
                || viewWidth <= 0 || viewHeight <= 0
                || currentPreviewSurface == null) {
            return;
        }
        try {
            // Map the tap into sensor coordinates (portrait preview,
            // landscape sensor: x/y swap). Approximate by design —
            // metering regions are forgiving.
            float fractionX = Math.max(0f, Math.min(1f, x / viewWidth));
            float fractionY = Math.max(0f, Math.min(1f, y / viewHeight));
            int centreX = sensorArray.left
                    + (int) (fractionY * sensorArray.width());
            int centreY = sensorArray.top
                    + (int) ((frontFacing ? fractionX : 1f - fractionX)
                            * sensorArray.height());
            int half = Math.max(40, sensorArray.width() / 20);
            Rect region = new Rect(
                    Math.max(sensorArray.left, centreX - half),
                    Math.max(sensorArray.top, centreY - half),
                    Math.min(sensorArray.right, centreX + half),
                    Math.min(sensorArray.bottom, centreY + half));
            MeteringRectangle metering =
                    new MeteringRectangle(region, MeteringRectangle.METERING_WEIGHT_MAX);
            CaptureRequest.Builder builder =
                    previewBuilder(currentPreviewSurface);
            builder.set(CaptureRequest.CONTROL_AF_REGIONS,
                    new MeteringRectangle[]{metering});
            builder.set(CaptureRequest.CONTROL_AE_REGIONS,
                    new MeteringRectangle[]{metering});
            builder.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                    CaptureRequest.CONTROL_AF_TRIGGER_START);
            if (recording) {
                // No single capture into the recorder surface: move
                // the metering regions on the repeating request.
                session.setRepeatingRequest(builder.build(), null, handler);
                return;
            }
            session.capture(builder.build(),
                    new CameraCaptureSession.CaptureCallback() {
                        @Override
                        public void onCaptureCompleted(CameraCaptureSession s,
                                                       CaptureRequest request,
                                                       TotalCaptureResult result) {
                            refreshPreview();
                        }
                    }, handler);
            if (!recording) statusView.setText("Focusing…");
        } catch (Exception ignored) {
            // Focus is best-effort; continuous AF remains.
        }
    }

    // ---------- photo ----------

    private void takePhoto() {
        if (capturing) return;
        if (camera == null || session == null || imageReader == null) {
            Toast.makeText(this, "Camera is still starting…",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        capturing = true;
        capturingGeneration = generation;
        capturingFileName = fileName;
        shutterButton.setEnabled(false);
        shutterButton.setAlpha(0.45f);
        setModeSwitchEnabled(false);
        statusView.setText("Capturing…");
        mainHandler.postDelayed(captureWatchdog, 6000);
        try {
            CaptureRequest.Builder builder = camera.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(imageReader.getSurface());
            applyCommonSettings(builder);
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation());
            session.stopRepeating();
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
        shutterButton.setEnabled(camera != null && session != null);
        shutterButton.setAlpha(shutterButton.isEnabled() ? 1f : 0.45f);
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
        // A late image from a timed-out capture whose mode has since
        // switched must not land in the new mode's pending file.
        if (capturingGeneration != generation || capturingFileName == null
                || !capturingFileName.equals(fileName)) {
            try {
                image = reader.acquireLatestImage();
            } catch (Exception ignored) {
            } finally {
                if (image != null) image.close();
            }
            return;
        }
        File out = outputFile();
        try {
            image = reader.acquireLatestImage();
            if (image == null || image.getPlanes().length == 0) {
                throw new IllegalStateException("no image");
            }
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            try (FileOutputStream stream = new FileOutputStream(out)) {
                stream.write(bytes);
                stream.getFD().sync();
            }
            if (out.length() == 0) throw new IllegalStateException("empty file");
            mainHandler.removeCallbacks(captureWatchdog);
            capturing = false;
            runOnUiThread(this::succeed);
        } catch (Exception e) {
            // Storage failure etc.: remove any partial file and let
            // the user retry from the same framing.
            out.delete();
            runOnUiThread(() -> resetCapture(
                    "Could not save the photo — check storage and try again."));
        } finally {
            if (image != null) image.close();
        }
    }

    // ---------- video ----------

    private void startRecording() {
        if (recording) return;
        if (camera == null || session == null
                || currentPreviewSurface == null) {
            Toast.makeText(this, "Camera is still starting…",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        final int gen = generation;
        try {
            recorder = new MediaRecorder();
            boolean withAudio = audioGranted();
            if (withAudio) {
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setOutputFile(outputFile().getAbsolutePath());
            recorder.setVideoEncodingBitRate(10_000_000);
            recorder.setVideoFrameRate(30);
            recorder.setVideoSize(captureSize.getWidth(), captureSize.getHeight());
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            if (withAudio) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setAudioEncodingBitRate(128_000);
                recorder.setAudioSamplingRate(44_100);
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
                            try {
                                CaptureRequest.Builder builder =
                                        camera.createCaptureRequest(
                                                CameraDevice.TEMPLATE_RECORD);
                                builder.addTarget(currentPreviewSurface);
                                builder.addTarget(recorderSurface);
                                applyCommonSettings(builder);
                                session.setRepeatingRequest(builder.build(),
                                        null, handler);
                                recorder.start();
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
                                runOnUiThread(() -> fail(
                                        "Video recording failed"
                                                + (e.getMessage() == null ? "."
                                                        : ": " + e.getMessage())));
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession failed) {
                            if (gen == generation) {
                                runOnUiThread(() -> fail(
                                        "Video recording could not start."));
                            }
                        }
                    }, handler);
        } catch (Exception e) {
            fail("Video recording failed"
                    + (e.getMessage() == null ? "." : ": " + e.getMessage()));
        }
    }

    /**
     * Stop and hand the file to MainActivity's pipeline. A
     * too-short/corrupt recording (stop() throws, no moov, zero
     * duration) is deleted: from the shutter the user stays in the
     * camera to retry; from Back they leave as a plain cancel.
     */
    private void stopRecordingAndFinish(boolean exitIfInvalid) {
        if (!recording) return;
        mainHandler.removeCallbacks(recordingTick);
        stopRecorderQuietly();
        File out = outputFile();
        if (out.exists() && out.length() > 0
                && PhotoFiles.videoDurationMs(out) > 0) {
            succeed();
            return;
        }
        out.delete();
        if (exitIfInvalid) {
            cancelFinish();
            return;
        }
        Toast.makeText(this,
                "Recording was too short — nothing saved. Try again.",
                Toast.LENGTH_LONG).show();
        setModeSwitchEnabled(true);
        updateModeUi();
        updateControlAvailability();
        // The recorder session is spent; reopen for a live preview.
        closeCamera();
        openCamera();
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

    // ---------- preview transform (portrait activity) ----------

    private void configureTransform(int viewWidth, int viewHeight) {
        if (previewView == null || viewWidth == 0 || viewHeight == 0) return;
        Matrix matrix = new Matrix();
        RectF viewRect = new RectF(0, 0, viewWidth, viewHeight);
        // Preview buffer is landscape; in portrait the displayed
        // buffer dimensions swap.
        RectF bufferRect = new RectF(0, 0,
                previewSize.getHeight(), previewSize.getWidth());
        bufferRect.offset(viewRect.centerX() - bufferRect.centerX(),
                viewRect.centerY() - bufferRect.centerY());
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL);
        float scale = Math.max((float) viewHeight / previewSize.getHeight(),
                (float) viewWidth / previewSize.getWidth());
        matrix.postScale(scale, scale, viewRect.centerX(), viewRect.centerY());
        previewView.setTransform(matrix);
    }
}
