package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.location.Location;
import android.location.LocationManager;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.UUID;

/**
 * Document scanning: photograph a document, drag the crop rectangle
 * corners to the page edges, optionally rotate and apply grayscale +
 * contrast enhancement, then save as a {@code document} capture with
 * the cropped scan copy ({@code <name>_scan.jpg}) beside the untouched
 * original.
 *
 * Honest limits (see FEATURES.md): the crop is rectangular — there is
 * no perspective correction — and no OCR engine is bundled, so the
 * document text field is typed/pasted manually rather than recognised.
 */
public class DocumentActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_FILE_NAME = "file_name";
    static final String EXTRA_TAKEN_AT = "taken_at";

    private static final int BG = Color.rgb(0xF7, 0xF8, 0xFA);
    private static final int CARD = Color.WHITE;
    private static final int TEXT = Color.rgb(0x1D, 0x26, 0x2B);
    private static final int MUTED = Color.rgb(0x66, 0x70, 0x7A);
    private static final int ACCENT = Color.rgb(0x09, 0x67, 0xD2);

    private String projectId;
    private String fileName;
    private long takenAt;
    private Bitmap bitmap;
    private CropView cropView;
    private CheckBox enhanceBox;
    private EditText noteInput;
    private EditText tagsInput;
    private EditText documentTextInput;
    private boolean saved;
    private boolean saving;
    private int rotations;
    private Button saveButton;
    private Button cancelButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        fileName = getIntent().getStringExtra(EXTRA_FILE_NAME);
        takenAt = getIntent().getLongExtra(EXTRA_TAKEN_AT,
                System.currentTimeMillis() / 1000);
        setResult(RESULT_CANCELED);
        if (projectId == null || fileName == null) {
            Toast.makeText(this, "No document photo to scan.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        File file = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), fileName);
        bitmap = PhotoFiles.decodeDownsampled(file, 2560);
        if (bitmap == null) {
            Toast.makeText(this, "Could not decode document photo.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        Ui.pagePadding(this, root);

        TextView title = new TextView(this);
        title.setText("Scan document");
        title.setTextColor(TEXT);
        title.setTextSize(20);
        root.addView(title);
        TextView hint = new TextView(this);
        hint.setText("Drag the corners to the edges of the page, "
                + "then tap Save document at the bottom.");
        hint.setTextColor(MUTED);
        root.addView(hint);

        cropView = new CropView(this);
        root.addView(cropView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button rotate = button("Rotate 90°");
        rotate.setOnClickListener(v -> rotateBitmap());
        Button reset = button("Reset crop");
        reset.setOnClickListener(v -> cropView.resetCrop());
        row.addView(rotate);
        row.addView(reset);
        root.addView(row);

        enhanceBox = new CheckBox(this);
        enhanceBox.setText("Make text clearer (black & white)");
        enhanceBox.setMinHeight(Ui.dp(this, 48));
        enhanceBox.setTextColor(TEXT);
        enhanceBox.setChecked(true);
        root.addView(enhanceBox);

        noteInput = field("Note (e.g. Delivery note for boiler)");
        noteInput.setId(android.view.View.generateViewId());
        tagsInput = field("Tags, comma separated (e.g. document, invoice)");
        tagsInput.setId(android.view.View.generateViewId());
        documentTextInput = field("Document text (optional) — type "
                + "or paste the words so search can find them");
        documentTextInput.setId(android.view.View.generateViewId());
        documentTextInput.setInputType(
                android.text.InputType.TYPE_CLASS_TEXT
                        | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        documentTextInput.setMinLines(2);
        enhanceBox.setId(android.view.View.generateViewId());
        root.addView(noteInput);
        root.addView(tagsInput);
        root.addView(documentTextInput);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        cancelButton = button("Cancel");
        cancelButton.setOnClickListener(v -> {
            if (saving) {
                Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
                return;
            }
            discardOriginal();
            finish();
        });
        saveButton = button("Save document");
        saveButton.setTextColor(android.graphics.Color.WHITE);
        saveButton.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        saveButton.setBackground(Ui.ripple(this, Ui.ACCENT, 12,
                android.graphics.Color.TRANSPARENT, 0));
        saveButton.setOnClickListener(v -> saveDocument());
        actions.addView(cancelButton);
        actions.addView(saveButton);
        root.addView(actions);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        // Crop view needs a bounded height inside the scroll view.
        cropView.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Math.round(420 * getResources().getDisplayMetrics().density)));
        scroll.addView(root);
        setContentView(scroll);
        if (savedInstanceState != null) {
            // Process-death restore: typed text, enhance choice,
            // rotation and crop survive explicitly.
            enhanceBox.setChecked(
                    savedInstanceState.getBoolean("enhance", true));
            noteInput.setText(savedInstanceState.getString("note", ""));
            tagsInput.setText(savedInstanceState.getString("tags", ""));
            documentTextInput.setText(
                    savedInstanceState.getString("document_text", ""));
            int wantedRotations = savedInstanceState.getInt("rotations", 0);
            for (int i = 0; i < wantedRotations % 4; i++) rotateBitmap();
            float[] crop = savedInstanceState.getFloatArray("crop");
            if (crop != null && crop.length == 4) cropView.setCrop(crop);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (noteInput == null) return;
        outState.putBoolean("enhance", enhanceBox.isChecked());
        outState.putString("note", noteInput.getText().toString());
        outState.putString("tags", tagsInput.getText().toString());
        outState.putString("document_text",
                documentTextInput.getText().toString());
        outState.putInt("rotations", rotations);
        RectF crop = cropView.cropInBitmap();
        outState.putFloatArray("crop",
                new float[]{crop.left, crop.top, crop.right, crop.bottom});
    }

    @Override
    protected void onDestroy() {
        if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
        super.onDestroy();
    }

    private Button button(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(TEXT);
        b.setBackgroundColor(CARD);
        b.setMinHeight(Ui.dp(this, 52));
        b.setMinimumHeight(Ui.dp(this, 52));
        b.setContentDescription(label);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(Ui.dp(this, 4), Ui.dp(this, 6),
                Ui.dp(this, 4), Ui.dp(this, 6));
        b.setLayoutParams(lp);
        return b;
    }

    private EditText field(String hint) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setTextSize(16);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setMinHeight(Ui.dp(this, 52));
        input.setContentDescription(hint);
        input.setBackground(Ui.rounded(this, Ui.CARD, 12,
                Ui.DIVIDER, 1));
        input.setPadding(Ui.dp(this, 14), Ui.dp(this, 10),
                Ui.dp(this, 14), Ui.dp(this, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        input.setLayoutParams(lp);
        return input;
    }

    private void rotateBitmap() {
        if (saving || bitmap == null) return;
        try {
            android.graphics.Matrix matrix = new android.graphics.Matrix();
            matrix.postRotate(90);
            Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0,
                    bitmap.getWidth(), bitmap.getHeight(), matrix, true);
            if (rotated != bitmap) bitmap.recycle();
            bitmap = rotated;
            rotations = (rotations + 1) % 4;
            cropView.resetCrop();
            cropView.invalidate();
        } catch (OutOfMemoryError e) {
            Toast.makeText(this, "Not enough memory to rotate.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void discardOriginal() {
        if (saved) return;
        File file = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), fileName);
        if (file.exists()) file.delete();
    }

    @Override
    public void onBackPressed() {
        if (saving) {
            Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show();
            return;
        }
        discardOriginal();
        super.onBackPressed();
    }

    private Location lastKnownLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            for (String provider : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                Location loc = lm.getLastKnownLocation(provider);
                if (loc != null && (best == null || loc.getTime() > best.getTime())) {
                    best = loc;
                }
            }
            // A stale fix would stamp the document with somewhere
            // the user was hours ago; no location beats a wrong one.
            if (best != null && System.currentTimeMillis() - best.getTime()
                    > 10 * 60 * 1000L) {
                return null;
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    private void saveDocument() {
        if (saving || saved) return;
        RectF crop = cropView.cropInBitmap();
        int x = Math.max(0, Math.round(crop.left));
        int y = Math.max(0, Math.round(crop.top));
        int w = Math.min(bitmap.getWidth() - x, Math.round(crop.width()));
        int h = Math.min(bitmap.getHeight() - y, Math.round(crop.height()));
        if (w < 16 || h < 16) {
            Toast.makeText(this, "Crop area is too small — drag the "
                    + "corners further apart.", Toast.LENGTH_LONG).show();
            return;
        }
        saving = true;
        saveButton.setEnabled(false);
        saveButton.setText("Saving…");
        boolean enhance = enhanceBox.isChecked();
        String note = noteInput.getText().toString().trim();
        String tags = tagsInput.getText().toString();
        String documentText = documentTextInput.getText().toString().trim();
        Location loc = lastKnownLocation();
        new Thread(() -> {
            try {
                Bitmap cropped = Bitmap.createBitmap(bitmap, x, y, w, h);
                Bitmap output = enhance ? PhotoFiles.enhanceDocument(cropped)
                        : cropped;
                String scanName = PhotoFiles.scanName(fileName);
                File dir = ProjectStore.projectDir(this, projectId);
                boolean ok = output != null && PhotoFiles.writeJpeg(
                        output, ProjectStore.childFile(dir, scanName), 92);
                if (output != null && output != cropped) output.recycle();
                if (cropped != bitmap) cropped.recycle();
                if (!ok) {
                    runOnUiThread(() -> saveFailed(
                            "Could not write scan copy — check storage."));
                    return;
                }
                JSONObject project = ProjectStore.load(this, projectId);
                if (project == null) {
                    runOnUiThread(() -> saveFailed(
                            "Project could not be loaded; scan copy kept "
                                    + "but document not saved."));
                    return;
                }
                JSONObject capture = new JSONObject();
                capture.put("id", UUID.randomUUID().toString());
                capture.put("file_name", fileName);
                capture.put("stamped_file", "");
                capture.put("kind", "document");
                capture.put("scan_file", scanName);
                capture.put("markup_file", "");
                capture.put("voice_file", "");
                capture.put("transcript", "");
                capture.put("document_text", documentText);
                capture.put("codes", new JSONArray());
                capture.put("measurements", new JSONArray());
                capture.put("taken_at", takenAt);
                capture.put("latitude",
                        loc == null ? JSONObject.NULL : loc.getLatitude());
                capture.put("longitude",
                        loc == null ? JSONObject.NULL : loc.getLongitude());
                capture.put("note", note);
                JSONArray tagArray = ProjectStore.parseTags(tags);
                boolean hasDocumentTag = false;
                for (int i = 0; i < tagArray.length(); i++) {
                    if ("document".equalsIgnoreCase(tagArray.optString(i))) {
                        hasDocumentTag = true;
                    }
                }
                if (!hasDocumentTag) tagArray.put("document");
                capture.put("tags", tagArray);
                capture.put("sha256",
                        ProjectStore.sha256File(
                                ProjectStore.childFile(dir, fileName)));
                // On-device sharpness/hash of the scan copy, so a
                // blurry document is flagged while retaking is easy.
                JSONObject analysis = ImageAnalysis.analyseFile(
                        ProjectStore.childFile(dir, scanName));
                ImageAnalysis.putAnalysis(capture, analysis);
                JSONArray captures = project.optJSONArray("captures");
                if (captures == null) {
                    captures = new JSONArray();
                    project.put("captures", captures);
                }
                capture.put("thumbnail_file", "");
                capture.put("original_removed", false);
                capture.put("favourite", false);
                CrewStore.stampAuthor(this, capture);
                captures.put(capture);
                ActivityLog.append(this, project, "capture",
                        "Added a document capture"
                                + (note.isEmpty() ? "" : ": " + note),
                        capture.optString("id"));
                ProjectStore.save(this, project);
                ProjectStore.writeSidecar(this, projectId, capture);
                ProjectStore.maybeAutoUpload(this, projectId, capture);
                saved = true;
                runOnUiThread(() -> {
                    setResult(RESULT_OK);
                    Toast.makeText(this, "Document saved as " + scanName
                            + " (original kept)."
                            + (analysis != null
                                    && analysis.optBoolean("blurry")
                                    ? " ⚠ It may be blurry / low "
                                            + "detail — check it is "
                                            + "readable."
                                    : ""),
                            Toast.LENGTH_LONG).show();
                    finish();
                });
            } catch (Throwable e) {
                runOnUiThread(() -> saveFailed("Could not save document"
                        + (e.getMessage() == null ? "."
                                : ": " + e.getMessage())));
            }
        }).start();
    }

    private void saveFailed(String message) {
        saving = false;
        if (saveButton != null) {
            saveButton.setEnabled(true);
            saveButton.setText("Save document");
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    /** Photo with a draggable rectangular crop (corners + move). */
    private final class CropView extends View {
        // Crop in bitmap coordinates.
        private final RectF crop = new RectF();
        private int dragCorner = -1; // 0 TL, 1 TR, 2 BR, 3 BL, 4 move
        private float lastX;
        private float lastY;

        CropView(Context context) {
            super(context);
            setBackgroundColor(BG);
            setContentDescription("Document photo with crop rectangle. "
                    + "Drag the corners to the page edges.");
            resetCrop();
        }

        void resetCrop() {
            float mx = bitmap.getWidth() * 0.06f;
            float my = bitmap.getHeight() * 0.06f;
            crop.set(mx, my, bitmap.getWidth() - mx, bitmap.getHeight() - my);
            invalidate();
        }

        RectF cropInBitmap() {
            return new RectF(crop);
        }

        void setCrop(float[] values) {
            crop.set(values[0], values[1], values[2], values[3]);
            crop.left = clamp(crop.left, 0, bitmap.getWidth());
            crop.top = clamp(crop.top, 0, bitmap.getHeight());
            crop.right = clamp(crop.right, crop.left, bitmap.getWidth());
            crop.bottom = clamp(crop.bottom, crop.top, bitmap.getHeight());
            invalidate();
        }

        private float scale() {
            return Math.min((float) getWidth() / bitmap.getWidth(),
                    (float) getHeight() / bitmap.getHeight());
        }

        private float offsetX() {
            return (getWidth() - bitmap.getWidth() * scale()) / 2f;
        }

        private float offsetY() {
            return (getHeight() - bitmap.getHeight() * scale()) / 2f;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (getWidth() == 0) return;
            float s = scale();
            canvas.save();
            canvas.translate(offsetX(), offsetY());
            canvas.scale(s, s);
            canvas.drawBitmap(bitmap, 0, 0, new Paint(Paint.FILTER_BITMAP_FLAG));
            canvas.restore();

            RectF view = new RectF(
                    crop.left * s + offsetX(), crop.top * s + offsetY(),
                    crop.right * s + offsetX(), crop.bottom * s + offsetY());
            Paint shade = new Paint();
            shade.setColor(Color.argb(150, 0, 0, 0));
            canvas.drawRect(0, 0, getWidth(), view.top, shade);
            canvas.drawRect(0, view.bottom, getWidth(), getHeight(), shade);
            canvas.drawRect(0, view.top, view.left, view.bottom, shade);
            canvas.drawRect(view.right, view.top, getWidth(), view.bottom, shade);
            Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
            border.setColor(ACCENT);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(3f);
            canvas.drawRect(view, border);
            Paint handle = new Paint(Paint.ANTI_ALIAS_FLAG);
            handle.setColor(ACCENT);
            float r = 16f;
            for (float[] corner : corners(view)) {
                canvas.drawCircle(corner[0], corner[1], r, handle);
            }
        }

        private float[][] corners(RectF r) {
            return new float[][]{{r.left, r.top}, {r.right, r.top},
                    {r.right, r.bottom}, {r.left, r.bottom}};
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            float s = scale();
            float bx = (event.getX() - offsetX()) / s;
            float by = (event.getY() - offsetY()) / s;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    float threshold = 48f / s;
                    dragCorner = -1;
                    float[][] pts = {{crop.left, crop.top}, {crop.right, crop.top},
                            {crop.right, crop.bottom}, {crop.left, crop.bottom}};
                    for (int i = 0; i < pts.length; i++) {
                        if (Math.hypot(bx - pts[i][0], by - pts[i][1]) < threshold) {
                            dragCorner = i;
                            break;
                        }
                    }
                    if (dragCorner < 0 && crop.contains(bx, by)) dragCorner = 4;
                    lastX = bx;
                    lastY = by;
                    // Keep the parent ScrollView from stealing the drag.
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (dragCorner < 0) return true;
                    float minSize = Math.min(bitmap.getWidth(),
                            bitmap.getHeight()) * 0.05f;
                    switch (dragCorner) {
                        case 0:
                            crop.left = clamp(bx, 0, crop.right - minSize);
                            crop.top = clamp(by, 0, crop.bottom - minSize);
                            break;
                        case 1:
                            crop.right = clamp(bx, crop.left + minSize,
                                    bitmap.getWidth());
                            crop.top = clamp(by, 0, crop.bottom - minSize);
                            break;
                        case 2:
                            crop.right = clamp(bx, crop.left + minSize,
                                    bitmap.getWidth());
                            crop.bottom = clamp(by, crop.top + minSize,
                                    bitmap.getHeight());
                            break;
                        case 3:
                            crop.left = clamp(bx, 0, crop.right - minSize);
                            crop.bottom = clamp(by, crop.top + minSize,
                                    bitmap.getHeight());
                            break;
                        case 4: {
                            float dx = bx - lastX;
                            float dy = by - lastY;
                            dx = clamp(dx, -crop.left,
                                    bitmap.getWidth() - crop.right);
                            dy = clamp(dy, -crop.top,
                                    bitmap.getHeight() - crop.bottom);
                            crop.offset(dx, dy);
                            break;
                        }
                        default:
                            break;
                    }
                    lastX = bx;
                    lastY = by;
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragCorner = -1;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(false);
                    }
                    performClick();
                    return true;
                default:
                    return true;
            }
        }

        private float clamp(float v, float min, float max) {
            return Math.max(min, Math.min(max, v));
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }
}
