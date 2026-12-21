package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;

/**
 * Before/after side-by-side compare. Pinch zoom and pan are synced
 * between the two panes (same relative zoom and pan fraction), so
 * details line up while inspecting.
 */
public class CompareActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_BEFORE_ID = "before_id";
    static final String EXTRA_AFTER_ID = "after_id";

    private static final int BG = Color.rgb(0x11, 0x13, 0x16);
    private static final int TEXT = Color.rgb(0xEC, 0xEE, 0xF1);
    private static final int MUTED = Color.rgb(0x9A, 0xA3, 0xAF);
    private static final int ACCENT = Color.rgb(0xE0, 0x8A, 0x3C);

    private ZoomImageView beforeView;
    private ZoomImageView afterView;
    private Bitmap beforeBitmap;
    private Bitmap afterBitmap;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
        String projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        String beforeId = getIntent().getStringExtra(EXTRA_BEFORE_ID);
        String afterId = getIntent().getStringExtra(EXTRA_AFTER_ID);
        JSONObject project = projectId == null ? null
                : ProjectStore.load(this, projectId);
        JSONObject before = project == null || beforeId == null ? null
                : ProjectStore.findCapture(project, beforeId);
        JSONObject after = project == null || afterId == null ? null
                : ProjectStore.findCapture(project, afterId);
        if (before == null || after == null) {
            Toast.makeText(this, "Those before/after photos are no longer "
                    + "on this phone.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        TextView title = new TextView(this);
        title.setText("Before / after\nPinch either photo to zoom — "
                + "both move together.");
        title.setTextColor(TEXT);
        title.setTextSize(16);
        title.setPadding(Ui.dp(this, 16), Ui.dp(this, 16),
                Ui.dp(this, 16), Ui.dp(this, 8));
        root.addView(title);

        LinearLayout panes = new LinearLayout(this);
        panes.setOrientation(LinearLayout.HORIZONTAL);
        beforeView = pane(panes, "BEFORE", before);
        afterView = pane(panes, "AFTER", after);
        beforeView.setSyncPeer(afterView);
        afterView.setSyncPeer(beforeView);
        root.addView(panes, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        loadInto(projectId, before, beforeView, true);
        loadInto(projectId, after, afterView, false);
    }

    private ZoomImageView pane(LinearLayout parent, String label,
                               JSONObject capture) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        TextView head = new TextView(this);
        boolean hasGps = !capture.isNull("latitude")
                && !capture.isNull("longitude");
        boolean isVideo = "video".equals(capture.optString("kind"))
                || capture.optString("file_name")
                        .toLowerCase(java.util.Locale.US).endsWith(".mp4");
        head.setText(label + (isVideo ? " 🎥 (video frame)" : "")
                + "\n" + AppSettings.stamp(this, capture.optLong("taken_at"),
                hasGps ? capture.optDouble("latitude") : 0,
                hasGps ? capture.optDouble("longitude") : 0, hasGps)
                + (capture.optString("note").isEmpty() ? ""
                        : "\n" + capture.optString("note")));
        head.setTextColor(ACCENT);
        head.setTextSize(13);
        head.setGravity(Gravity.CENTER);
        head.setMaxLines(4);
        head.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.setPadding(Ui.dp(this, 8), Ui.dp(this, 8),
                Ui.dp(this, 8), Ui.dp(this, 8));
        column.addView(head);
        ZoomImageView view = new ZoomImageView(this);
        view.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        column.addView(view);
        parent.addView(column);
        return view;
    }

    private void loadInto(String projectId, JSONObject capture,
                          ZoomImageView view, boolean isBefore) {
        File file = ProjectStore.displayFile(this, projectId, capture);
        boolean isVideo = "video".equals(capture.optString("kind"))
                || capture.optString("file_name")
                        .toLowerCase(java.util.Locale.US).endsWith(".mp4");
        new Thread(() -> {
            Bitmap bitmap = isVideo ? PhotoFiles.videoFrame(file, 1280)
                    : PhotoFiles.decodeDownsampled(file, 1600);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    // Free now instead of leaving a 1600px decode
                    // for GC after the screen is gone.
                    if (bitmap != null && !bitmap.isRecycled()) {
                        bitmap.recycle();
                    }
                    return;
                }
                if (bitmap != null) {
                    if (isBefore) beforeBitmap = bitmap;
                    else afterBitmap = bitmap;
                    view.setImageBitmap(bitmap);
                }
                else Toast.makeText(this, "Could not open "
                        + capture.optString("file_name")
                        + " — that side stays blank. The other "
                        + "photo is unaffected.",
                        Toast.LENGTH_LONG).show();
            });
        }).start();
    }

    @Override
    protected void onDestroy() {
        if (beforeView != null) beforeView.setImageBitmap(null);
        if (afterView != null) afterView.setImageBitmap(null);
        if (beforeBitmap != null && !beforeBitmap.isRecycled()) {
            beforeBitmap.recycle();
        }
        if (afterBitmap != null && !afterBitmap.isRecycled()) {
            afterBitmap.recycle();
        }
        beforeBitmap = null;
        afterBitmap = null;
        super.onDestroy();
    }
}
