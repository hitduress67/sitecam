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

    /** White signing pad; strokes kept as paths so clear/save are exact. */
    private static final class DrawView extends View {
        final List<Path> strokes = new ArrayList<>();
        private Path current;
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
            float x = event.getX();
            float y = event.getY();
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    current = new Path();
                    current.moveTo(x, y);
                    strokes.add(current);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (current != null) current.lineTo(x, y);
                    break;
                case MotionEvent.ACTION_UP:
                    if (current != null) {
                        // A tap still leaves a dot.
                        current.lineTo(x + 0.1f, y + 0.1f);
                    }
                    current = null;
                    performClick();
                    break;
                default:
                    break;
            }
            invalidate();
            return true;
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
            current = null;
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
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        invoiceId = getIntent().getStringExtra(EXTRA_INVOICE_ID);
        contextLabel = getIntent().getStringExtra(EXTRA_CONTEXT);
        if (contextLabel == null) contextLabel = "";

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);
        setContentView(scroll);

        root.addView(Ui.text(this, "Sign-off", 26, Ui.TEXT));
        if (!contextLabel.isEmpty()) {
            root.addView(Ui.text(this, contextLabel, 15, Ui.MUTED));
        }
        root.addView(Ui.text(this, "Sign in the box below.", 14, Ui.MUTED));
        drawView = new DrawView(this);
        drawView.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 220)));
        root.addView(drawView);
        nameField = Ui.field(this, root, "Signer's name", "");
        root.addView(Ui.button(this, "Clear signature", v -> drawView.clear()));
        root.addView(Ui.button(this, "Save sign-off", v -> save()));
        root.addView(Ui.button(this, "Cancel", v -> finish()));
    }

    private void save() {
        String name = nameField.getText().toString().trim();
        if (name.isEmpty()) {
            toast("Add the signer's name first.");
            return;
        }
        if (drawView.strokes.isEmpty()) {
            toast("Draw a signature first.");
            return;
        }
        JSONObject project = ProjectStore.load(this, projectId);
        if (project == null) {
            toast("Project not found.");
            finish();
            return;
        }
        try {
            String fileName = "signature_" + System.currentTimeMillis() + ".png";
            File file = new File(ProjectStore.projectDir(this, projectId), fileName);
            Bitmap bitmap = drawView.render();
            boolean ok;
            try (FileOutputStream out = new FileOutputStream(file)) {
                ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            bitmap.recycle();
            if (!ok || !file.exists() || file.length() == 0) {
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
            toast("Could not save sign-off: " + e.getMessage());
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
