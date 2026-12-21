package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Markup/annotation over a photo: freehand pen, arrow, rectangle,
 * circle, text label and measurement dimension lines, with colours,
 * stroke width, undo/redo and clear. Saving writes a
 * {@code <name>_markup.jpg} copy (the original — and the stamped
 * copy used as the drawing base — are untouched), records
 * {@code markup_file} and any measurements in the capture metadata,
 * and queues the copy for upload to the user's server.
 */
public class MarkupActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_CAPTURE_ID = "capture_id";

    private static final int BG = Color.rgb(0x11, 0x13, 0x16);
    private static final int CARD = Color.rgb(0x1C, 0x20, 0x26);
    private static final int TEXT = Color.rgb(0xEC, 0xEE, 0xF1);
    private static final int MUTED = Color.rgb(0x9A, 0xA3, 0xAF);
    private static final int ACCENT = Color.rgb(0xE0, 0x8A, 0x3C);

    enum Tool { PEN, ARROW, RECT, CIRCLE, TEXT, MEASURE }

    /** One annotation, in bitmap coordinates. */
    static final class Shape {
        Tool tool;
        int color;
        float width; // fraction of bitmap width
        final List<PointF> points = new ArrayList<>();
        String text = "";
        JSONObject measurement; // for MEASURE, filled on save prompt
    }

    private String projectId;
    private String captureId;
    private JSONObject capture;
    private Bitmap base;
    private DrawView drawView;
    private Tool tool = Tool.PEN;
    private int color = Color.rgb(0xE0, 0x3C, 0x3C);
    private float widthFraction = 0.006f;
    private final List<Shape> shapes = new ArrayList<>();
    private final List<Shape> redoStack = new ArrayList<>();
    private TextView status;
    private final java.util.Map<Tool, Button> toolButtons =
            new java.util.EnumMap<>(Tool.class);
    private final List<Button> colourButtons = new ArrayList<>();
    private final List<Integer> colourValues = new ArrayList<>();
    private Button widthButton;
    private Button undoButton;
    private Button redoButton;
    private Button clearButton;
    private Button saveButton;
    private boolean saving;
    private Shape pendingShape;
    /** Debounced async draft writes (see saveDraft). */
    private final java.util.concurrent.ScheduledExecutorService draftWriter =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
    private final Object draftLock = new Object();
    private Runnable pendingDraftWrite;
    private java.util.concurrent.ScheduledFuture<?> pendingDraftFuture;
    private int draftGeneration;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        captureId = getIntent().getStringExtra(EXTRA_CAPTURE_ID);
        setResult(RESULT_CANCELED);
        JSONObject project = projectId == null ? null
                : ProjectStore.load(this, projectId);
        capture = project == null || captureId == null ? null
                : ProjectStore.findCapture(project, captureId);
        if (capture == null) {
            toast("That capture is no longer on this phone.");
            finish();
            return;
        }
        // Decoded off the UI thread below, once the screen is up:
        // a 2560px decode in onCreate froze the transition (and
        // risked ANR on a slow/corrupt file) before anything drew.
        final File baseFile =
                ProjectStore.markupBaseFile(this, projectId, capture);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.addView(toolButton("Pen", Tool.PEN));
        tools.addView(toolButton("Arrow", Tool.ARROW));
        tools.addView(toolButton("Box", Tool.RECT));
        tools.addView(toolButton("Circle", Tool.CIRCLE));
        tools.addView(toolButton("Text", Tool.TEXT));
        tools.addView(toolButton("Measure", Tool.MEASURE));
        root.addView(tools);

        LinearLayout colours = new LinearLayout(this);
        colours.setOrientation(LinearLayout.HORIZONTAL);
        int[] palette = {Color.rgb(0xE0, 0x3C, 0x3C), Color.rgb(0xFF, 0xC1, 0x07),
                Color.rgb(0x2E, 0xCC, 0x71), Color.rgb(0x35, 0x98, 0xDB),
                Color.WHITE, Color.BLACK, ACCENT};
        String[] names = {"Red", "Yellow", "Green", "Blue", "White", "Black", "Orange"};
        for (int i = 0; i < palette.length; i++) {
            final int c = palette[i];
            Button b = smallButton("●");
            b.setTextColor(c);
            b.setContentDescription(names[i] + " colour");
            b.setOnClickListener(v -> {
                color = c;
                updateStatus(false);
            });
            colourButtons.add(b);
            colourValues.add(c);
            colours.addView(b);
        }
        widthButton = smallButton("Width");
        widthButton.setOnClickListener(v -> {
            widthFraction = widthFraction < 0.005f ? 0.006f
                    : widthFraction < 0.01f ? 0.012f : 0.003f;
            updateStatus(false);
        });
        colours.addView(widthButton);
        root.addView(colours);

        drawView = new DrawView(this);
        root.addView(drawView, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        status = new TextView(this);
        status.setTextColor(MUTED);
        status.setPadding(Ui.dp(this, 16), Ui.dp(this, 8),
                Ui.dp(this, 16), Ui.dp(this, 8));
        status.setTextSize(14);
        root.addView(status);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        undoButton = smallButton("Undo");
        undoButton.setOnClickListener(v -> {
            if (!shapes.isEmpty()) {
                redoStack.add(shapes.remove(shapes.size() - 1));
                drawView.invalidate();
                updateStatus(true);
            }
        });
        redoButton = smallButton("Redo");
        redoButton.setOnClickListener(v -> {
            if (!redoStack.isEmpty()) {
                shapes.add(redoStack.remove(redoStack.size() - 1));
                drawView.invalidate();
                updateStatus(true);
            }
        });
        clearButton = smallButton("Clear");
        clearButton.setOnClickListener(v -> {
            if (shapes.isEmpty()) return;
            new AlertDialog.Builder(this)
                    .setTitle("Clear all markup?")
                    .setMessage("Your drawing is removed from this "
                            + "screen. Undo can bring it back; the "
                            + "saved photo is not changed until you "
                            + "tap Save markup.")
                    .setPositiveButton("Clear", (d, w) -> {
                        redoStack.clear();
                        redoStack.addAll(shapes);
                        shapes.clear();
                        drawView.invalidate();
                        updateStatus(true);
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        });
        Button cancel = smallButton("Cancel");
        cancel.setOnClickListener(v -> {
            if (saving) {
                toast("Saving…");
                return;
            }
            deleteDraft(); // explicit discard; Back keeps the draft
            finish();
        });
        saveButton = smallButton("Save markup");
        saveButton.setTextColor(ACCENT);
        saveButton.setOnClickListener(v -> saveMarkup());
        actions.addView(undoButton);
        actions.addView(redoButton);
        actions.addView(clearButton);
        actions.addView(cancel);
        actions.addView(saveButton);
        root.addView(actions);

        setContentView(root);
        status.setText("Loading photo…");
        refreshToolUi();
        new Thread(() -> {
            Bitmap decoded = PhotoFiles.decodeDownsampled(baseFile, 2560);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    if (decoded != null && !decoded.isRecycled()) {
                        decoded.recycle();
                    }
                    return;
                }
                if (decoded == null) {
                    toast("Could not open this photo for markup. Go back "
                            + "and try another capture.");
                    finish();
                    return;
                }
                base = decoded;
                drawView.invalidate();
                if (restoreDraft()) {
                    toast("Restored unsaved markup draft — Save markup "
                            + "to keep it, Cancel to discard it.");
                }
                updateStatus(false);
                if (!capture.optString("markup_file").trim().isEmpty()) {
                    toast("Existing markup will be replaced; drawing "
                            + "starts from the stamped/original photo so "
                            + "annotations don't stack.");
                }
            });
        }).start();
    }

    @Override
    protected void onPause() {
        // A debounced draft write must land before backgrounding.
        flushDraft();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (pendingDraftFuture != null) {
            pendingDraftFuture.cancel(false);
            pendingDraftFuture = null;
            pendingDraftWrite = null;
        }
        draftWriter.shutdown();
        // While saving, the write thread is copying from base;
        // recycling here could crash it. It becomes garbage once
        // that thread finishes.
        if (!saving && base != null && !base.isRecycled()) base.recycle();
        super.onDestroy();
    }

    private Button toolButton(String label, Tool t) {
        Button b = smallButton(label);
        toolButtons.put(t, b);
        b.setOnClickListener(v -> {
            tool = t;
            updateStatus(false);
        });
        return b;
    }

    /** Selected tool/colour and undo/redo availability are visible,
     *  not just implied by the status line. */
    private void refreshToolUi() {
        for (java.util.Map.Entry<Tool, Button> e : toolButtons.entrySet()) {
            boolean selected = e.getKey() == tool;
            e.getValue().setBackgroundColor(selected ? ACCENT : CARD);
            e.getValue().setTextColor(selected ? Color.BLACK : TEXT);
        }
        for (int i = 0; i < colourButtons.size(); i++) {
            boolean selected = colourValues.get(i) == color;
            colourButtons.get(i).setBackgroundColor(selected
                    ? Color.rgb(0x3A, 0x42, 0x4E)
                    : Color.rgb(0x2A, 0x30, 0x38));
            colourButtons.get(i).setContentDescription(
                    colourButtons.get(i).getContentDescription() == null
                            ? "" : colourButtons.get(i)
                                    .getContentDescription().toString()
                                    .replace(", selected", "")
                            + (selected ? ", selected" : ""));
        }
        if (widthButton != null) {
            widthButton.setText(widthFraction < 0.005f ? "Width: thin"
                    : widthFraction < 0.01f ? "Width: med" : "Width: thick");
        }
        if (undoButton != null) {
            undoButton.setEnabled(!shapes.isEmpty() && !saving);
            undoButton.setAlpha(undoButton.isEnabled() ? 1f : 0.45f);
        }
        if (redoButton != null) {
            redoButton.setEnabled(!redoStack.isEmpty() && !saving);
            redoButton.setAlpha(redoButton.isEnabled() ? 1f : 0.45f);
        }
        if (clearButton != null) {
            clearButton.setEnabled(!shapes.isEmpty() && !saving);
            clearButton.setAlpha(clearButton.isEnabled() ? 1f : 0.45f);
        }
        if (saveButton != null) {
            saveButton.setEnabled(!saving && base != null);
            saveButton.setText(saving ? "Saving…" : "Save markup");
        }
    }

    private Button smallButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(TEXT);
        b.setBackgroundColor(CARD);
        b.setMinHeight(Ui.dp(this, 48));
        b.setMinimumHeight(Ui.dp(this, 48));
        b.setContentDescription(label);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(Ui.dp(this, 2), Ui.dp(this, 4),
                Ui.dp(this, 2), Ui.dp(this, 4));
        b.setLayoutParams(lp);
        return b;
    }

    // ---------- draft autosave (1.0.0) ----------
    // Shapes are serialised to filesDir/drafts/ after every shape
    // change (debounced, off the UI thread; flushed on pause), so
    // rotation (already
    // configChanges-handled), backgrounding and process death do not
    // lose unsaved annotations. Save and explicit Cancel delete the
    // draft; leaving with Back keeps it for next time.

    private File draftFile() {
        File dir = new File(getFilesDir(), "drafts");
        dir.mkdirs();
        // Hashed: captureId can come from imported metadata and
        // must never become a path.
        String key = Native.sha256Hex(
                String.valueOf(captureId).getBytes(
                        java.nio.charset.StandardCharsets.UTF_8))
                .substring(0, 32);
        return new File(dir, "markup-" + key + ".json");
    }

    private void saveDraft() {
        if (base == null) return;
        try {
            if (shapes.isEmpty()) {
                deleteDraft();
                return;
            }
            JSONArray array = new JSONArray();
            for (Shape shape : shapes) {
                JSONObject o = new JSONObject();
                o.put("tool", shape.tool.name());
                o.put("color", shape.color);
                o.put("width", shape.width);
                o.put("text", shape.text);
                JSONArray points = new JSONArray();
                for (PointF point : shape.points) {
                    points.put(point.x);
                    points.put(point.y);
                }
                o.put("points", points);
                if (shape.measurement != null) {
                    o.put("measurement", shape.measurement);
                }
                array.put(o);
            }
            JSONObject root = new JSONObject();
            root.put("capture_id", captureId);
            root.put("base_width", base.getWidth());
            root.put("base_height", base.getHeight());
            root.put("shapes", array);
            // Serialise here (cheap, snapshot-consistent), but the
            // fsync + .bak copy in writeText runs debounced on a
            // background thread instead of freezing the UI after
            // every stroke. flushDraft() on pause keeps the
            // process-death guarantee.
            final String text = root.toString();
            final File file = draftFile();
            final int generation;
            synchronized (draftLock) {
                generation = draftGeneration;
            }
            if (pendingDraftFuture != null) {
                pendingDraftFuture.cancel(false);
            }
            pendingDraftWrite = () -> {
                synchronized (draftLock) {
                    if (generation != draftGeneration) return;
                    try {
                        ProjectStore.writeText(file, text);
                    } catch (Exception ignored) {
                        // Best-effort; drawing is unaffected.
                    }
                }
            };
            pendingDraftFuture = draftWriter.schedule(
                    pendingDraftWrite, 250,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // Draft is best-effort; drawing itself is unaffected.
        }
    }

    private void flushDraft() {
        java.util.concurrent.ScheduledFuture<?> future = pendingDraftFuture;
        Runnable write = pendingDraftWrite;
        pendingDraftFuture = null;
        pendingDraftWrite = null;
        if (future == null || write == null) return;
        if (future.cancel(false)) {
            // Not started: run it now, before backgrounding, so a
            // process kill right after onPause cannot lose it.
            write.run();
        } else {
            try {
                future.get();
            } catch (Exception ignored) {
            }
        }
    }

    private boolean restoreDraft() {
        try {
            JSONObject root = ProjectStore.readJsonObject(draftFile());
            if (root == null
                    || !captureId.equals(root.optString("capture_id"))) {
                return false;
            }
            JSONArray array = root.optJSONArray("shapes");
            if (array == null || array.length() == 0) return false;
            // Coordinates are bitmap pixels: rescale if the base
            // image now decodes at a different size (file replaced).
            int draftW = root.optInt("base_width", base.getWidth());
            int draftH = root.optInt("base_height", base.getHeight());
            float scaleX = draftW > 0 ? (float) base.getWidth() / draftW : 1f;
            float scaleY = draftH > 0 ? (float) base.getHeight() / draftH : 1f;
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.optJSONObject(i);
                if (o == null) continue;
                Shape shape = new Shape();
                try {
                    shape.tool = Tool.valueOf(o.optString("tool", "PEN"));
                } catch (Exception e) {
                    shape.tool = Tool.PEN;
                }
                shape.color = o.optInt("color", color);
                shape.width = (float) o.optDouble("width", widthFraction);
                shape.text = o.optString("text");
                JSONArray points = o.optJSONArray("points");
                if (points != null) {
                    for (int j = 0; j + 1 < points.length(); j += 2) {
                        shape.points.add(new PointF(
                                (float) points.optDouble(j) * scaleX,
                                (float) points.optDouble(j + 1) * scaleY));
                    }
                }
                shape.measurement = o.optJSONObject("measurement");
                if (!shape.points.isEmpty()) shapes.add(shape);
            }
            if (!shapes.isEmpty() && drawView != null) {
                drawView.invalidate();
            }
            return !shapes.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private void deleteDraft() {
        if (pendingDraftFuture != null) {
            pendingDraftFuture.cancel(false);
            pendingDraftFuture = null;
            pendingDraftWrite = null;
        }
        // Generation bump under the same lock the writer holds, so
        // a queued/in-flight write can never resurrect a draft the
        // user just discarded (or one already saved).
        synchronized (draftLock) {
            draftGeneration++;
            try {
                draftFile().delete();
                new File(draftFile().getParentFile(),
                        draftFile().getName() + ".bak").delete();
            } catch (Exception ignored) {
            }
        }
    }

    private void updateStatus(boolean shapesChanged) {
        refreshToolUi();
        // Only shape mutations touch the draft: tool/colour/width
        // taps used to serialise every point and fsync the draft
        // file (plus its .bak) on the UI thread.
        if (shapesChanged) saveDraft();
        String widthName = widthFraction < 0.005f ? "thin"
                : widthFraction < 0.01f ? "medium" : "thick";
        status.setText("Tool: " + tool.name().toLowerCase(java.util.Locale.US)
                + " · " + widthName + " · " + shapes.size() + " annotation(s)"
                + (tool == Tool.MEASURE
                        ? " · drag a dimension line, then enter its value" : "")
                + (tool == Tool.TEXT ? " · tap where the label goes" : ""));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    /** Prompt for a text label at a bitmap point. */
    private void promptText(PointF at) {
        EditText input = new EditText(this);
        input.setHint("Label text");
        new AlertDialog.Builder(this)
                .setTitle("Text label")
                .setView(input)
                .setPositiveButton("Add", (d, w) -> {
                    String text = input.getText().toString().trim();
                    if (text.isEmpty()) return;
                    Shape shape = newShape(Tool.TEXT);
                    shape.points.add(at);
                    shape.text = text;
                    shapes.add(shape);
                    redoStack.clear();
                    drawView.invalidate();
                    updateStatus(true);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Prompt for the manual value of a measurement line. */
    private void promptMeasurement(Shape shape) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText label = new EditText(this);
        label.setHint("Label (e.g. Wall length)");
        EditText value = new EditText(this);
        value.setHint("Value (e.g. 2.4)");
        value.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        Spinner unit = new Spinner(this);
        String[] units = {"m", "cm", "mm", "ft", "in"};
        unit.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, units));
        form.addView(label);
        form.addView(value);
        form.addView(unit);
        new AlertDialog.Builder(this)
                .setTitle("Measurement")
                .setMessage("Enter the dimension you measured on site. "
                        + "SiteCam does not estimate it from the photo.")
                .setView(form)
                .setPositiveButton("Add", (d, w) -> {
                    double parsed;
                    try {
                        parsed = Double.parseDouble(value.getText().toString().trim());
                    } catch (Exception e) {
                        pendingShape = null;
                        toast("Enter a numeric value; measurement discarded.");
                        drawView.invalidate();
                        return;
                    }
                    if (!(parsed > 0) || Double.isInfinite(parsed)) {
                        pendingShape = null;
                        toast("Value must be positive; measurement discarded.");
                        drawView.invalidate();
                        return;
                    }
                    String unitName = units[unit.getSelectedItemPosition()];
                    shape.text = (label.getText().toString().trim().isEmpty()
                            ? "" : label.getText().toString().trim() + ": ")
                            + trimNumber(parsed) + " " + unitName;
                    try {
                        JSONObject m = new JSONObject();
                        m.put("id", UUID.randomUUID().toString());
                        m.put("label", label.getText().toString().trim());
                        m.put("value", parsed);
                        m.put("unit", unitName);
                        PointF a = shape.points.get(0);
                        PointF b = shape.points.get(1);
                        m.put("x1", clamp01(a.x / base.getWidth()));
                        m.put("y1", clamp01(a.y / base.getHeight()));
                        m.put("x2", clamp01(b.x / base.getWidth()));
                        m.put("y2", clamp01(b.y / base.getHeight()));
                        shape.measurement = m;
                    } catch (Exception ignored) {
                    }
                    pendingShape = null;
                    shapes.add(shape);
                    redoStack.clear();
                    drawView.invalidate();
                    updateStatus(true);
                })
                .setNegativeButton("Discard", (d, w) -> {
                    pendingShape = null;
                    drawView.invalidate();
                })
                .setCancelable(false)
                .show();
    }

    private static double clamp01(float v) {
        return Math.max(0, Math.min(1, v));
    }

    private static String trimNumber(double v) {
        String s = String.format(java.util.Locale.US, "%.3f", v);
        while (s.contains(".") && s.endsWith("0")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private Shape newShape(Tool t) {
        Shape shape = new Shape();
        shape.tool = t;
        shape.color = color;
        shape.width = widthFraction;
        return shape;
    }

    private void saveMarkup() {
        if (saving || base == null) return;
        if (shapes.isEmpty()) {
            toast("Draw something first, or Cancel.");
            return;
        }
        saving = true;
        refreshToolUi();
        // Snapshot: drawing/undo during the write must not change
        // what is rendered or recorded.
        List<Shape> snapshot = new ArrayList<>(shapes);
        String markupName = PhotoFiles.markupName(capture.optString("file_name"));
        File out = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), markupName);
        new Thread(() -> {
            boolean ok = false;
            try {
                Bitmap rendered = base.copy(Bitmap.Config.ARGB_8888, true);
                if (rendered != null) {
                    Canvas canvas = new Canvas(rendered);
                    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                    Path path = new Path();
                    RectF rect = new RectF();
                    for (Shape shape : snapshot) {
                        drawShape(canvas, shape, 1f, 0f, 0f,
                                paint, path, rect);
                    }
                    ok = PhotoFiles.writeJpeg(rendered, out, 92);
                    rendered.recycle();
                }
            } catch (Throwable e) {
                ok = false;
            }
            if (!ok) {
                runOnUiThread(() -> {
                    saving = false;
                    refreshToolUi();
                    toast("Could not write markup copy — check storage.");
                });
                return;
            }
            try {
                JSONObject patch = new JSONObject();
                patch.put("markup_file", markupName);
                // Measurements drawn now replace the stored set, matching
                // the replaced markup image.
                JSONArray measurements = new JSONArray();
                for (Shape shape : snapshot) {
                    if (shape.tool == Tool.MEASURE && shape.measurement != null) {
                        measurements.put(shape.measurement);
                    }
                }
                patch.put("measurements", measurements);
                JSONObject updated = ProjectStore.updateCapture(
                        this, projectId, captureId, patch);
                if (updated == null) {
                    throw new IllegalStateException("capture not found");
                }
                ProjectStore.maybeAutoUpload(this, projectId, updated);
                deleteDraft();
                runOnUiThread(() -> {
                    setResult(RESULT_OK);
                    toast("Markup saved as " + markupName
                            + " (original untouched).");
                    finish();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    saving = false;
                    refreshToolUi();
                    toast("Markup written but metadata failed"
                            + (e.getMessage() == null ? "."
                                    : ": " + e.getMessage()));
                });
            }
        }).start();
    }

    /** Draw one shape; scale/offset map bitmap coords to the canvas. */
    // Paint/Path/RectF are caller-owned scratch (UI thread and the
    // save thread draw concurrently; neither may share them).
    // Allocating them per shape per frame was GC churn while
    // drawing over a full-screen bitmap.
    private void drawShape(Canvas canvas, Shape shape, float scale,
                           float offsetX, float offsetY,
                           Paint paint, Path path, RectF rect) {
        if (shape.points.isEmpty() || base == null) return;
        paint.setColor(shape.color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        float stroke = Math.max(2f, shape.width * base.getWidth() * scale);
        paint.setStrokeWidth(stroke);

        PointF a = map(shape.points.get(0), scale, offsetX, offsetY);
        switch (shape.tool) {
            case PEN: {
                path.reset();
                path.moveTo(a.x, a.y);
                for (int i = 1; i < shape.points.size(); i++) {
                    PointF p = shape.points.get(i);
                    path.lineTo(p.x * scale + offsetX,
                            p.y * scale + offsetY);
                }
                if (shape.points.size() == 1) path.lineTo(a.x + 0.1f, a.y);
                canvas.drawPath(path, paint);
                break;
            }
            case ARROW:
            case MEASURE: {
                if (shape.points.size() < 2) break;
                PointF b = map(shape.points.get(1), scale, offsetX, offsetY);
                canvas.drawLine(a.x, a.y, b.x, b.y, paint);
                double angle = Math.atan2(b.y - a.y, b.x - a.x);
                float head = Math.max(14f * scale, stroke * 4f);
                if (shape.tool == Tool.ARROW) {
                    for (double spread : new double[]{2.65, -2.65}) {
                        canvas.drawLine(b.x, b.y,
                                b.x + (float) (head * Math.cos(angle + spread)),
                                b.y + (float) (head * Math.sin(angle + spread)),
                                paint);
                    }
                } else {
                    // Dimension ticks perpendicular at both ends + label.
                    double perp = angle + Math.PI / 2;
                    float tick = head * 0.7f;
                    for (PointF end : new PointF[]{a, b}) {
                        canvas.drawLine(
                                end.x - (float) (tick * Math.cos(perp)),
                                end.y - (float) (tick * Math.sin(perp)),
                                end.x + (float) (tick * Math.cos(perp)),
                                end.y + (float) (tick * Math.sin(perp)), paint);
                    }
                    drawLabel(canvas, shape, (a.x + b.x) / 2f,
                            (a.y + b.y) / 2f - head * 0.6f, scale);
                }
                break;
            }
            case RECT: {
                if (shape.points.size() < 2) break;
                PointF b = map(shape.points.get(1), scale, offsetX, offsetY);
                canvas.drawRect(Math.min(a.x, b.x), Math.min(a.y, b.y),
                        Math.max(a.x, b.x), Math.max(a.y, b.y), paint);
                break;
            }
            case CIRCLE: {
                if (shape.points.size() < 2) break;
                PointF b = map(shape.points.get(1), scale, offsetX, offsetY);
                rect.set(Math.min(a.x, b.x), Math.min(a.y, b.y),
                        Math.max(a.x, b.x), Math.max(a.y, b.y));
                canvas.drawOval(rect, paint);
                break;
            }
            case TEXT:
                drawLabel(canvas, shape, a.x, a.y, scale);
                break;
        }
    }

    private void drawLabel(Canvas canvas, Shape shape, float x, float y, float scale) {
        if (shape.text.isEmpty()) return;
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        float size = Math.max(18f, base.getWidth() * 0.035f) * scale;
        text.setTextSize(size);
        text.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        float w = text.measureText(shape.text);
        // Keep the label on the canvas instead of running off the
        // edge when placed near the right/top border.
        x = Math.max(0, Math.min(x, Math.max(0, canvas.getWidth() - w)));
        y = Math.max(size, Math.min(y, canvas.getHeight()));
        Paint bg = new Paint();
        bg.setColor(Color.argb(190, 0, 0, 0));
        float pad = size * 0.3f;
        canvas.drawRect(x - pad, y - size - pad, x + w + pad, y + pad, bg);
        text.setColor(shape.color);
        canvas.drawText(shape.text, x, y, text);
    }

    private static PointF map(PointF p, float scale, float ox, float oy) {
        return new PointF(p.x * scale + ox, p.y * scale + oy);
    }

    /** Canvas view: photo fitted, annotations drawn over it. */
    private final class DrawView extends View {
        private final Paint bitmapPaint =
                new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Paint shapePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shapePath = new Path();
        private final RectF shapeRect = new RectF();
        private final android.graphics.Rect dirty =
                new android.graphics.Rect();
        private Shape current;
        private float scale = 1f;
        private float offsetX;
        private float offsetY;

        DrawView(Context context) {
            super(context);
            setBackgroundColor(BG);
        }

        private void computeFit() {
            if (base == null || getWidth() == 0 || getHeight() == 0) return;
            scale = Math.min((float) getWidth() / base.getWidth(),
                    (float) getHeight() / base.getHeight());
            offsetX = (getWidth() - base.getWidth() * scale) / 2f;
            offsetY = (getHeight() - base.getHeight() * scale) / 2f;
        }

        private PointF toBitmap(float x, float y) {
            computeFit();
            float bx = (x - offsetX) / scale;
            float by = (y - offsetY) / scale;
            return new PointF(
                    Math.max(0, Math.min(base.getWidth(), bx)),
                    Math.max(0, Math.min(base.getHeight(), by)));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (base == null) return;
            computeFit();
            canvas.save();
            canvas.translate(offsetX, offsetY);
            canvas.scale(scale, scale);
            canvas.drawBitmap(base, 0, 0, bitmapPaint);
            canvas.restore();
            for (Shape shape : shapes) {
                drawShape(canvas, shape, scale, offsetX, offsetY,
                        shapePaint, shapePath, shapeRect);
            }
            if (pendingShape != null) {
                drawShape(canvas, pendingShape, scale, offsetX, offsetY,
                        shapePaint, shapePath, shapeRect);
            }
            if (current != null) {
                drawShape(canvas, current, scale, offsetX, offsetY,
                        shapePaint, shapePath, shapeRect);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (saving || base == null) return true;
            PointF at = toBitmap(event.getX(), event.getY());
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_POINTER_DOWN:
                    // Second finger: abandon the stroke rather than
                    // drawing a jump line.
                    current = null;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_DOWN:
                    if (tool == Tool.TEXT) {
                        promptText(at);
                        return true;
                    }
                    current = newShape(tool);
                    current.points.add(at);
                    if (tool != Tool.PEN) current.points.add(at);
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (current == null) return true;
                    if (current.tool == Tool.PEN) {
                        PointF last = current.points.get(current.points.size() - 1);
                        if (Math.hypot(at.x - last.x, at.y - last.y)
                                > base.getWidth() * 0.002f) {
                            current.points.add(at);
                            // Repaint only the new segment's bounds
                            // (plus stroke width), not the whole
                            // photo + every shape, per move event.
                            // No new point = no repaint at all.
                            computeFit();
                            float pad = Math.max(24f, current.width
                                    * base.getWidth() * scale);
                            dirty.set(
                                    (int) (Math.min(last.x, at.x) * scale
                                            + offsetX - pad),
                                    (int) (Math.min(last.y, at.y) * scale
                                            + offsetY - pad),
                                    (int) (Math.max(last.x, at.x) * scale
                                            + offsetX + pad) + 1,
                                    (int) (Math.max(last.y, at.y) * scale
                                            + offsetY + pad) + 1);
                            invalidate(dirty);
                        }
                    } else {
                        current.points.set(1, at);
                        invalidate();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    // System cancelled the gesture: discard, don't
                    // commit a shape (or open the measure prompt).
                    current = null;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_UP:
                    if (current == null) return true;
                    Shape done = current;
                    current = null;
                    boolean tiny = done.tool != Tool.PEN && done.points.size() >= 2
                            && Math.hypot(done.points.get(1).x - done.points.get(0).x,
                                    done.points.get(1).y - done.points.get(0).y)
                                    < base.getWidth() * 0.01f;
                    if (tiny) {
                        invalidate();
                        return true;
                    }
                    if (done.tool == Tool.MEASURE) {
                        // Held out of `shapes` until a value is
                        // entered, but drawn meanwhile so the user
                        // can see the line they are labelling.
                        pendingShape = done;
                        invalidate();
                        promptMeasurement(done);
                    } else {
                        shapes.add(done);
                        redoStack.clear();
                        invalidate();
                        updateStatus(true);
                    }
                    performClick();
                    return true;
                default:
                    return true;
            }
        }

        @Override
        public boolean performClick() {
            return super.performClick();
        }
    }
}
