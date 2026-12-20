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

    private static final int BG = Color.rgb(0x11, 0x13, 0x16);
    private static final int CARD = Color.rgb(0x1C, 0x20, 0x26);
    private static final int TEXT = Color.rgb(0xEC, 0xEE, 0xF1);
    private static final int MUTED = Color.rgb(0x9A, 0xA3, 0xAF);
    private static final int ACCENT = Color.rgb(0xE0, 0x8A, 0x3C);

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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        fileName = getIntent().getStringExtra(EXTRA_FILE_NAME);
        takenAt = getIntent().getLongExtra(EXTRA_TAKEN_AT,
                System.currentTimeMillis() / 1000);
        setResult(RESULT_OK);
        File file = new File(ProjectStore.projectDir(this, projectId), fileName);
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
        root.setPadding(24, 16, 24, 16);

        TextView title = new TextView(this);
        title.setText("Scan document");
        title.setTextColor(TEXT);
        title.setTextSize(20);
        root.addView(title);
        TextView hint = new TextView(this);
        hint.setText("Drag the corners to the page edges. The crop is "
                + "rectangular (no perspective correction).");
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
        enhanceBox.setText("Enhance (grayscale + contrast)");
        enhanceBox.setTextColor(TEXT);
        enhanceBox.setChecked(true);
        root.addView(enhanceBox);

        noteInput = field("Note (e.g. Delivery note for boiler)");
        tagsInput = field("Tags, comma separated (e.g. document, invoice)");
        documentTextInput = field("Document text — type/paste it here "
                + "(no on-device OCR is bundled; SiteCam does not fake it)");
        documentTextInput.setMinLines(2);
        root.addView(noteInput);
        root.addView(tagsInput);
        root.addView(documentTextInput);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button cancel = button("Cancel");
        cancel.setOnClickListener(v -> {
            discardOriginal();
            finish();
        });
        Button save = button("Save document");
        save.setTextColor(ACCENT);
        save.setOnClickListener(v -> saveDocument());
        actions.addView(cancel);
        actions.addView(save);
        root.addView(actions);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        // Crop view needs a bounded height inside the scroll view.
        cropView.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                Math.round(420 * getResources().getDisplayMetrics().density)));
        scroll.addView(root);
        setContentView(scroll);
    }

    private Button button(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(TEXT);
        b.setBackgroundColor(CARD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(4, 8, 4, 8);
        b.setLayoutParams(lp);
        return b;
    }

    private EditText field(String hint) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        return input;
    }

    private void rotateBitmap() {
        android.graphics.Matrix matrix = new android.graphics.Matrix();
        matrix.postRotate(90);
        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0,
                bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        bitmap = rotated;
        cropView.resetCrop();
        cropView.invalidate();
    }

    private void discardOriginal() {
        if (saved) return;
        File file = new File(ProjectStore.projectDir(this, projectId), fileName);
        if (file.exists()) file.delete();
    }

    @Override
    public void onBackPressed() {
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
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    private void saveDocument() {
        RectF crop = cropView.cropInBitmap();
        int x = Math.max(0, Math.round(crop.left));
        int y = Math.max(0, Math.round(crop.top));
        int w = Math.min(bitmap.getWidth() - x, Math.round(crop.width()));
        int h = Math.min(bitmap.getHeight() - y, Math.round(crop.height()));
        if (w < 16 || h < 16) {
            Toast.makeText(this, "Crop area is too small.", Toast.LENGTH_LONG).show();
            return;
        }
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
                boolean ok = PhotoFiles.writeJpeg(output, new File(dir, scanName), 92);
                if (output != cropped) output.recycle();
                if (!ok) {
                    runOnUiThread(() -> Toast.makeText(this,
                            "Could not write scan copy.", Toast.LENGTH_LONG).show());
                    return;
                }
                JSONObject project = ProjectStore.load(this, projectId);
                if (project == null) return;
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
                capture.put("sha256", Native.sha256Hex(
                        ProjectStore.readBytes(new File(dir, fileName))));
                JSONArray captures = project.optJSONArray("captures");
                if (captures == null) {
                    captures = new JSONArray();
                    project.put("captures", captures);
                }
                capture.put("thumbnail_file", "");
                capture.put("original_removed", false);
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
                    Toast.makeText(this, "Document saved as " + scanName
                            + " (original kept).", Toast.LENGTH_LONG).show();
                    finish();
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Could not save document: " + e.getMessage(),
                        Toast.LENGTH_LONG).show());
            }
        }).start();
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
