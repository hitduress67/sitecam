package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Bundle;
import android.text.InputFilter;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
    private TextView status;
    private Button saveButton;
    private boolean saving;

    /**
     * White signing pad; strokes kept as paths so clear/save are
     * exact. Points are stored normalised to the pad (0..1) so a
     * signature survives rotation/resize at the same relative
     * position, and total points/strokes are capped so a stuck
     * finger or scribble attack cannot grow memory or the
     * instance-state bundle without bound.
     */
    private static final class DrawView extends View {
        static final int MAX_POINTS = 5000;
        static final int MAX_STROKES = 200;
        final List<Path> strokes = new ArrayList<>();
        /** Normalised stroke points, for instance-state restore. */
        final List<List<float[]>> strokePoints = new ArrayList<>();
        private Path current;
        private List<float[]> currentPoints;
        private int activePointer = -1;
        private int totalPoints;
        private boolean capNotified;
        Runnable onCapReached;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        DrawView(Activity activity) {
            super(activity);
            setBackgroundColor(Color.WHITE);
            setContentDescription("Signature pad. Draw the "
                    + "signature with a finger.");
            paint.setColor(Color.BLACK);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(6f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        private float[] normalised(float x, float y) {
            float nx = getWidth() <= 0 ? 0
                    : Math.max(0f, Math.min(1f, x / getWidth()));
            float ny = getHeight() <= 0 ? 0
                    : Math.max(0f, Math.min(1f, y / getHeight()));
            return new float[]{nx, ny};
        }

        private boolean addPoint(float x, float y, boolean force) {
            if (current == null || currentPoints == null) return false;
            if (totalPoints >= MAX_POINTS) {
                if (!capNotified) {
                    capNotified = true;
                    if (onCapReached != null) onCapReached.run();
                }
                return false;
            }
            float[] point = normalised(x, y);
            if (!force && !currentPoints.isEmpty()) {
                float[] last = currentPoints.get(
                        currentPoints.size() - 1);
                float dx = (point[0] - last[0]) * getWidth();
                float dy = (point[1] - last[1]) * getHeight();
                // Downsample sub-2px jitter: same ink, far fewer
                // points to store and restore.
                if (dx * dx + dy * dy < 4f) return false;
            }
            currentPoints.add(point);
            totalPoints++;
            float px = point[0] * getWidth();
            float py = point[1] * getHeight();
            if (currentPoints.size() == 1) current.moveTo(px, py);
            else current.lineTo(px, py);
            return true;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    if (strokePoints.size() >= MAX_STROKES
                            || totalPoints >= MAX_POINTS) {
                        if (onCapReached != null) onCapReached.run();
                        return true;
                    }
                    // The pad sits in a ScrollView: without this,
                    // vertical strokes scroll the page instead.
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(
                                true);
                    }
                    activePointer = event.getPointerId(0);
                    current = new Path();
                    strokes.add(current);
                    currentPoints = new ArrayList<>();
                    strokePoints.add(currentPoints);
                    addPoint(event.getX(), event.getY(), true);
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    int index = event.findPointerIndex(activePointer);
                    if (current != null && index >= 0) {
                        for (int h = 0; h < event.getHistorySize();
                                h++) {
                            addPoint(event.getHistoricalX(index, h),
                                    event.getHistoricalY(index, h),
                                    false);
                        }
                        addPoint(event.getX(index),
                                event.getY(index), false);
                    }
                    break;
                }
                case MotionEvent.ACTION_UP: {
                    int index = event.findPointerIndex(activePointer);
                    if (current != null && index >= 0) {
                        // A tap must still leave a dot.
                        addPoint(event.getX(index) + 0.1f,
                                event.getY(index) + 0.1f, true);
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
                case MotionEvent.ACTION_CANCEL: {
                    // Interrupted stroke (call, gesture takeover):
                    // discard the partial stroke rather than
                    // signing with half a line the signer did not
                    // finish.
                    if (current != null && !strokes.isEmpty()) {
                        strokes.remove(strokes.size() - 1);
                        List<float[]> dropped = strokePoints.remove(
                                strokePoints.size() - 1);
                        totalPoints -= dropped.size();
                    }
                    current = null;
                    currentPoints = null;
                    activePointer = -1;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(
                                false);
                    }
                    break;
                }
                default:
                    // Extra fingers (ACTION_POINTER_DOWN etc.) are
                    // ignored: one signing finger only.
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
            // Normalised extents: a dot or a 2px wiggle is not a
            // signature.
            return points >= 2
                    && (maxX - minX) * getWidth()
                            + (maxY - minY) * getHeight() > 12f;
        }

        void restorePoints(List<List<float[]>> saved) {
            strokes.clear();
            strokePoints.clear();
            totalPoints = 0;
            for (List<float[]> stroke : saved) {
                if (stroke.isEmpty()
                        || strokePoints.size() >= MAX_STROKES) {
                    continue;
                }
                List<float[]> copy = new ArrayList<>();
                for (float[] point : stroke) {
                    if (totalPoints >= MAX_POINTS) break;
                    copy.add(new float[]{
                            Math.max(0f, Math.min(1f, point[0])),
                            Math.max(0f, Math.min(1f, point[1]))});
                    totalPoints++;
                }
                if (!copy.isEmpty()) strokePoints.add(copy);
            }
            rebuildPaths();
            invalidate();
        }

        private void rebuildPaths() {
            strokes.clear();
            for (List<float[]> stroke : strokePoints) {
                Path path = new Path();
                for (int i = 0; i < stroke.size(); i++) {
                    float px = stroke.get(i)[0] * getWidth();
                    float py = stroke.get(i)[1] * getHeight();
                    if (i == 0) path.moveTo(px, py);
                    else path.lineTo(px, py);
                }
                strokes.add(path);
            }
            current = null;
            currentPoints = null;
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            // Normalised points re-project onto the new size.
            if (w > 0 && h > 0 && !strokePoints.isEmpty()) {
                rebuildPaths();
            }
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
            totalPoints = 0;
            capNotified = false;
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
        if (AppLock.isEnabled(this)) {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SECURE);
        }
        AppLock.install(getApplication());
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        invoiceId = getIntent().getStringExtra(EXTRA_INVOICE_ID);
        // Context comes from the launching screen (and ultimately
        // from project data): strip controls/bidi spoofing and cap
        // it before it is shown or stored on the sign-off.
        contextLabel = CrewStore.cleanText(
                getIntent().getStringExtra(EXTRA_CONTEXT), 200);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scroll.addView(root);
        setContentView(scroll);

        Ui.screenHeader(this, root, "Sign-off", v -> finish());
        if (!CrewStore.canWrite(this)) {
            // Read-only profiles must not record sign-offs, even
            // if some other screen launches this one. Explain
            // instead of showing a pad that cannot save.
            root.addView(Ui.text(this,
                    "You are signed in as "
                            + CrewStore.describeCurrent(this)
                            + ", a read-only profile, so sign-offs "
                            + "cannot be recorded. Ask a crew or "
                            + "admin profile to record the sign-off.",
                    15, Ui.MUTED));
            root.addView(Ui.button(this, "← Back", v -> finish()));
            return;
        }
        if (!contextLabel.isEmpty()) {
            root.addView(Ui.text(this, contextLabel, 15, Ui.MUTED));
        }
        root.addView(Ui.text(this, "Ask the client to sign in the box "
                + "below with a finger, then tap Save sign-off.", 14, Ui.MUTED));
        drawView = new DrawView(this);
        drawView.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 220)));
        root.addView(drawView);
        status = Ui.text(this, "", 14, Ui.ACCENT);
        status.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(status);
        drawView.onCapReached = () -> status.setText(
                "Signature pad is full — clear it to sign again.");
        nameField = Ui.field(this, root, "Signer's name", "");
        nameField.setFilters(new InputFilter[]{
                new InputFilter.LengthFilter(80)});
        root.addView(Ui.button(this, "Clear signature", v -> {
            drawView.clear();
            status.setText("");
        }));
        saveButton = Ui.primaryButton(this, "Save sign-off", v -> save());
        root.addView(saveButton);
        root.addView(Ui.button(this, "Cancel", v -> finish()));
        if (savedInstanceState != null) {
            nameField.setText(savedInstanceState.getString(
                    "signer_name", ""));
            float[] flat = savedInstanceState.getFloatArray("strokes");
            int[] counts = savedInstanceState.getIntArray(
                    "stroke_counts");
            // Points are normalised; ignore pre-normalisation
            // state rather than projecting pixel coords as 0..1.
            if (flat != null && counts != null
                    && savedInstanceState.getBoolean(
                            "strokes_normalised", false)) {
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
            outState.putBoolean("strokes_normalised", true);
        }
    }

    private void save() {
        if (saving) return;
        // Role can change while this screen is open (profile
        // switch in another task, synced crew merge): check again
        // at save time, not only on create.
        if (!CrewStore.canWrite(this)) {
            toast("Your profile is read-only, so this sign-off "
                    + "cannot be saved.");
            finish();
            return;
        }
        String name = CrewStore.cleanText(
                nameField.getText().toString(), 80);
        if (name.isEmpty()) {
            status.setText("Add the signer's name first.");
            toast("Add the signer's name first.");
            return;
        }
        if (drawView.strokes.isEmpty() || !drawView.hasInk()) {
            status.setText("Draw a signature first.");
            toast("Draw a signature first.");
            return;
        }
        saving = true;
        if (saveButton != null) {
            Ui.setButtonEnabled(this, saveButton, false, true);
        }
        status.setText("Saving sign-off…");
        // Render on the UI thread (needs the view); everything
        // else — PNG encode, hashing, project load/save — runs
        // off it so a large project.json cannot freeze the pad.
        Bitmap bitmap = drawView.render();
        String recordedById = CrewStore.currentId(this);
        String recordedByName = CrewStore.currentName(this);
        String recordedByRole = CrewStore.currentRole(this);
        new Thread(() -> saveInBackground(bitmap, name, recordedById,
                recordedByName, recordedByRole)).start();
    }

    /**
     * Committed save, then best-effort upload — as separate steps.
     * Once ProjectStore.save has referenced the PNG from
     * project.json, nothing in the upload step may delete it:
     * an upload failure leaves a saved sign-off that sync can
     * send later, never a dangling reference.
     */
    private void saveInBackground(Bitmap bitmap, String name,
                                  String recordedById,
                                  String recordedByName,
                                  String recordedByRole) {
        File file = null;
        boolean committed = false;
        try {
            JSONObject project = ProjectStore.load(this, projectId);
            if (project == null) {
                failSave("Project not found.", true);
                return;
            }
            JSONObject invoice = null;
            if (invoiceId != null && !invoiceId.isEmpty()) {
                JSONArray invoices = project.optJSONArray("invoices");
                if (invoices != null) {
                    for (int i = 0; i < invoices.length(); i++) {
                        JSONObject candidate = invoices.optJSONObject(i);
                        if (candidate != null && invoiceId.equals(
                                candidate.optString("id"))) {
                            invoice = candidate;
                        }
                    }
                }
                if (invoice == null) {
                    failSave("That invoice no longer exists — "
                            + "sign-off not saved.", false);
                    return;
                }
            }
            String fileName = "signature_" + UUID.randomUUID() + ".png";
            file = ProjectStore.childFile(
                    ProjectStore.projectDir(this, projectId), fileName);
            boolean ok;
            try (FileOutputStream out = new FileOutputStream(file)) {
                ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            if (!ok || !file.isFile() || file.length() == 0) {
                file.delete();
                failSave("Could not save the signature image.", false);
                return;
            }
            long signedAt = System.currentTimeMillis() / 1000;
            String signoffId = UUID.randomUUID().toString();
            // Integrity record: who recorded it, the exact PNG
            // bytes, and a hash over the signed content (project,
            // invoice snapshot, signer, context, time) so later
            // edits to any of them are detectable against the
            // sign-off. content_snapshot_id names that snapshot.
            String pngHash = ProjectStore.sha256File(file);
            JSONObject invoiceSnapshot = null;
            if (invoice != null) {
                invoiceSnapshot = new JSONObject();
                invoiceSnapshot.put("id", invoice.optString("id"));
                invoiceSnapshot.put("kind",
                        CrewStore.cleanText(
                                invoice.optString("kind"), 40));
                invoiceSnapshot.put("number",
                        CrewStore.cleanText(
                                invoice.optString("number"), 80));
                invoiceSnapshot.put("client",
                        CrewStore.cleanText(
                                invoice.optString("client"), 120));
                invoiceSnapshot.put("currency",
                        CrewStore.cleanText(
                                invoice.optString("currency"), 10));
                invoiceSnapshot.put("status",
                        CrewStore.cleanText(
                                invoice.optString("status"), 40));
                invoiceSnapshot.put("items",
                        invoice.optJSONArray("items") == null
                                ? new JSONArray()
                                : new JSONArray(invoice
                                        .optJSONArray("items")
                                        .toString()));
                invoiceSnapshot.put("tax_rate_bps",
                        invoice.optLong("tax_rate_bps"));
                invoiceSnapshot.put("discount_minor",
                        invoice.optLong("discount_minor"));
            }
            String snapshotId = UUID.randomUUID().toString();
            String contentHash = sha256Hex(String.join("\n",
                    "sitecam-signoff-v1",
                    String.valueOf(projectId),
                    invoiceSnapshot == null ? ""
                            : invoiceSnapshot.toString(),
                    name, contextLabel, String.valueOf(signedAt),
                    recordedById, pngHash, snapshotId));
            JSONObject signoff = new JSONObject();
            signoff.put("id", signoffId);
            signoff.put("name", name);
            signoff.put("signed_at", signedAt);
            signoff.put("signature_file", fileName);
            signoff.put("context", contextLabel);
            signoff.put("recorded_by_id", recordedById);
            signoff.put("recorded_by_name", recordedByName);
            signoff.put("recorded_by_role", recordedByRole);
            signoff.put("signature_sha256", pngHash);
            signoff.put("content_snapshot_id", snapshotId);
            signoff.put("content_sha256", contentHash);
            if (invoiceSnapshot != null) {
                signoff.put("invoice_snapshot", invoiceSnapshot);
            }
            JSONArray signoffs = project.optJSONArray("signoffs");
            if (signoffs == null) {
                signoffs = new JSONArray();
                project.put("signoffs", signoffs);
            }
            signoffs.put(signoff);
            if (invoice != null) {
                invoice.put("signoff_id", signoffId);
            }
            ActivityLog.append(this, project, "project",
                    "Sign-off recorded for " + name
                            + (contextLabel.isEmpty() ? ""
                                    : " (" + contextLabel + ")"), "");
            ProjectStore.save(this, project);
            committed = true;

            // Best-effort upload only, after the commit. Failure
            // here is reported as a saved sign-off awaiting
            // upload; the referenced PNG is never deleted.
            boolean uploadQueued = true;
            try {
                if (ServerSettings.load(this).autoUpload) {
                    UploadQueue.enqueueFile(this, projectId, fileName);
                    UploadQueue.process(this, false);
                }
            } catch (Exception e) {
                uploadQueued = false;
                android.util.Log.e("SiteCam",
                        "sign-off upload queue failed", e);
            }
            boolean queued = uploadQueued;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                toast(queued
                        ? "Sign-off saved for " + name + "."
                        : "Sign-off saved for " + name
                                + " on this phone. Upload could not "
                                + "be queued and will need a sync.");
                finish();
            });
        } catch (Exception e) {
            android.util.Log.e("SiteCam", "sign-off save failed", e);
            if (!committed && file != null) file.delete();
            failSave(committed
                    ? "Sign-off saved on this phone."
                    : "Could not save sign-off. Try again.", false);
        } finally {
            bitmap.recycle();
        }
    }

    private void failSave(String message, boolean finish) {
        runOnUiThread(() -> {
            saving = false;
            if (isFinishing() || isDestroyed()) return;
            if (saveButton != null) {
                Ui.setButtonEnabled(this, saveButton, true, true);
            }
            if (status != null) status.setText(message);
            toast(message);
            if (finish) finish();
        });
    }

    private static String sha256Hex(String text) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest.digest(
                text.getBytes(StandardCharsets.UTF_8))) {
            sb.append(String.format(java.util.Locale.US, "%02x",
                    b & 0xFF));
        }
        return sb.toString();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
