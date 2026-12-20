package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Signature sign-off: draw on the canvas, add the signer's name, and
 * the PNG is saved into the project folder and attached to the
 * project (and to an invoice/estimate when launched from one). It
 * then appears in PDF/HTML reports and invoice documents.
 */
public class SignatureActivity extends Activity {
    public static final String EXTRA_PROJECT_ID = "project_id";
    public static final String EXTRA_INVOICE_ID = "invoice_id";
    public static final String EXTRA_CONTEXT = "context";

    private String projectId;
    private String invoiceId;
    private String contextLabel;
    private DrawView drawView;
    private EditText nameField;
    private boolean saving;

    /** White signing pad; strokes kept as paths so clear/save are exact. */
    private static final class DrawView extends View {
        final List<Path> strokes = new ArrayList<>();
        /** Stroke points, for instance-state restore. */
        final List<List<float[]>> strokePoints = new ArrayList<>();
        private Path current;
        private List<float[]> currentPoints;
        private int activePointer = -1;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        DrawView(Activity activity) {
            super(activity);
            setBackgroundColor(Color.WHITE);
            paint.setColor(Color.BLACK);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(6f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    // The pad sits in a ScrollView: without this,
                    // vertical strokes scroll the page instead.
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(
                                true);
                    }
                    activePointer = event.getPointerId(0);
                    float x = event.getX();
                    float y = event.getY();
                    current = new Path();
                    current.moveTo(x, y);
                    strokes.add(current);
                    currentPoints = new ArrayList<>();
                    currentPoints.add(new float[]{x, y});
                    strokePoints.add(currentPoints);
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    int index = event.findPointerIndex(activePointer);
                    if (current != null && index >= 0) {
                        for (int h = 0; h < event.getHistorySize();
                                h++) {
                            float hx = event.getHistoricalX(index, h);
                            float hy = event.getHistoricalY(index, h);
                            current.lineTo(hx, hy);
                            currentPoints.add(new float[]{hx, hy});
                        }
                        float x = event.getX(index);
                        float y = event.getY(index);
                        current.lineTo(x, y);
                        currentPoints.add(new float[]{x, y});
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (current != null
                            && event.getActionMasked()
                                    == MotionEvent.ACTION_UP) {
                        float x = event.getX();
                        float y = event.getY();
                        current.lineTo(x + 0.1f, y + 0.1f);
                        currentPoints.add(
                                new float[]{x + 0.1f, y + 0.1f});
                    }
                    current = null;
                    currentPoints = null;
                    activePointer = -1;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(
                                false);
                    }
                    performClick();
                    break;
                }
                default:
                    break;
            }
            invalidate();
            return true;
        }

        /** Total ink: points and bounding box inside the pad. */
        boolean hasInk() {
            if (getWidth() <= 0 || getHeight() <= 0) return false;
            int points = 0;
            float minX = Float.MAX_VALUE;
            float minY = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE;
            float maxY = -Float.MAX_VALUE;
            for (List<float[]> stroke : strokePoints) {
                for (float[] point : stroke) {
                    points++;
                    minX = Math.min(minX, point[0]);
                    minY = Math.min(minY, point[1]);
                    maxX = Math.max(maxX, point[0]);
                    maxY = Math.max(maxY, point[1]);
                }
            }
            return points >= 2
                    && maxX >= 0 && minX <= getWidth()
                    && maxY >= 0 && minY <= getHeight()
                    && (maxX - minX) + (maxY - minY) > 4f;
        }

        void restorePoints(List<List<float[]>> saved) {
            strokes.clear();
            strokePoints.clear();
            for (List<float[]> stroke : saved) {
                if (stroke.isEmpty()) continue;
                Path path = new Path();
                path.moveTo(stroke.get(0)[0], stroke.get(0)[1]);
                for (int i = 1; i < stroke.size(); i++) {
                    path.lineTo(stroke.get(i)[0], stroke.get(i)[1]);
                }
                strokes.add(path);
                strokePoints.add(new ArrayList<>(stroke));
            }
            invalidate();
        }

        @Override
        public boolean performClick() {
            super.performClick();
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            for (Path stroke : strokes) canvas.drawPath(stroke, paint);
        }

        void clear() {
            strokes.clear();
            strokePoints.clear();
            current = null;
            currentPoints = null;
            invalidate();
        }

        Bitmap render() {
            int w = Math.max(1, getWidth());
            int h = Math.max(1, getHeight());
            Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.WHITE);
            for (Path stroke : strokes) canvas.drawPath(stroke, paint);
            return bitmap;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        invoiceId = getIntent().getStringExtra(EXTRA_INVOICE_ID);
        contextLabel = getIntent().getStringExtra(EXTRA_CONTEXT);
        if (contextLabel == null) contextLabel = "";

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scroll.addView(root);
        setContentView(scroll);

        Ui.screenHeader(this, root, "Sign-off", v -> finish());
        if (!contextLabel.isEmpty()) {
            root.addView(Ui.text(this, contextLabel, 15, Ui.MUTED));
        }
        root.addView(Ui.text(this, "Ask the client to sign in the box "
                + "below with a finger, then tap Save sign-off.", 14, Ui.MUTED));
        drawView = new DrawView(this);
        drawView.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 220)));
        root.addView(drawView);
        nameField = Ui.field(this, root, "Signer's name", "");
        root.addView(Ui.button(this, "Clear signature", v -> drawView.clear()));
        root.addView(Ui.primaryButton(this, "Save sign-off", v -> save()));
        root.addView(Ui.button(this, "Cancel", v -> finish()));
        if (savedInstanceState != null) {
            nameField.setText(savedInstanceState.getString(
                    "signer_name", ""));
            float[] flat = savedInstanceState.getFloatArray("strokes");
            int[] counts = savedInstanceState.getIntArray(
                    "stroke_counts");
            if (flat != null && counts != null) {
                List<List<float[]>> saved = new ArrayList<>();
                int offset = 0;
                for (int count : counts) {
                    List<float[]> stroke = new ArrayList<>();
                    for (int i = 0; i < count
                            && offset + 1 < flat.length; i++) {
                        stroke.add(new float[]{flat[offset],
                                flat[offset + 1]});
                        offset += 2;
                    }
                    saved.add(stroke);
                }
                drawView.restorePoints(saved);
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (nameField != null) {
            outState.putString("signer_name",
                    nameField.getText().toString());
        }
        if (drawView != null) {
            int total = 0;
            int[] counts = new int[drawView.strokePoints.size()];
            for (int i = 0; i < counts.length; i++) {
                counts[i] = drawView.strokePoints.get(i).size();
                total += counts[i];
            }
            float[] flat = new float[total * 2];
            int offset = 0;
            for (List<float[]> stroke : drawView.strokePoints) {
                for (float[] point : stroke) {
                    flat[offset++] = point[0];
                    flat[offset++] = point[1];
                }
            }
            outState.putFloatArray("strokes", flat);
            outState.putIntArray("stroke_counts", counts);
        }
    }

    private void save() {
        if (saving) return;
        String name = nameField.getText().toString().trim();
        if (name.length() > 200) name = name.substring(0, 200);
        if (name.isEmpty()) {
            toast("Add the signer's name first.");
            return;
        }
        if (drawView.strokes.isEmpty() || !drawView.hasInk()) {
            toast("Draw a signature first.");
            return;
        }
        saving = true;
        JSONObject project = ProjectStore.load(this, projectId);
        if (project == null) {
            saving = false;
            toast("Project not found.");
            finish();
            return;
        }
        if (invoiceId != null && !invoiceId.isEmpty()) {
            boolean found = false;
            JSONArray invoices = project.optJSONArray("invoices");
            if (invoices != null) {
                for (int i = 0; i < invoices.length(); i++) {
                    JSONObject invoice = invoices.optJSONObject(i);
                    if (invoice != null && invoiceId.equals(
                            invoice.optString("id"))) {
                        found = true;
                    }
                }
            }
            if (!found) {
                saving = false;
                toast("That invoice no longer exists — sign-off "
                        + "not saved.");
                return;
            }
        }
        File file = null;
        try {
            String fileName = "signature_"
                    + UUID.randomUUID() + ".png";
            file = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), fileName);
            Bitmap bitmap = drawView.render();
            boolean ok;
            try (FileOutputStream out = new FileOutputStream(file)) {
                ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            } finally {
                bitmap.recycle();
            }
            if (!ok || !file.isFile() || file.length() == 0) {
                file.delete();
                saving = false;
                toast("Could not save the signature image.");
                return;
            }
            JSONObject signoff = new JSONObject();
            String signoffId = UUID.randomUUID().toString();
            signoff.put("id", signoffId);
            signoff.put("name", name);
            signoff.put("signed_at", System.currentTimeMillis() / 1000);
            signoff.put("signature_file", fileName);
            signoff.put("context", contextLabel);
            JSONArray signoffs = project.optJSONArray("signoffs");
            if (signoffs == null) {
                signoffs = new JSONArray();
                project.put("signoffs", signoffs);
            }
            signoffs.put(signoff);
            if (invoiceId != null && !invoiceId.isEmpty()) {
                JSONArray invoices = project.optJSONArray("invoices");
                if (invoices != null) {
                    for (int i = 0; i < invoices.length(); i++) {
                        JSONObject invoice = invoices.optJSONObject(i);
                        if (invoice != null && invoiceId.equals(
                                invoice.optString("id"))) {
                            invoice.put("signoff_id", signoffId);
                        }
                    }
                }
            }
            ActivityLog.append(this, project, "project",
                    "Sign-off recorded for " + name
                            + (contextLabel.isEmpty() ? ""
                                    : " (" + contextLabel + ")"), "");
            ProjectStore.save(this, project);
            if (ServerSettings.load(this).autoUpload) {
                UploadQueue.enqueueFile(this, projectId, fileName);
                UploadQueue.process(this, false);
            }
            toast("Sign-off saved for " + name + ".");
            finish();
        } catch (Exception e) {
            if (file != null) file.delete();
            saving = false;
            toast("Could not save sign-off: " + e.getMessage());
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
