package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Full-screen capture viewer: pinch zoom / pan, prev/next buttons and
 * swipe, stamp + note + tags overlay, edit and delete. Shows the
 * stamped copy when there is one, otherwise the original.
 */
public class PhotoViewerActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_CAPTURE_ID = "capture_id";

    private static final int BG = Color.rgb(0x11, 0x13, 0x16);
    private static final int CARD = Color.rgb(0x1C, 0x20, 0x26);
    private static final int TEXT = Color.rgb(0xEC, 0xEE, 0xF1);
    private static final int MUTED = Color.rgb(0x9A, 0xA3, 0xAF);
    private static final int ACCENT = Color.rgb(0xE0, 0x8A, 0x3C);

    private String projectId;
    private final List<JSONObject> captures = new ArrayList<>(); // newest first
    private int index;
    private ZoomImageView image;
    private TextView stampView;
    private TextView infoView;
    private Button playButton;
    private Button prevButton;
    private Button nextButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        String captureId = getIntent().getStringExtra(EXTRA_CAPTURE_ID);
        setResult(RESULT_OK);

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(BG);
        image = new ZoomImageView(this);
        image.setOnSwipeListener(new ZoomImageView.OnSwipeListener() {
            @Override public void onSwipeLeft() { show(index + 1); }
            @Override public void onSwipeRight() { show(index - 1); }
        });
        frame.addView(image, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setPadding(40, 24, 40, 32);
        overlay.setBackgroundColor(Color.argb(205, 0x11, 0x13, 0x16));
        stampView = text(16, ACCENT);
        infoView = text(14, MUTED);
        overlay.addView(stampView);
        overlay.addView(infoView);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        prevButton = rowButton("← Prev", v -> show(index - 1));
        nextButton = rowButton("Next →", v -> show(index + 1));
        row.addView(prevButton);
        row.addView(rowButton("Edit", v -> {
            JSONObject capture = current();
            if (capture != null) {
                CaptureActions.editDialog(this, projectId, capture,
                        () -> reload(capture.optString("id")));
            }
        }));
        row.addView(rowButton("Delete", v -> {
            JSONObject capture = current();
            if (capture != null) {
                CaptureActions.confirmDelete(this, projectId, capture, () -> {
                    reload(null);
                    if (captures.isEmpty()) finish();
                });
            }
        }));
        row.addView(nextButton);
        playButton = rowButton("▶ Play video", v -> {
            JSONObject capture = current();
            if (capture == null) return;
            android.content.Intent intent = new android.content.Intent(
                    android.content.Intent.ACTION_VIEW);
            intent.setDataAndType(ProofProvider.uriFor(projectId,
                    capture.optString("file_name")), "video/mp4");
            intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivity(intent);
            } catch (Exception e) {
                Toast.makeText(this, "No video player found.",
                        Toast.LENGTH_LONG).show();
            }
        });
        overlay.addView(playButton);
        overlay.addView(row);

        FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        overlayParams.gravity = Gravity.BOTTOM;
        frame.addView(overlay, overlayParams);
        setContentView(frame);

        reload(captureId);
        if (captures.isEmpty()) {
            Toast.makeText(this, "No captures to show.", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private TextView text(float sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, 4, 0, 4);
        return t;
    }

    private Button rowButton(String label, android.view.View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(TEXT);
        b.setBackgroundColor(CARD);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(4, 8, 4, 0);
        b.setLayoutParams(lp);
        return b;
    }

    private JSONObject current() {
        return index >= 0 && index < captures.size() ? captures.get(index) : null;
    }

    /** Re-read project.json; keep showing keepCaptureId if given. */
    private void reload(String keepCaptureId) {
        captures.clear();
        JSONObject project = ProjectStore.load(this, projectId);
        JSONArray array = project == null ? null : project.optJSONArray("captures");
        if (array != null) {
            for (int i = array.length() - 1; i >= 0; i--) {
                JSONObject c = array.optJSONObject(i);
                if (c != null) captures.add(c);
            }
        }
        if (keepCaptureId != null) {
            for (int i = 0; i < captures.size(); i++) {
                if (keepCaptureId.equals(captures.get(i).optString("id"))) {
                    index = i;
                    break;
                }
            }
        }
        if (!captures.isEmpty()) {
            show(Math.max(0, Math.min(index, captures.size() - 1)));
        }
    }

    private void show(int newIndex) {
        if (newIndex < 0 || newIndex >= captures.size()) return;
        index = newIndex;
        JSONObject capture = captures.get(index);
        String captureId = capture.optString("id");

        boolean hasGps = !capture.isNull("latitude") && !capture.isNull("longitude");
        stampView.setText(Native.stamp(capture.optLong("taken_at"),
                hasGps ? capture.optDouble("latitude") : 0,
                hasGps ? capture.optDouble("longitude") : 0,
                hasGps)
                + "  ·  " + (index + 1) + " / " + captures.size());

        StringBuilder info = new StringBuilder();
        if (!capture.optString("note").isEmpty()) {
            info.append(capture.optString("note")).append("\n");
        }
        String tags = ProjectStore.tagsCsv(capture);
        if (!tags.isEmpty()) info.append("Tags: ").append(tags).append("\n");
        info.append(capture.optString("file_name"));
        String stamped = capture.optString("stamped_file");
        if (!stamped.trim().isEmpty()) info.append(" · stamped copy shown");
        String hash = capture.optString("sha256");
        if (hash.length() >= 12) {
            info.append("\nOriginal SHA-256 ").append(hash.substring(0, 12)).append("…");
        }
        infoView.setText(info.toString());

        prevButton.setEnabled(index > 0);
        nextButton.setEnabled(index < captures.size() - 1);

        boolean isVideo = capture.optString("file_name")
                .toLowerCase().endsWith(".mp4");
        playButton.setVisibility(isVideo
                ? android.view.View.VISIBLE : android.view.View.GONE);
        File file = ProjectStore.displayFile(this, projectId, capture);
        new Thread(() -> {
            Bitmap bitmap = isVideo ? PhotoFiles.videoFrame(file, 1280)
                    : PhotoFiles.decodeDownsampled(file, 2048);
            runOnUiThread(() -> {
                JSONObject now = current();
                if (now != null && captureId.equals(now.optString("id"))) {
                    if (bitmap != null) image.setImageBitmap(bitmap);
                    else Toast.makeText(this, "Could not decode photo.",
                            Toast.LENGTH_LONG).show();
                }
            });
        }).start();
    }
}
