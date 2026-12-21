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
 * each with its stamp and note. The order can be nudged here
 * (move earlier/later, saved straight away) or edited from the
 * project screen; ids of deleted captures are skipped and counted
 * in the title. The slideshow pauses on videos instead of
 * skipping past them, and the whole walkthrough can be shared as
 * a text list or exported as a ZIP in order.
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
    private String sequenceId;
    private String sequenceName = "";
    private int skippedMissing;
    private TextView titleView;
    private Button earlierButton;
    private Button laterButton;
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
        if (isVideo(captures.get(index))) {
            // Never auto-skip a video after 3 seconds of its
            // first frame: pause so it can be played, and let
            // Play continue the slideshow from here.
            setPlaying(false);
            Toast.makeText(this, "Paused at a video — tap Play "
                    + "video to watch it, or Play to carry on.",
                    Toast.LENGTH_LONG).show();
            return;
        }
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
        sequenceId = getIntent().getStringExtra(EXTRA_SEQUENCE_ID);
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
                    else skippedMissing++;
                }
            }
        }
        if (sequence == null) {
            Toast.makeText(this, project == null
                    ? "That project is no longer on this phone."
                    : "This walkthrough is no longer in the project "
                            + "(it may have been deleted).",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (captures.isEmpty()) {
            Toast.makeText(this, skippedMissing > 0
                    ? "Every capture in this walkthrough has been "
                            + "removed from the project."
                    : "This walkthrough is empty — add captures "
                            + "to it from the project Photos tab.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        titleView = new TextView(this);
        titleView.setTextColor(TEXT);
        titleView.setTextSize(18);
        titleView.setPadding(Ui.dp(this, 16), Ui.dp(this, 16),
                Ui.dp(this, 16), Ui.dp(this, 4));
        root.addView(titleView);
        refreshTitle();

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

        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        earlierButton = button("Move earlier", v -> move(-1));
        tools.addView(earlierButton);
        laterButton = button("Move later", v -> move(1));
        tools.addView(laterButton);
        tools.addView(button("Export / share…",
                v -> exportMenu()));
        root.addView(tools);
        if (!CrewStore.canWrite(this)) {
            // Viewers can watch and export, not reorder.
            earlierButton.setVisibility(android.view.View.GONE);
            laterButton.setVisibility(android.view.View.GONE);
        }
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


    private void refreshTitle() {
        if (titleView == null) return;
        titleView.setText("Walkthrough: "
                + (sequenceName.isEmpty() ? "Untitled" : sequenceName)
                + " (" + captures.size() + " capture"
                + (captures.size() == 1 ? "" : "s") + ")"
                + (skippedMissing > 0
                        ? "\n" + skippedMissing + " removed capture"
                                + (skippedMissing == 1 ? "" : "s")
                                + " skipped"
                        : ""));
    }

    private static boolean isVideo(JSONObject capture) {
        return capture != null
                && ("video".equals(capture.optString("kind"))
                || capture.optString("file_name")
                        .toLowerCase(java.util.Locale.US)
                        .endsWith(".mp4"));
    }

    /** Swap the current capture with its neighbour and save. */
    private void move(int delta) {
        int target = index + delta;
        if (target < 0 || target >= captures.size()) return;
        if (!CrewStore.canWrite(this)) {
            Toast.makeText(this, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        setPlaying(false);
        JSONObject moved = captures.get(index);
        JSONObject neighbour = captures.get(target);
        captures.set(index, neighbour);
        captures.set(target, moved);
        index = target;
        // Persist the full visible order. Ids of removed captures
        // are dropped from the saved order at the same time —
        // they were already being skipped on every open.
        boolean ok = false;
        synchronized (ProjectStore.LOCK) {
            JSONObject project = ProjectStore.load(this, projectId);
            JSONArray sequences = project == null ? null
                    : project.optJSONArray("sequences");
            if (sequences != null) {
                for (int i = 0; i < sequences.length(); i++) {
                    JSONObject seq = sequences.optJSONObject(i);
                    if (seq != null && sequenceId != null
                            && sequenceId.equals(
                                    seq.optString("id"))) {
                        try {
                            JSONArray ids = new JSONArray();
                            for (JSONObject c : captures) {
                                ids.put(c.optString("id"));
                            }
                            seq.put("capture_ids", ids);
                            ProjectStore.save(this, project);
                            ok = true;
                        } catch (Exception ignored) {
                            ok = false;
                        }
                        break;
                    }
                }
            }
        }
        if (!ok) {
            // Put the on-screen order back: it must not claim an
            // order that was not saved.
            captures.set(target, neighbour);
            captures.set(target - delta, moved);
            index = target - delta;
            Toast.makeText(this,
                    "Could not save the new order.",
                    Toast.LENGTH_LONG).show();
        } else {
            skippedMissing = 0;
            refreshTitle();
        }
        show(index);
    }

    private void exportMenu() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("Export / share walkthrough")
                .setItems(new String[]{
                        "Share list as text",
                        "Export ZIP of captures (in order)"},
                        (dialog, which) -> {
                    if (which == 0) shareTextList();
                    else exportZip();
                })
                .show();
    }

    private String textList() {
        StringBuilder text = new StringBuilder();
        text.append("Walkthrough: ").append(sequenceName)
                .append(" (").append(captures.size())
                .append(" captures)\n");
        for (int i = 0; i < captures.size(); i++) {
            JSONObject c = captures.get(i);
            boolean hasGps = !c.isNull("latitude")
                    && !c.isNull("longitude");
            text.append("\n").append(i + 1).append(". ")
                    .append(c.optString("file_name"))
                    .append(isVideo(c) ? " (video)" : "")
                    .append("\n   ")
                    .append(AppSettings.stamp(this,
                            c.optLong("taken_at"),
                            hasGps ? c.optDouble("latitude") : 0,
                            hasGps ? c.optDouble("longitude") : 0,
                            hasGps));
            if (!c.optString("note").isEmpty()) {
                text.append("\n   ").append(c.optString("note"));
            }
            String tags = ProjectStore.tagsCsv(c);
            if (!tags.isEmpty()) {
                text.append("\n   Tags: ").append(tags);
            }
        }
        if (skippedMissing > 0) {
            text.append("\n\n(").append(skippedMissing)
                    .append(" removed capture")
                    .append(skippedMissing == 1 ? "" : "s")
                    .append(" skipped.)");
        }
        return text.toString();
    }

    private void shareTextList() {
        try {
            AppLock.beginExternalActivity();
            android.content.Intent send =
                    new android.content.Intent(
                            android.content.Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(android.content.Intent.EXTRA_SUBJECT,
                    "Walkthrough: " + sequenceName);
            send.putExtra(android.content.Intent.EXTRA_TEXT,
                    textList());
            startActivity(android.content.Intent.createChooser(
                    send, "Share walkthrough list"));
        } catch (Exception e) {
            Toast.makeText(this, "No app found to share with.",
                    Toast.LENGTH_LONG).show();
        }
    }

    /**
     * ZIP the captures in walkthrough order (01-, 02-, … prefixes
     * keep the order in any file manager) plus a walkthrough.txt
     * list, into the project folder, then share it. Missing files
     * are counted, never silently dropped.
     */
    private void exportZip() {
        Toast.makeText(this, "Preparing ZIP…",
                Toast.LENGTH_SHORT).show();
        List<JSONObject> snapshot = new ArrayList<>(captures);
        String list = textList();
        new Thread(() -> {
            String safeName = sequenceName.replaceAll(
                    "[^A-Za-z0-9._-]", "_");
            if (safeName.isEmpty()) safeName = "walkthrough";
            String zipName = "walkthrough-" + safeName + "-"
                    + (System.currentTimeMillis() / 1000) + ".zip";
            File zipFile = ProjectStore.childFile(
                    ProjectStore.projectDir(this, projectId), zipName);
            int added = 0;
            int missing = 0;
            String error = null;
            try (java.util.zip.ZipOutputStream zip =
                    new java.util.zip.ZipOutputStream(
                            new java.io.FileOutputStream(zipFile))) {
                zip.putNextEntry(new java.util.zip.ZipEntry(
                        "walkthrough.txt"));
                zip.write(list.getBytes(
                        java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
                java.util.Set<String> usedNames =
                        new java.util.HashSet<>();
                for (int i = 0; i < snapshot.size(); i++) {
                    JSONObject c = snapshot.get(i);
                    File file = ProjectStore.displayFile(this,
                            projectId, c);
                    if (file == null || !file.isFile()
                            || file.length() == 0) {
                        missing++;
                        continue;
                    }
                    String entry = String.format(
                            java.util.Locale.US, "%02d-%s", i + 1,
                            file.getName());
                    int suffix = 2;
                    while (!usedNames.add(entry)) {
                        entry = String.format(java.util.Locale.US,
                                "%02d-%d-%s", i + 1, suffix++,
                                file.getName());
                    }
                    zip.putNextEntry(
                            new java.util.zip.ZipEntry(entry));
                    try (java.io.FileInputStream in =
                            new java.io.FileInputStream(file)) {
                        byte[] buffer = new byte[64 * 1024];
                        int read;
                        while ((read = in.read(buffer)) > 0) {
                            zip.write(buffer, 0, read);
                        }
                    }
                    zip.closeEntry();
                    added++;
                }
            } catch (Exception e) {
                error = e.getMessage();
            }
            int addedCount = added;
            int missingCount = missing;
            String failure = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (failure != null || addedCount == 0) {
                    // Never leave a half-written ZIP looking like
                    // a finished export.
                    if (zipFile.exists()) zipFile.delete();
                    Toast.makeText(this, addedCount == 0
                            && failure == null
                            ? "No capture files are on this phone "
                                    + "to export."
                            : "ZIP export failed"
                                    + (failure == null ? "."
                                            : ": " + failure),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                ActivityLog.log(this, projectId, "share",
                        "Exported walkthrough " + sequenceName
                                + " as ZIP (" + addedCount
                                + " captures)", "");
                if (missingCount > 0) {
                    Toast.makeText(this, missingCount
                            + " capture file"
                            + (missingCount == 1 ? " was" : "s were")
                            + " missing and left out of the ZIP.",
                            Toast.LENGTH_LONG).show();
                }
                try {
                    AppLock.beginExternalActivity();
                    android.content.Intent send =
                            new android.content.Intent(
                                    android.content.Intent.ACTION_SEND);
                    send.setType("application/zip");
                    send.putExtra(
                            android.content.Intent.EXTRA_STREAM,
                            ProofProvider.uriFor(projectId, zipName));
                    send.addFlags(android.content.Intent
                            .FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(android.content.Intent
                            .createChooser(send,
                                    "Share walkthrough ZIP"));
                } catch (Exception e) {
                    Toast.makeText(this, "ZIP saved in the project "
                            + "folder as " + zipName
                            + ", but no app was found to share it.",
                            Toast.LENGTH_LONG).show();
                }
            });
        }).start();
    }

    private void playCurrentVideo() {
        if (index < 0 || index >= captures.size()) return;
        JSONObject capture = captures.get(index);
        File file = ProjectStore.childFile(
                ProjectStore.projectDir(this, projectId),
                capture.optString("file_name"));
        if (file == null || !file.exists() || file.length() == 0) {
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
            if (captures.size() <= 1) {
                playing = false;
                updatePlayLabel();
                return;
            }
            if (index + 1 >= captures.size()) {
                show(0);
            } else if (isVideo(captures.get(index))) {
                // Play pressed while paused on a video means
                // "carry on", not "pause here again in 3 s".
                show(index + 1);
            }
            handler.postDelayed(advance, SLIDE_MS);
        }
    }

    private void updatePlayLabel() {
        if (playButton == null) return;
        playButton.setEnabled(captures.size() > 1);
        playButton.setAlpha(captures.size() > 1 ? 1f : 0.45f);
        playButton.setText(playing ? "⏸ Pause"
                : captures.size() <= 1 ? "▶ Play"
                : index + 1 >= captures.size() ? "↺ Replay"
                        : "▶ Play");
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
        boolean isVideo = isVideo(capture);
        if (isVideo) text.append("\nVideo — tap Play video to watch");
        caption.setText(text.toString());
        playVideoButton.setVisibility(isVideo
                ? android.view.View.VISIBLE : android.view.View.GONE);
        prevButton.setEnabled(index > 0);
        prevButton.setAlpha(index > 0 ? 1f : 0.45f);
        nextButton.setEnabled(index < captures.size() - 1);
        nextButton.setAlpha(index < captures.size() - 1 ? 1f : 0.45f);
        if (earlierButton != null) {
            earlierButton.setEnabled(index > 0);
            earlierButton.setAlpha(index > 0 ? 1f : 0.45f);
            laterButton.setEnabled(index < captures.size() - 1);
            laterButton.setAlpha(
                    index < captures.size() - 1 ? 1f : 0.45f);
        }
        if (!playing) updatePlayLabel();
        // Never leave the previous capture under this caption.
        image.setImageBitmap(null);
        if (shownBitmap != null && !shownBitmap.isRecycled()) {
            shownBitmap.recycle();
        }
        shownBitmap = null;
        File file = ProjectStore.displayFile(this, projectId, capture);
        new Thread(() -> {
            Bitmap bitmap;
            try {
                bitmap = isVideo ? PhotoFiles.videoFrame(file, 1280)
                        : PhotoFiles.decodeDownsampled(file, 2048);
            } catch (Exception e) {
                bitmap = null;
            }
            Bitmap loaded = bitmap;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()
                        && index < captures.size()
                        && captureId.equals(captures.get(index).optString("id"))) {
                    if (loaded != null) {
                        shownBitmap = loaded;
                        image.setImageBitmap(loaded);
                    } else if (!caption.getText().toString().contains(
                            "Could not load")) {
                        caption.setText(caption.getText()
                                + "\n(Could not load this capture — "
                                + "the file may have been removed "
                                + "after upload.)");
                    }
                } else if (loaded != null && !loaded.isRecycled()) {
                    loaded.recycle();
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
