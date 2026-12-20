package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Walkthrough sequence player: captures in their saved order as a
 * slideshow (auto-advance every 3 seconds, play/pause, prev/next),
 * each with its stamp and note. Order is edited from the project
 * screen; ids of deleted captures are skipped.
 */
public class WalkthroughActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_SEQUENCE_ID = "sequence_id";
    private static final long SLIDE_MS = 3000;

    private static final int BG = Color.rgb(0x11, 0x13, 0x16);
    private static final int CARD = Color.rgb(0x1C, 0x20, 0x26);
    private static final int TEXT = Color.rgb(0xEC, 0xEE, 0xF1);
    private static final int MUTED = Color.rgb(0x9A, 0xA3, 0xAF);
    private static final int ACCENT = Color.rgb(0xE0, 0x8A, 0x3C);

    private String projectId;
    private String sequenceName = "";
    private final List<JSONObject> captures = new ArrayList<>();
    private int index;
    private boolean playing;
    private ZoomImageView image;
    private TextView caption;
    private Button playButton;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable advance = () -> {
        if (!playing) return;
        if (index + 1 < captures.size()) {
            show(index + 1);
            handler.postDelayed(this.advance, SLIDE_MS);
        } else {
            setPlaying(false);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        String sequenceId = getIntent().getStringExtra(EXTRA_SEQUENCE_ID);
        JSONObject project = ProjectStore.load(this, projectId);
        JSONObject sequence = null;
        JSONArray sequences = project == null ? null
                : project.optJSONArray("sequences");
        if (sequences != null) {
            for (int i = 0; i < sequences.length(); i++) {
                JSONObject s = sequences.optJSONObject(i);
                if (s != null && sequenceId != null
                        && sequenceId.equals(s.optString("id"))) {
                    sequence = s;
                    break;
                }
            }
        }
        if (sequence != null) {
            sequenceName = sequence.optString("name");
            JSONArray ids = sequence.optJSONArray("capture_ids");
            Set<String> seen = new HashSet<>();
            if (ids != null) {
                for (int i = 0; i < ids.length(); i++) {
                    String id = ids.optString(i);
                    if (!seen.add(id)) continue;
                    JSONObject c = ProjectStore.findCapture(project, id);
                    if (c != null) captures.add(c);
                }
            }
        }
        if (captures.isEmpty()) {
            Toast.makeText(this, "Walkthrough has no captures to show.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        TextView title = new TextView(this);
        title.setText("Walkthrough: " + sequenceName);
        title.setTextColor(TEXT);
        title.setTextSize(18);
        title.setPadding(24, 16, 24, 8);
        root.addView(title);

        image = new ZoomImageView(this);
        image.setOnSwipeListener(new ZoomImageView.OnSwipeListener() {
            @Override public void onSwipeLeft() { step(1); }
            @Override public void onSwipeRight() { step(-1); }
        });
        root.addView(image, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        caption = new TextView(this);
        caption.setTextColor(MUTED);
        caption.setPadding(24, 12, 24, 12);
        root.addView(caption);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(button("← Prev", v -> step(-1)));
        playButton = button("▶ Play", v -> setPlaying(!playing));
        row.addView(playButton);
        row.addView(button("Next →", v -> step(1)));
        root.addView(row);
        setContentView(root);
        show(0);
    }

    private Button button(String label, android.view.View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextColor(TEXT);
        b.setBackgroundColor(CARD);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(4, 8, 4, 16);
        b.setLayoutParams(lp);
        return b;
    }

    private void step(int delta) {
        setPlaying(false);
        show(Math.max(0, Math.min(captures.size() - 1, index + delta)));
    }

    private void setPlaying(boolean play) {
        playing = play;
        handler.removeCallbacks(advance);
        if (playButton != null) playButton.setText(play ? "⏸ Pause" : "▶ Play");
        if (play) {
            if (index + 1 >= captures.size()) show(0);
            handler.postDelayed(advance, SLIDE_MS);
        }
    }

    private void show(int newIndex) {
        index = newIndex;
        JSONObject capture = captures.get(index);
        String captureId = capture.optString("id");
        boolean hasGps = !capture.isNull("latitude")
                && !capture.isNull("longitude");
        StringBuilder text = new StringBuilder();
        text.append(index + 1).append(" / ").append(captures.size())
                .append(" · ").append(AppSettings.stamp(this, capture.optLong("taken_at"),
                        hasGps ? capture.optDouble("latitude") : 0,
                        hasGps ? capture.optDouble("longitude") : 0, hasGps));
        if (!capture.optString("note").isEmpty()) {
            text.append("\n").append(capture.optString("note"));
        }
        caption.setText(text.toString());
        File file = ProjectStore.displayFile(this, projectId, capture);
        boolean isVideo = capture.optString("file_name")
                .toLowerCase(java.util.Locale.US).endsWith(".mp4");
        new Thread(() -> {
            Bitmap bitmap = isVideo ? PhotoFiles.videoFrame(file, 1280)
                    : PhotoFiles.decodeDownsampled(file, 2048);
            runOnUiThread(() -> {
                if (index < captures.size()
                        && captureId.equals(captures.get(index).optString("id"))
                        && bitmap != null) {
                    image.setImageBitmap(bitmap);
                }
            });
        }).start();
    }

    @Override
    protected void onPause() {
        setPlaying(false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(advance);
        super.onDestroy();
    }
}
