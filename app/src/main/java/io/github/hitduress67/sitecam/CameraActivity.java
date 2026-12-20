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
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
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
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * In-app camera (0.6.0) on the Camera2 API: photo (JPEG via
 * ImageReader) and video (MediaRecorder), torch, pinch/slider zoom,
 * front/back switch, rule-of-thirds grid and tap-to-focus.
 *
 * The file is written straight into the project folder under the
 * name MainActivity chose, so the existing stamp/GPS/hash/upload
 * pipeline runs unchanged on the result. Every failure path finishes
 * with {@link #EXTRA_CAMERA_ERROR} set, and MainActivity then falls
 * back to the system camera app — a camera problem must never lose
 * the shot. The system camera also remains a settings choice.
 */
public class CameraActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_FILE_NAME = "file_name";
    static final String EXTRA_VIDEO = "video";
    static final String EXTRA_CAMERA_ERROR = "camera_error";

    private static final int REQ_PERMISSIONS = 41;

    private String projectId;
    private String fileName;
    private boolean videoMode;

    private TextureView previewView;
    private GridView gridView;
    private TextView statusView;
    private Button shutterButton;
    private Button torchButton;
    private TextView torchLabel;
    private TextView gridLabel;
    private SeekBar zoomBar;

    private HandlerThread thread;
    private Handler handler;
    private final Semaphore openLock = new Semaphore(1);
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader imageReader;
    private MediaRecorder recorder;
    private boolean recording;
    private boolean capturing;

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

    // ---------- lifecycle ----------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        fileName = getIntent().getStringExtra(EXTRA_FILE_NAME);
        videoMode = getIntent().getBooleanExtra(EXTRA_VIDEO, false);
        if (projectId == null || fileName == null) {
            fail("No project for this capture.");
            return;
        }
        buildUi();
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            List<String> wanted = new ArrayList<>();
            wanted.add(Manifest.permission.CAMERA);
            if (videoMode && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                wanted.add(Manifest.permission.RECORD_AUDIO);
            }
            requestPermissions(wanted.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) return;
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            // Denied: MainActivity falls back to the system camera,
            // which needs no CAMERA permission from SiteCam.
            fail("Camera permission denied.");
        } else {
            openWhenReady();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        thread = new HandlerThread("sitecam-camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        if (checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            openWhenReady();
        }
    }

    @Override
    protected void onPause() {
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
            // closeCamera, so hand it to the normal pipeline.
            succeed();
        }
    }

    @Override
    public void onBackPressed() {
        if (recording) {
            stopRecordingAndFinish();
        } else {
            setResult(RESULT_CANCELED);
            finished = true;
            finish();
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
                if (checkSelfPermission(Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED) {
                    openCamera();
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
        String projectName = null;
        JSONObject project = ProjectStore.load(this, projectId);
        if (project != null) projectName = project.optString("name").trim();
        TextView projectChip = topChip("📁 " + (projectName == null
                || projectName.isEmpty() ? "SiteCam camera" : projectName));
        projectChip.setContentDescription("Capturing into project "
                + projectChip.getText().toString().substring(2).trim());
        topBar.addView(projectChip, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        boolean gpsStamp = AppSettings.stampFormat(this).contains("gps");
        TextView stampChip = topChip(gpsStamp ? "📍 GPS stamp" : "🕐 Time stamp");
        stampChip.setContentDescription(gpsStamp
                ? "Captures are stamped with date, time and GPS"
                : "Captures are stamped with date and time");
        topBar.addView(stampChip);
        FrameLayout.LayoutParams topParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        topParams.gravity = Gravity.TOP;
        frame.addView(topBar, topParams);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(Ui.dp(this, 16), Ui.dp(this, 12),
                Ui.dp(this, 16), Ui.dp(this, 16));
        android.graphics.drawable.GradientDrawable controlsBg =
                new android.graphics.drawable.GradientDrawable();
        controlsBg.setColor(Color.argb(215, 0x0F, 0x2A, 0x43));
        float corner = Ui.dp(this, 24);
        controlsBg.setCornerRadii(new float[]{corner, corner, corner, corner,
                0, 0, 0, 0});
        controls.setBackground(controlsBg);

        statusView = Ui.text(this, videoMode ? "Video" : "Photo", 15,
                Color.WHITE);
        statusView.setGravity(Gravity.CENTER);
        controls.addView(statusView);

        LinearLayout zoomRow = new LinearLayout(this);
        zoomRow.setOrientation(LinearLayout.HORIZONTAL);
        zoomRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView zoomLabel = Ui.text(this, "Zoom", 14, Color.WHITE);
        zoomRow.addView(zoomLabel);
        zoomBar = new SeekBar(this);
        zoomBar.setContentDescription("Zoom");
        zoomBar.setMinHeight(Ui.dp(this, 48));
        zoomBar.setMax(100);
        zoomBar.setProgressTintList(
                android.content.res.ColorStateList.valueOf(Ui.AMBER));
        zoomBar.setThumbTintList(
                android.content.res.ColorStateList.valueOf(Color.WHITE));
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
        torchButton = roundButton("🔦", "Torch off", v -> toggleTorch());
        torchLabel = (TextView) ((LinearLayout) torchButton.getParent())
                .getChildAt(1);
        row.addView((View) torchButton.getParent(), columnParams());
        Button flipButton = roundButton("⇋", "Flip camera", v -> flipCamera());
        row.addView((View) flipButton.getParent(), columnParams());

        shutterButton = new Button(this);
        shutterButton.setText("●");
        shutterButton.setTextSize(30);
        shutterButton.setMinWidth(0);
        shutterButton.setMinimumWidth(0);
        shutterButton.setPadding(0, 0, 0, 0);
        shutterButton.setTextColor(videoMode
                ? Color.rgb(0xD9, 0x2B, 0x2B) : Ui.ACCENT);
        shutterButton.setBackground(Ui.oval(Color.WHITE, Ui.ACCENT,
                Ui.dp(this, 4)));
        shutterButton.setContentDescription(videoMode
                ? "Start recording video" : "Capture photo");
        shutterButton.setOnClickListener(v -> {
            if (videoMode) {
                if (recording) stopRecordingAndFinish();
                else startRecording();
            } else {
                takePhoto();
            }
        });
        LinearLayout shutterColumn = new LinearLayout(this);
        shutterColumn.setOrientation(LinearLayout.VERTICAL);
        shutterColumn.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams shutterLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 76), Ui.dp(this, 76));
        shutterLp.gravity = Gravity.CENTER_HORIZONTAL;
        shutterButton.setLayoutParams(shutterLp);
        shutterColumn.addView(shutterButton);
        TextView shutterLabel = Ui.text(this,
                videoMode ? "Record" : "Capture", 13, Color.WHITE);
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
     * Photo/Video segmented pill. The mode is fixed by the capture
     * MainActivity started (pending file name/kind), so the inactive
     * side explains that instead of silently switching pipelines.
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
        pill.addView(modeSegment("📷 Photo", !videoMode));
        pill.addView(modeSegment("🎥 Video", videoMode));
        return pill;
    }

    private TextView modeSegment(String label, boolean selected) {
        TextView segment = new TextView(this);
        segment.setText(label);
        segment.setTextSize(15);
        segment.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        segment.setGravity(Gravity.CENTER);
        segment.setMinHeight(Ui.dp(this, 44));
        segment.setPadding(Ui.dp(this, 20), Ui.dp(this, 8),
                Ui.dp(this, 20), Ui.dp(this, 8));
        segment.setTextColor(selected ? Ui.NAVY : Color.WHITE);
        if (selected) {
            segment.setBackground(Ui.rounded(this, Color.WHITE, 20));
        }
        segment.setContentDescription(label.substring(2).trim()
                + (selected ? " mode, selected" : " mode"));
        segment.setClickable(true);
        segment.setFocusable(true);
        segment.setOnClickListener(v -> {
            if (!selected) {
                Toast.makeText(this, "This capture was started as "
                        + (videoMode ? "video" : "a photo")
                        + " — go back and choose "
                        + (videoMode ? "Photo" : "Video")
                        + " in the project to switch.",
                        Toast.LENGTH_LONG).show();
            }
        });
        return segment;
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
                Ui.dp(this, 56), Ui.dp(this, 56));
        buttonLp.gravity = Gravity.CENTER_HORIZONTAL;
        button.setLayoutParams(buttonLp);
        column.addView(button);
        TextView labelView = Ui.text(this, label, 13, Color.WHITE);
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
        if (previewView != null && previewView.isAvailable()) {
            openCamera();
        }
        // Otherwise the SurfaceTextureListener opens it when ready.
    }

    private void openCamera() {
        if (finished || camera != null || handler == null) return;
        try {
            CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
            if (manager == null) {
                fail("No camera service on this device.");
                return;
            }
            String chosen = null;
            String fallback = null;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (fallback == null) fallback = id;
                boolean isFront = facing != null
                        && facing == CameraCharacteristics.LENS_FACING_FRONT;
                if (isFront == frontFacing) {
                    chosen = id;
                    break;
                }
            }
            if (chosen == null) chosen = fallback;
            if (chosen == null) {
                fail("No camera found on this device.");
                return;
            }
            cameraId = chosen;
            CameraCharacteristics chars = manager.getCameraCharacteristics(cameraId);
            Boolean flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            hasFlash = flash != null && flash;
            Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = orientation == null ? 90 : orientation;
            sensorArray = chars.get(
                    CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Float digitalZoom = chars.get(
                    CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            maxZoom = digitalZoom == null ? 1f
                    : Math.max(1f, Math.min(8f, digitalZoom));
            StreamConfigurationMap map = chars.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                fail("This camera cannot be used by SiteCam.");
                return;
            }
            previewSize = chooseSize(
                    map.getOutputSizes(SurfaceTexture.class), 1920, 1080);
            captureSize = videoMode
                    ? chooseSize(map.getOutputSizes(MediaRecorder.class), 1920, 1080)
                    : chooseSize(map.getOutputSizes(ImageFormat.JPEG), 4032, 3024);
            if (!videoMode) {
                imageReader = ImageReader.newInstance(captureSize.getWidth(),
                        captureSize.getHeight(), ImageFormat.JPEG, 2);
                imageReader.setOnImageAvailableListener(
                        reader -> savePhoto(reader), handler);
            }
            if (!openLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                fail("Camera is busy.");
                return;
            }
            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    openLock.release();
                    camera = device;
                    createSession();
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    openLock.release();
                    device.close();
                    camera = null;
                    fail("Camera disconnected.");
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    openLock.release();
                    device.close();
                    camera = null;
                    fail("Camera error " + error + ".");
                }
            }, handler);
        } catch (Exception e) {
            fail("Could not open the camera: " + e.getMessage());
        }
    }

    /** Largest size within the bounds, preferring a 16:9-ish shape. */
    private static Size chooseSize(Size[] sizes, int maxWidth, int maxHeight) {
        if (sizes == null || sizes.length == 0) return new Size(1280, 720);
        Size best = null;
        long bestArea = -1;
        for (Size size : sizes) {
            if (size.getWidth() > maxWidth || size.getHeight() > maxHeight) {
                continue;
            }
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

    private void createSession() {
        if (camera == null || previewView == null
                || !previewView.isAvailable()) {
            return;
        }
        try {
            SurfaceTexture texture = previewView.getSurfaceTexture();
            texture.setDefaultBufferSize(previewSize.getWidth(),
                    previewSize.getHeight());
            Surface previewSurface = new Surface(texture);
            List<Surface> surfaces = new ArrayList<>();
            surfaces.add(previewSurface);
            if (!videoMode && imageReader != null) {
                surfaces.add(imageReader.getSurface());
            }
            camera.createCaptureSession(surfaces,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession configured) {
                            session = configured;
                            startPreview(previewSurface);
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession failed) {
                            fail("Camera preview could not start.");
                        }
                    }, handler);
        } catch (Exception e) {
            fail("Camera preview failed: " + e.getMessage());
        }
    }

    private CaptureRequest.Builder previewBuilder(Surface previewSurface)
            throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(
                videoMode ? CameraDevice.TEMPLATE_RECORD
                        : CameraDevice.TEMPLATE_PREVIEW);
        builder.addTarget(previewSurface);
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
            runOnUiThread(() -> statusView.setText(
                    (videoMode ? "Video" : "Photo")
                            + (frontFacing ? " · front camera" : " · back camera")
                            + " · tap to focus, pinch to zoom"));
        } catch (Exception e) {
            fail("Camera preview failed: " + e.getMessage());
        }
    }

    private void refreshPreview() {
        if (session == null || camera == null || currentPreviewSurface == null
                || recording) {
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
        } catch (Exception ignored) {
        }
    }

    // ---------- controls ----------

    private void toggleTorch() {
        if (!hasFlash) {
            Toast.makeText(this, "This camera has no torch.",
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
        if (recording || capturing) return;
        frontFacing = !frontFacing;
        torchOn = false;
        torchButton.setContentDescription("Torch off");
        if (torchLabel != null) torchLabel.setText("Torch off");
        zoom = 1f;
        zoomBar.setProgress(0);
        closeCamera();
        openCamera();
    }

    private void setZoom(float wanted) {
        float clamped = Math.max(1f, Math.min(maxZoom, wanted));
        if (Math.abs(clamped - zoom) < 0.01f) return;
        zoom = clamped;
        if (maxZoom > 1f) {
            zoomBar.setProgress(Math.round((zoom - 1f) / (maxZoom - 1f) * 100));
        }
        statusView.setText(String.format(java.util.Locale.US,
                "Zoom %.1f×", zoom));
        refreshPreview();
    }

    private void tapToFocus(float x, float y, int viewWidth, int viewHeight) {
        if (session == null || camera == null || sensorArray == null
                || viewWidth <= 0 || viewHeight <= 0 || recording) {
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
            session.capture(builder.build(),
                    new CameraCaptureSession.CaptureCallback() {
                        @Override
                        public void onCaptureCompleted(CameraCaptureSession s,
                                                       CaptureRequest request,
                                                       TotalCaptureResult result) {
                            refreshPreview();
                        }
                    }, handler);
            statusView.setText("Focusing…");
        } catch (Exception ignored) {
            // Focus is best-effort; continuous AF remains.
        }
    }

    // ---------- photo ----------

    private void takePhoto() {
        if (capturing || camera == null || session == null
                || imageReader == null) {
            return;
        }
        capturing = true;
        shutterButton.setEnabled(false);
        statusView.setText("Capturing…");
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
                    }, handler);
        } catch (Exception e) {
            capturing = false;
            fail("Photo capture failed: " + e.getMessage());
        }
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
        try {
            image = reader.acquireLatestImage();
            if (image == null) throw new IllegalStateException("no image");
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            File out = outputFile();
            try (FileOutputStream stream = new FileOutputStream(out)) {
                stream.write(bytes);
            }
            if (out.length() == 0) throw new IllegalStateException("empty file");
            runOnUiThread(this::succeed);
        } catch (Exception e) {
            runOnUiThread(() -> fail("Could not save the photo: "
                    + e.getMessage()));
        } finally {
            if (image != null) image.close();
            capturing = false;
        }
    }

    // ---------- video ----------

    private void startRecording() {
        if (recording || camera == null || session == null) return;
        try {
            recorder = new MediaRecorder();
            boolean withAudio = checkSelfPermission(
                    Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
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
            recorder.prepare();
            Surface recorderSurface = recorder.getSurface();

            session.close();
            session = null;
            List<Surface> surfaces = Arrays.asList(
                    currentPreviewSurface, recorderSurface);
            camera.createCaptureSession(surfaces,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession configured) {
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
                                runOnUiThread(() -> {
                                    shutterButton.setText("■");
                                    shutterButton.setContentDescription("Stop recording");
                                    statusView.setText("Recording… tap Stop "
                                            + "to finish (max 3 minutes)");
                                });
                            } catch (Exception e) {
                                runOnUiThread(() -> fail(
                                        "Video recording failed: "
                                                + e.getMessage()));
                            }
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession failed) {
                            runOnUiThread(() -> fail(
                                    "Video recording could not start."));
                        }
                    }, handler);
        } catch (Exception e) {
            fail("Video recording failed: " + e.getMessage());
        }
    }

    private void stopRecordingAndFinish() {
        stopRecorderQuietly();
        File out = outputFile();
        if (out.exists() && out.length() > 0) {
            succeed();
        } else {
            fail("The video file is empty.");
        }
    }

    private void stopRecorderQuietly() {
        if (recorder == null) return;
        try {
            if (recording) recorder.stop();
        } catch (Exception ignored) {
            // Stopping too soon can throw; the file check decides.
        }
        recording = false;
        try {
            recorder.reset();
        } catch (Exception ignored) {
        }
    }

    // ---------- results ----------

    private File outputFile() {
        return new File(ProjectStore.projectDir(this, projectId), fileName);
    }

    private void succeed() {
        if (finished) return;
        finished = true;
        setResult(RESULT_OK);
        finish();
    }

    /** Finish with an error flag so MainActivity uses the system camera. */
    private void fail(String message) {
        if (finished) return;
        finished = true;
        Intent result = new Intent();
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
