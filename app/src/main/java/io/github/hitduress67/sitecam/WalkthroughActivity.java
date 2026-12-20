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

    private static final int BG = Color.rgb(0xF7, 0xF8, 0xFA);
    private static final int CARD = Color.WHITE;
    private static final int TEXT = Color.rgb(0x1D, 0x26, 0x2B);
    private static final int MUTED = Color.rgb(0x66, 0x70, 0x7A);
    private static final int ACCENT = Color.rgb(0x09, 0x67, 0xD2);

    private String projectId;
    private String sequenceName = "";
    private final List<JSONObject> captures = new ArrayList<>();
    private int index;
    private boolean playing;
    private ZoomImageView image;
    /** Bitmap currently shown; recycled when replaced (slideshow
     *  advance every 3 s otherwise piles up 2048px decodes). */
    private Bitmap shownBitmap;
    private TextView caption;
    private Button playButton;
    private Button prevButton;
    private Button nextButton;
    private Button playVideoButton;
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
        AppLock.install(getApplication());
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        String sequenceId = getIntent().getStringExtra(EXTRA_SEQUENCE_ID);
        JSONObject project = projectId == null ? null
                : ProjectStore.load(this, projectId);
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
            java.util.Map<String, JSONObject> byId =
                    ProjectStore.captureIndex(project);
            if (ids != null) {
                for (int i = 0; i < ids.length(); i++) {
                    String id = ids.optString(i);
                    if (id.isEmpty() || !seen.add(id)) continue;
                    JSONObject c = byId.get(id);
                    if (c != null) captures.add(c);
                }
            }
        }
        if (captures.isEmpty()) {
            Toast.makeText(this, "This walkthrough is empty — add captures "
                    + "to it from the project Photos tab.",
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
        title.setPadding(Ui.dp(this, 16), Ui.dp(this, 16),
                Ui.dp(this, 16), Ui.dp(this, 4));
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
        caption.setPadding(Ui.dp(this, 16), Ui.dp(this, 8),
                Ui.dp(this, 16), Ui.dp(this, 8));
        caption.setTextSize(15);
        root.addView(caption);

        playVideoButton = button("▶ Play video", v -> playCurrentVideo());
        // button() weights for a horizontal row; this one is full-width.
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        playLp.setMargins(Ui.dp(this, 16), 0, Ui.dp(this, 16), Ui.dp(this, 8));
        playVideoButton.setLayoutParams(playLp);
        playVideoButton.setVisibility(android.view.View.GONE);
        root.addView(playVideoButton);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        prevButton = button("← Prev", v -> step(-1));
        row.addView(prevButton);
        playButton = button("▶ Play", v -> setPlaying(!playing));
        row.addView(playButton);
        nextButton = button("Next →", v -> step(1));
        row.addView(nextButton);
        root.addView(row);
        setContentView(root);
        int start = savedInstanceState == null ? 0
                : savedInstanceState.getInt("index", 0);
        show(Math.max(0, Math.min(captures.size() - 1, start)));
    }

    @Override
    protected void onSaveInstanceState(android.os.Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("index", index);
    }

    private void playCurrentVideo() {
        if (index < 0 || index >= captures.size()) return;
        JSONObject capture = captures.get(index);
        File file = ProjectStore.childFile(
                ProjectStore.projectDir(this, projectId),
                capture.optString("file_name"));
        if (!file.exists() || file.length() == 0) {
            Toast.makeText(this, "Video file is not on this phone "
                    + "(it may have been removed after upload).",
                    Toast.LENGTH_LONG).show();
            return;
        }
        android.content.Intent intent = new android.content.Intent(
                android.content.Intent.ACTION_VIEW);
        intent.setDataAndType(ProofProvider.uriFor(projectId,
                capture.optString("file_name")), "video/mp4");
        intent.addFlags(
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            AppLock.beginExternalActivity();
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "No video player app found. Install one, "
                    + "then tap Play video again.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private Button button(String label, android.view.View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(TEXT);
        b.setBackgroundColor(CARD);
        b.setMinHeight(Ui.dp(this, 52));
        b.setMinimumHeight(Ui.dp(this, 52));
        b.setContentDescription(label.replace("← ", "")
                .replace(" →", "").replace("▶ ", ""));
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(Ui.dp(this, 4), Ui.dp(this, 6),
                Ui.dp(this, 4), Ui.dp(this, 16));
        b.setLayoutParams(lp);
        return b;
    }

    private void step(int delta) {
        int target = index + delta;
        if (target < 0 || target >= captures.size()) return;
        setPlaying(false);
        show(target);
    }

    private void setPlaying(boolean play) {
        playing = play;
        handler.removeCallbacks(advance);
        updatePlayLabel();
        if (play) {
            if (index + 1 >= captures.size()) show(0);
            handler.postDelayed(advance, SLIDE_MS);
        }
    }

    private void updatePlayLabel() {
        if (playButton == null) return;
        playButton.setText(playing ? "⏸ Pause"
                : index + 1 >= captures.size() && captures.size() > 1
                        ? "↺ Replay" : "▶ Play");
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
        boolean isVideo = "video".equals(capture.optString("kind"))
                || capture.optString("file_name")
                        .toLowerCase(java.util.Locale.US).endsWith(".mp4");
        if (isVideo) text.append("\n🎥 Video — frame shown");
        caption.setText(text.toString());
        playVideoButton.setVisibility(isVideo
                ? android.view.View.VISIBLE : android.view.View.GONE);
        prevButton.setEnabled(index > 0);
        prevButton.setAlpha(index > 0 ? 1f : 0.45f);
        nextButton.setEnabled(index < captures.size() - 1);
        nextButton.setAlpha(index < captures.size() - 1 ? 1f : 0.45f);
        if (!playing) updatePlayLabel();
        // Never leave the previous capture under this caption.
        image.setImageBitmap(null);
        if (shownBitmap != null && !shownBitmap.isRecycled()) {
            shownBitmap.recycle();
        }
        shownBitmap = null;
        File file = ProjectStore.displayFile(this, projectId, capture);
        new Thread(() -> {
            Bitmap bitmap = isVideo ? PhotoFiles.videoFrame(file, 1280)
                    : PhotoFiles.decodeDownsampled(file, 2048);
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()
                        && index < captures.size()
                        && captureId.equals(captures.get(index).optString("id"))) {
                    if (bitmap != null) {
                        shownBitmap = bitmap;
                        image.setImageBitmap(bitmap);
                    } else {
                        caption.setText(caption.getText()
                                + "\n(Could not load this capture.)");
                    }
                } else if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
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
        if (shownBitmap != null && !shownBitmap.isRecycled()) {
            shownBitmap.recycle();
        }
        shownBitmap = null;
        super.onDestroy();
    }
}
