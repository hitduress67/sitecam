package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;

/**
 * Before/after compare. Pinch zoom and pan are synced between the
 * two panes (same relative zoom and pan fraction), so details line
 * up while inspecting. Portrait stacks the panes (side-by-side
 * halves are too narrow to judge detail); landscape keeps them
 * side by side. Sides can be swapped when a pair was saved the
 * wrong way round, and zoom can be reset without leaving.
 */
public class CompareActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_BEFORE_ID = "before_id";
    static final String EXTRA_AFTER_ID = "after_id";

    private static final int BG = Color.rgb(0x11, 0x13, 0x16);
    private static final int TEXT = Color.rgb(0xEC, 0xEE, 0xF1);
    private static final int MUTED = Color.rgb(0x9A, 0xA3, 0xAF);
    private static final int ACCENT = Color.rgb(0xE0, 0x8A, 0x3C);
    private static final int CARD = Color.rgb(0x22, 0x26, 0x2D);

    private String projectId;
    private JSONObject[] captures = new JSONObject[2];
    private final ZoomImageView[] views = new ZoomImageView[2];
    private final TextView[] heads = new TextView[2];
    private final TextView[] status = new TextView[2];
    private final Bitmap[] bitmaps = new Bitmap[2];
    private TextView title;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        String beforeId = getIntent().getStringExtra(EXTRA_BEFORE_ID);
        String afterId = getIntent().getStringExtra(EXTRA_AFTER_ID);
        JSONObject project = projectId == null ? null
                : ProjectStore.load(this, projectId);
        captures[0] = project == null || beforeId == null ? null
                : ProjectStore.findCapture(project, beforeId);
        captures[1] = project == null || afterId == null ? null
                : ProjectStore.findCapture(project, afterId);
        if (captures[0] == null || captures[1] == null) {
            Toast.makeText(this, "Those before/after photos are no longer "
                    + "on this phone.",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        title = new TextView(this);
        title.setTextColor(TEXT);
        title.setTextSize(16);
        title.setPadding(Ui.dp(this, 16), Ui.dp(this, 16),
                Ui.dp(this, 16), Ui.dp(this, 8));
        root.addView(title);
        refreshTitle();

        boolean portrait = getResources().getConfiguration()
                .orientation
                != android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        LinearLayout panes = new LinearLayout(this);
        panes.setOrientation(portrait ? LinearLayout.VERTICAL
                : LinearLayout.HORIZONTAL);
        pane(panes, 0);
        pane(panes, 1);
        views[0].setSyncPeer(views[1]);
        views[1].setSyncPeer(views[0]);
        root.addView(panes, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(actionButton("Swap before / after", v -> swap()));
        row.addView(actionButton("Reset zoom", v -> resetZoom()));
        root.addView(row);
        setContentView(root);

        loadInto(0);
        loadInto(1);
    }

    private Button actionButton(String label,
                                android.view.View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(TEXT);
        b.setBackgroundColor(CARD);
        b.setMinHeight(Ui.dp(this, 52));
        b.setMinimumHeight(Ui.dp(this, 52));
        b.setContentDescription(label);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(Ui.dp(this, 4), Ui.dp(this, 6),
                Ui.dp(this, 4), Ui.dp(this, 16));
        b.setLayoutParams(lp);
        return b;
    }

    /** Title with the plain-English time gap / order warning. */
    private void refreshTitle() {
        StringBuilder text = new StringBuilder(
                "Before / after\nPinch either photo to zoom — "
                        + "both move together.");
        String beforeId = captures[0].optString("id");
        if (!beforeId.isEmpty()
                && beforeId.equals(captures[1].optString("id"))) {
            text.append("\nBoth sides are the same capture.");
        } else {
            long before = captures[0].optLong("taken_at");
            long after = captures[1].optLong("taken_at");
            if (before > 0 && after > 0) {
                long diff = after - before;
                if (diff < 0) {
                    text.append("\nWarning: the \u201cafter\u201d photo "
                            + "was taken BEFORE the \u201cbefore\u201d "
                            + "photo — tap Swap if they are the "
                            + "wrong way round.");
                } else if (diff == 0) {
                    text.append("\nBoth taken at the same time.");
                } else {
                    text.append("\nAfter was taken ")
                            .append(gapText(diff)).append(" later.");
                }
            }
        }
        title.setText(text.toString());
    }

    static String gapText(long seconds) {
        if (seconds < 60) return seconds + " second"
                + (seconds == 1 ? "" : "s");
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + " minute"
                + (minutes == 1 ? "" : "s");
        long hours = minutes / 60;
        if (hours < 48) return hours + " hour"
                + (hours == 1 ? "" : "s");
        long days = hours / 24;
        if (days < 60) return days + " day" + (days == 1 ? "" : "s");
        long months = days / 30;
        if (months < 24) return months + " month"
                + (months == 1 ? "" : "s");
        long years = days / 365;
        return years + " year" + (years == 1 ? "" : "s");
    }

    private void pane(LinearLayout parent, int side) {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        boolean portrait = parent.getOrientation()
                == LinearLayout.VERTICAL;
        column.setLayoutParams(portrait
                ? new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                : new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        TextView head = new TextView(this);
        head.setTextColor(ACCENT);
        head.setTextSize(13);
        head.setGravity(Gravity.CENTER);
        head.setMaxLines(4);
        head.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.setPadding(Ui.dp(this, 8), Ui.dp(this, 8),
                Ui.dp(this, 8), Ui.dp(this, 8));
        heads[side] = head;
        column.addView(head);
        refreshHead(side);
        ZoomImageView view = new ZoomImageView(this);
        view.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        view.setContentDescription(side == 0
                ? "Before photo" : "After photo");
        views[side] = view;
        column.addView(view);
        TextView state = new TextView(this);
        state.setText("Loading\u2026");
        state.setTextColor(MUTED);
        state.setTextSize(13);
        state.setGravity(Gravity.CENTER);
        state.setPadding(Ui.dp(this, 8), Ui.dp(this, 4),
                Ui.dp(this, 8), Ui.dp(this, 8));
        status[side] = state;
        column.addView(state);
        parent.addView(column);
    }

    private void refreshHead(int side) {
        JSONObject capture = captures[side];
        boolean hasGps = !capture.isNull("latitude")
                && !capture.isNull("longitude");
        boolean isVideo = isVideo(capture);
        heads[side].setText((side == 0 ? "BEFORE" : "AFTER")
                + (isVideo ? " (video frame)" : "")
                + "\n" + AppSettings.stamp(this,
                        capture.optLong("taken_at"),
                        hasGps ? capture.optDouble("latitude") : 0,
                        hasGps ? capture.optDouble("longitude") : 0,
                        hasGps)
                + (capture.optString("note").isEmpty() ? ""
                        : "\n" + capture.optString("note")));
    }

    private static boolean isVideo(JSONObject capture) {
        return "video".equals(capture.optString("kind"))
                || capture.optString("file_name")
                        .toLowerCase(java.util.Locale.US)
                        .endsWith(".mp4");
    }

    private void swap() {
        JSONObject capture = captures[0];
        captures[0] = captures[1];
        captures[1] = capture;
        Bitmap bitmap = bitmaps[0];
        bitmaps[0] = bitmaps[1];
        bitmaps[1] = bitmap;
        CharSequence state = status[0].getText();
        status[0].setText(status[1].getText());
        status[1].setText(state);
        // Re-setting the bitmap refits each pane; zoom resets,
        // which is what a swap wants (details no longer line up).
        views[0].setImageBitmap(bitmaps[0]);
        views[1].setImageBitmap(bitmaps[1]);
        refreshHead(0);
        refreshHead(1);
        refreshTitle();
    }

    private void resetZoom() {
        // setImageBitmap refits to the pane (ZoomImageView), and
        // resetting both keeps the synced pair aligned.
        if (bitmaps[0] != null) views[0].setImageBitmap(bitmaps[0]);
        if (bitmaps[1] != null) views[1].setImageBitmap(bitmaps[1]);
    }

    private void loadInto(int side) {
        JSONObject capture = captures[side];
        String captureId = capture.optString("id");
        File file = ProjectStore.displayFile(this, projectId, capture);
        boolean video = isVideo(capture);
        new Thread(() -> {
            Bitmap bitmap = null;
            try {
                bitmap = video ? PhotoFiles.videoFrame(file, 1280)
                        : PhotoFiles.decodeDownsampled(file, 1600);
            } catch (Exception ignored) {
                bitmap = null;
            }
            Bitmap loaded = bitmap;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    if (loaded != null && !loaded.isRecycled()) {
                        loaded.recycle();
                    }
                    return;
                }
                // A swap while decoding moved this capture to the
                // other side; land the bitmap where it now belongs.
                int target = captureId.equals(
                        captures[side].optString("id")) ? side
                        : captureId.equals(
                                captures[1 - side].optString("id"))
                                ? 1 - side : -1;
                if (target < 0) {
                    if (loaded != null && !loaded.isRecycled()) {
                        loaded.recycle();
                    }
                    return;
                }
                if (loaded != null) {
                    if (bitmaps[target] != null
                            && bitmaps[target] != loaded
                            && !bitmaps[target].isRecycled()) {
                        bitmaps[target].recycle();
                    }
                    bitmaps[target] = loaded;
                    views[target].setImageBitmap(loaded);
                    status[target].setText("");
                } else {
                    status[target].setText("Could not open "
                            + capture.optString("file_name")
                            + " — this side stays blank. "
                            + "The other photo is unaffected.");
                }
            });
        }).start();
    }

    @Override
    protected void onDestroy() {
        for (int i = 0; i < 2; i++) {
            if (views[i] != null) views[i].setImageBitmap(null);
            if (bitmaps[i] != null && !bitmaps[i].isRecycled()) {
                bitmaps[i].recycle();
            }
            bitmaps[i] = null;
        }
        super.onDestroy();
    }
}
