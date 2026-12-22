package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.widget.EditText;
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
 * markup copy when there is one, else the scan/stamped copy, else the
 * original. 0.3.0 adds markup/measure, voice notes with playback and
 * speech-to-text, before/after pairing + compare, and barcode/QR
 * codes (external scanner app if present, else manual entry).
 * 0.5.0 adds author display, comments and share links, and role
 * gating: viewers are read-only, only admins can delete.
 */
public class PhotoViewerActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_CAPTURE_ID = "capture_id";

    private static final int BG = Color.rgb(0x11, 0x13, 0x16);
    private static final int CARD = Color.rgb(0x1E, 0x3A, 0x56);
    private static final int TEXT = Color.WHITE;
    private static final int MUTED = Color.rgb(0xC7, 0xD0, 0xD9);
    private static final int ACCENT = Color.rgb(0xF5, 0x9E, 0x0B);

    private String projectId;
    private final List<JSONObject> captures = new ArrayList<>(); // newest first
    private int index;
    private ZoomImageView image;
    /** Bitmap currently in {@link #image}; recycled when replaced
     *  so swiping through captures does not pile up 2048px decodes
     *  (~13 MB each) waiting for GC. */
    private Bitmap shownBitmap;
    /** One decode at a time, latest request wins. A thread per
     *  swipe let rapid swiping run many 2048px decodes at once
     *  (~13-28 MB each) for photos already swiped past. */
    private final java.util.concurrent.ExecutorService decodePool =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private volatile int decodeGeneration;
    private TextView stampView;
    private TextView infoView;
    private Button playButton;
    private Button prevButton;
    private Button nextButton;
    private Button favouriteButton;
    private String pendingDictationCaptureId;
    private String pendingScanCaptureId;
    private String playingVoiceCaptureId;

    private static final int REQ_MARKUP = 10;
    private static final int REQ_SPEECH = 11;
    private static final int REQ_SCAN = 12;
    private static final int REQ_AUDIO_PERMISSION = 13;

    private MediaRecorder recorder;
    private File recordingFile;
    private String recordingCaptureId;
    private long recordingStartedAt;
    private AlertDialog recordingDialog;
    private MediaPlayer player;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable recordingTick = new Runnable() {
        @Override public void run() {
            if (recorder == null || recordingDialog == null) return;
            long secs = (System.currentTimeMillis() - recordingStartedAt) / 1000;
            recordingDialog.setMessage("Recording… " + secs + "s");
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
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

        // Photo screen: dark system bars over the photo.
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        getWindow().getDecorView().setSystemUiVisibility(
                getWindow().getDecorView().getSystemUiVisibility()
                        & ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        & ~android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        // Bottom sheet: stamp/info, then two always-visible rows of
        // icon-over-label actions (nothing important hides in More).
        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setPadding(Ui.dp(this, 16), Ui.dp(this, 14),
                Ui.dp(this, 16), Ui.dp(this, 16));
        android.graphics.drawable.GradientDrawable overlayBg =
                new android.graphics.drawable.GradientDrawable();
        overlayBg.setColor(Color.argb(238, 0x0F, 0x2A, 0x43));
        float corner = Ui.dp(this, 24);
        overlayBg.setCornerRadii(new float[]{corner, corner, corner, corner,
                0, 0, 0, 0});
        overlay.setBackground(overlayBg);
        stampView = text(15, ACCENT);
        stampView.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        stampView.setSingleLine(true);
        stampView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        infoView = text(13, MUTED);
        // Long transcripts/document text must not push the action
        // rows off screen or bury the photo.
        infoView.setMaxLines(6);
        infoView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        overlay.addView(stampView);
        overlay.addView(infoView);

        playButton = rowButton("▶", "Play video", v -> {
            JSONObject capture = current();
            if (capture == null) return;
            File videoFile = new File(
                    ProjectStore.projectDir(this, projectId),
                    capture.optString("file_name"));
            if (!videoFile.exists() || videoFile.length() == 0) {
                toast("Video file is not on this phone (it may have "
                        + "been removed after upload — Data & storage "
                        + "can re-download it).");
                return;
            }
            android.content.Intent intent = new android.content.Intent(
                    android.content.Intent.ACTION_VIEW);
            intent.setDataAndType(ProofProvider.uriFor(projectId,
                    capture.optString("file_name")), "video/mp4");
            intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                AppLock.beginExternalActivity();
                startActivity(intent);
            } catch (Exception e) {
                Toast.makeText(this, "No video player app found. Install one, "
                            + "then tap Play video again.",
                        Toast.LENGTH_LONG).show();
            }
        });
        playButton.setBackground(Ui.ripple(this, Ui.ACCENT, 12,
                Color.TRANSPARENT, 0));
        // Full width in the vertical sheet (rowButton is weighted
        // for horizontal rows).
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        playLp.setMargins(Ui.dp(this, 3), Ui.dp(this, 8), Ui.dp(this, 3), 0);
        playButton.setLayoutParams(playLp);
        overlay.addView(playButton);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        prevButton = rowButton("←", "Prev", v -> show(index - 1));
        nextButton = rowButton("→", "Next", v -> show(index + 1));
        row.addView(prevButton);
        favouriteButton = rowButton("☆", "Favourite", v -> {
            JSONObject capture = current();
            if (capture != null) {
                CaptureActions.toggleFavourite(this, projectId, capture,
                        () -> reload(capture.optString("id")));
            }
        });
        if (CrewStore.canWrite(this)) row.addView(favouriteButton);
        if (CrewStore.canWrite(this)) {
            row.addView(rowButton("✎", "Note/tags", v -> {
                JSONObject capture = current();
                if (capture != null) {
                    CaptureActions.editDialog(this, projectId, capture,
                            () -> reload(capture.optString("id")));
                }
            }));
        }
        if (CrewStore.isAdmin(this)) {
            Button delete = rowButton("🗑", "Delete", v -> {
                JSONObject capture = current();
                if (capture != null) {
                    CaptureActions.confirmDelete(this, projectId, capture,
                            () -> {
                                reload(null);
                                if (captures.isEmpty()) finish();
                            });
                }
            });
            delete.setTextColor(Color.rgb(0xFF, 0xB4, 0xA2));
            row.addView(delete);
        }
        row.addView(nextButton);
        overlay.addView(row);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        if (CrewStore.canWrite(this)) row2.addView(rowButton("✏", "Markup", v -> {
            JSONObject capture = current();
            if (capture == null) return;
            if (isVideo(capture)) {
                toast("Markup applies to photos and documents, not video.");
                return;
            }
            Intent intent = new Intent(this, MarkupActivity.class);
            intent.putExtra(MarkupActivity.EXTRA_PROJECT_ID, projectId);
            intent.putExtra(MarkupActivity.EXTRA_CAPTURE_ID,
                    capture.optString("id"));
            startActivityForResult(intent, REQ_MARKUP);
        }));
        if (CrewStore.canWrite(this)) {
            row2.addView(rowButton("🎙", "Voice", v -> voiceDialog()));
        }
        row2.addView(rowButton("◧", "Compare", v -> {
            JSONObject capture = current();
            if (capture != null) openCompare(capture);
        }));
        row2.addView(rowButton("🔗", "Share", v -> {
            JSONObject capture = current();
            if (capture != null) {
                CaptureActions.shareLink(this, projectId, capture);
            }
        }));
        row2.addView(rowButton("💬", "Comments", v -> {
            JSONObject capture = current();
            if (capture != null) {
                CaptureActions.openComments(this, projectId, capture);
            }
        }));
        row2.addView(rowButton("⋯", "More", v -> moreMenu()));
        overlay.addView(row2);

        FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        overlayParams.gravity = Gravity.BOTTOM;
        frame.addView(overlay, overlayParams);
        setContentView(frame);

        reload(captureId);
        if (captures.isEmpty()) {
            Toast.makeText(this, "No captures to show — take a photo in "
                    + "the project first.", Toast.LENGTH_LONG).show();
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

    /** Icon-over-label action button for the bottom bar. */
    private Button rowButton(String icon, String label,
                             android.view.View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(icon + "\n" + label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setLineSpacing(0f, 1.1f);
        b.setTextColor(TEXT);
        b.setBackground(Ui.ripple(this,
                Color.argb(46, 0xFF, 0xFF, 0xFF), 12,
                Color.argb(60, 0xFF, 0xFF, 0xFF), 1));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(Ui.dp(this, 60));
        b.setMinimumHeight(Ui.dp(this, 60));
        b.setPadding(Ui.dp(this, 2), Ui.dp(this, 6),
                Ui.dp(this, 2), Ui.dp(this, 6));
        b.setContentDescription(label);
        b.setOnClickListener(onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(Ui.dp(this, 3), Ui.dp(this, 8), Ui.dp(this, 3), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private JSONObject current() {
        return index >= 0 && index < captures.size() ? captures.get(index) : null;
    }

    /** Re-read project.json; keep showing keepCaptureId if given. */
    private void reload(String keepCaptureId) {
        captures.clear();
        JSONObject project = projectId == null ? null
                : ProjectStore.load(this, projectId);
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
        stopPlayback();
        index = newIndex;
        JSONObject capture = captures.get(index);
        String captureId = capture.optString("id");

        boolean hasGps = !capture.isNull("latitude") && !capture.isNull("longitude");
        stampView.setText(AppSettings.stamp(this, capture.optLong("taken_at"),
                hasGps ? capture.optDouble("latitude") : 0,
                hasGps ? capture.optDouble("longitude") : 0,
                hasGps)
                + "  ·  " + (index + 1) + " / " + captures.size());

        StringBuilder info = new StringBuilder();
        if (!capture.optString("author_name").trim().isEmpty()) {
            info.append("By ").append(capture.optString("author_name"))
                    .append("\n");
        }
        if (capture.optBoolean("original_removed")) {
            info.append("Original deleted from this phone after "
                    + "upload — it is on your server (Data & storage "
                    + "can re-download it).\n");
        }
        if (!capture.optString("note").isEmpty()) {
            info.append(capture.optString("note")).append("\n");
        }
        String tags = ProjectStore.tagsCsv(capture);
        if (!tags.isEmpty()) info.append("Tags: ").append(tags).append("\n");
        info.append(capture.optString("file_name"));
        if (!capture.optString("markup_file").trim().isEmpty()) {
            info.append(" · markup copy shown");
        } else if (!capture.optString("scan_file").trim().isEmpty()) {
            info.append(" · document scan shown");
        } else if (!capture.optString("stamped_file").trim().isEmpty()) {
            info.append(" · stamped copy shown");
        }
        if ("document".equals(capture.optString("kind"))) {
            info.append(" · document");
        }
        if (!capture.optString("voice_file").trim().isEmpty()) {
            info.append("\n🎙 Voice note attached");
        }
        if (!capture.optString("transcript").trim().isEmpty()) {
            info.append("\nTranscript: ").append(capture.optString("transcript"));
        }
        if (!capture.optString("document_text").trim().isEmpty()) {
            info.append("\nDocument text: ")
                    .append(capture.optString("document_text"));
        }
        JSONArray codes = capture.optJSONArray("codes");
        if (codes != null) {
            for (int i = 0; i < codes.length(); i++) {
                JSONObject code = codes.optJSONObject(i);
                if (code != null) {
                    info.append("\nCode (").append(code.optString("format"))
                            .append("): ").append(code.optString("value"));
                }
            }
        }
        JSONArray measurements = capture.optJSONArray("measurements");
        if (measurements != null) {
            for (int i = 0; i < measurements.length(); i++) {
                JSONObject m = measurements.optJSONObject(i);
                if (m != null) {
                    info.append("\nMeasurement: ");
                    if (!m.optString("label").isEmpty()) {
                        info.append(m.optString("label")).append(": ");
                    }
                    info.append(trimNumber(m.optDouble("value")))
                            .append(" ").append(m.optString("unit"));
                }
            }
        }
        if (capture.has("sharpness") && !capture.isNull("sharpness")) {
            double sharpness = capture.optDouble("sharpness");
            info.append("\nSharpness score ")
                    .append(Math.round(sharpness))
                    .append(sharpness < 100
                            ? " · ⚠ may be blurry / low detail"
                            : " · looks sharp");
        }
        String hash = capture.optString("sha256");
        if (hash.length() >= 12) {
            info.append("\nFile fingerprint (SHA-256) ")
                    .append(hash.substring(0, 12)).append("…");
        }
        infoView.setText(info.toString());

        prevButton.setEnabled(index > 0);
        prevButton.setAlpha(index > 0 ? 1f : 0.45f);
        nextButton.setEnabled(index < captures.size() - 1);
        nextButton.setAlpha(index < captures.size() - 1 ? 1f : 0.45f);
        boolean favourite = capture.optBoolean("favourite");
        if (favouriteButton != null) {
            favouriteButton.setText((favourite ? "★" : "☆")
                    + "\n" + (favourite ? "Favourited" : "Favourite"));
            favouriteButton.setContentDescription(favourite
                    ? "Favourited — tap to remove favourite"
                    : "Mark favourite");
        }

        boolean isVideo = isVideo(capture);
        playButton.setVisibility(isVideo
                ? android.view.View.VISIBLE : android.view.View.GONE);
        // Never leave the previous capture under this stamp/info.
        image.setImageBitmap(null);
        if (shownBitmap != null && !shownBitmap.isRecycled()) {
            shownBitmap.recycle();
        }
        shownBitmap = null;
        File file = ProjectStore.displayFile(this, projectId, capture);
        final int generation = ++decodeGeneration;
        decodePool.execute(() -> {
            // Queued behind a decode the user has already swiped
            // past this one too: skip without touching the file.
            if (generation != decodeGeneration) return;
            Bitmap bitmap = isVideo ? PhotoFiles.videoFrame(file, 1280)
                    : PhotoFiles.decodeDownsampled(file, 2048);
            runOnUiThread(() -> {
                JSONObject now = current();
                if (!isFinishing() && !isDestroyed() && now != null
                        && captureId.equals(now.optString("id"))) {
                    if (bitmap != null) {
                        shownBitmap = bitmap;
                        image.setImageBitmap(bitmap);
                    } else {
                        Toast.makeText(this, "Could not open this photo. It may still be on your server — check Data & storage.",
                                Toast.LENGTH_LONG).show();
                    }
                } else if (bitmap != null && !bitmap.isRecycled()) {
                    // Stale decode (user swiped on, or screen gone):
                    // free it now instead of leaving it to GC.
                    bitmap.recycle();
                }
            });
        });
    }

    // ---------- 0.3.0 actions ----------

    private boolean isVideo(JSONObject capture) {
        return "video".equals(capture.optString("kind"))
                || capture.optString("file_name")
                        .toLowerCase(java.util.Locale.US).endsWith(".mp4");
    }

    private static String trimNumber(double v) {
        String s = String.format(java.util.Locale.US, "%.3f", v);
        while (s.contains(".") && s.endsWith("0")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void moreMenu() {
        JSONObject capture = current();
        if (capture == null) return;
        boolean canWrite = CrewStore.canWrite(this);
        boolean hasVoice = !capture.optString("voice_file").trim().isEmpty();
        List<String> items = new ArrayList<>();
        if (canWrite) {
            items.add("Pair as before/after…");
            items.add("Scan barcode/QR (scanner app)");
            items.add("Enter code manually");
            items.add("Dictate transcript (speech-to-text)");
        }
        if (hasVoice) items.add("Play voice note");
        if (items.isEmpty()) {
            toast("Nothing more here — client viewer is read-only.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(capture.optString("file_name"))
                .setItems(items.toArray(new String[0]), (dialog, which) -> {
                    String chosen = items.get(which);
                    if (chosen.startsWith("Pair")) {
                        pairDialog(capture);
                    } else if (chosen.startsWith("Scan")) {
                        scanCode();
                    } else if (chosen.startsWith("Enter")) {
                        manualCodeDialog(capture);
                    } else if (chosen.startsWith("Dictate")) {
                        dictate();
                    } else if (chosen.startsWith("Play voice")) {
                        playVoice(capture);
                    }
                })
                .show();
    }

    // ----- voice notes -----

    private void voiceDialog() {
        JSONObject capture = current();
        if (capture == null) return;
        boolean hasVoice = !capture.optString("voice_file").trim().isEmpty();
        String[] items = hasVoice
                ? new String[]{"▶ Play voice note", "Record again (replaces)",
                        "Dictate transcript", "Delete voice note"}
                : new String[]{"● Record voice note", "Dictate transcript"};
        new AlertDialog.Builder(this)
                .setTitle("Voice note")
                .setItems(items, (dialog, which) -> {
                    if (hasVoice) {
                        switch (which) {
                            case 0: playVoice(capture); break;
                            case 1: startRecording(capture); break;
                            case 2: dictate(); break;
                            case 3: deleteVoice(capture); break;
                            default: break;
                        }
                    } else if (which == 0) {
                        startRecording(capture);
                    } else {
                        dictate();
                    }
                })
                .show();
    }

    private void startRecording(JSONObject capture) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            boolean asked = getSharedPreferences("camera_prefs", MODE_PRIVATE)
                    .getBoolean("audio_asked", false);
            if (!asked || shouldShowRequestPermissionRationale(
                    Manifest.permission.RECORD_AUDIO)) {
                getSharedPreferences("camera_prefs", MODE_PRIVATE).edit()
                        .putBoolean("audio_asked", true).apply();
                requestPermissions(
                        new String[]{Manifest.permission.RECORD_AUDIO},
                        REQ_AUDIO_PERMISSION);
                toast("Microphone permission is needed for voice notes.");
            } else {
                // Permanently denied: explain instead of re-asking
                // into an auto-denied loop every tap.
                toast("Microphone permission is off for SiteCam. "
                        + "Enable it in Android Settings > Apps > "
                        + "SiteCam > Permissions to record voice notes.");
            }
            return;
        }
        stopPlayback();
        String voiceName = PhotoFiles.voiceName(capture.optString("file_name"));
        // Record to a temp file: Discard / too-short must keep any
        // previous voice note, not delete it.
        recordingFile = ProjectStore.childFile(
                ProjectStore.projectDir(this, projectId),
                voiceName + ".tmp");
        recordingCaptureId = capture.optString("id");
        try {
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(64_000);
            recorder.setAudioSamplingRate(44_100);
            recorder.setOutputFile(recordingFile.getAbsolutePath());
            recorder.setMaxDuration(300_000);
            recorder.setOnInfoListener((mr, what, extra) -> {
                if (what == MediaRecorder
                        .MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    runOnUiThread(() -> {
                        if (recordingDialog != null) {
                            recordingDialog.dismiss();
                        }
                        finishRecording(true);
                    });
                }
            });
            recorder.prepare();
            recorder.start();
        } catch (Exception e) {
            releaseRecorder();
            toast("Could not start recording: " + e.getMessage());
            return;
        }
        recordingStartedAt = System.currentTimeMillis();
        recordingDialog = new AlertDialog.Builder(this)
                .setTitle("🎙 Voice note")
                .setMessage("Recording… 0s")
                .setPositiveButton("Stop & save", (d, w) -> finishRecording(true))
                .setNegativeButton("Discard", (d, w) -> finishRecording(false))
                .setCancelable(false)
                .show();
        handler.postDelayed(recordingTick, 1000);
    }

    private void finishRecording(boolean save) {
        handler.removeCallbacks(recordingTick);
        recordingDialog = null;
        boolean ok = false;
        if (recorder != null) {
            try {
                recorder.stop();
                ok = true;
            } catch (Exception e) {
                ok = false; // e.g. stopped too quickly; no usable audio
            }
        }
        releaseRecorder();
        if (!save || !ok || recordingFile == null
                || !recordingFile.exists() || recordingFile.length() == 0) {
            if (recordingFile != null) recordingFile.delete();
            toast(save ? "Recording too short — nothing saved."
                    : "Voice note discarded.");
            recordingFile = null;
            recordingCaptureId = null;
            return;
        }
        // Promote the temp recording over any previous voice note.
        String tempName = recordingFile.getName();
        String voiceName = tempName.endsWith(".tmp")
                ? tempName.substring(0, tempName.length() - 4) : tempName;
        File target = new File(recordingFile.getParentFile(), voiceName);
        if (target.exists()) target.delete();
        if (!recordingFile.renameTo(target)) {
            recordingFile.delete();
            toast("Could not save voice note file.");
            recordingFile = null;
            recordingCaptureId = null;
            return;
        }
        try {
            JSONObject patch = new JSONObject();
            patch.put("voice_file", voiceName);
            JSONObject updated = ProjectStore.updateCapture(
                    this, projectId, recordingCaptureId, patch);
            if (updated == null) {
                toast("Voice note recorded but metadata failed.");
            } else {
                ProjectStore.maybeAutoUpload(this, projectId, updated);
                toast("Voice note saved.");
            }
            reload(recordingCaptureId);
        } catch (Exception e) {
            toast("Could not save voice note metadata.");
        }
        recordingFile = null;
        recordingCaptureId = null;
    }

    private void releaseRecorder() {
        if (recorder != null) {
            try { recorder.release(); } catch (Exception ignored) {}
            recorder = null;
        }
    }

    private void playVoice(JSONObject capture) {
        String voice = capture.optString("voice_file");
        if (voice.trim().isEmpty()) {
            toast("No voice note on this capture yet.");
            return;
        }
        File file = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), voice);
        if (!file.exists()) {
            toast("Voice note file is missing.");
            return;
        }
        if (player != null
                && capture.optString("id").equals(playingVoiceCaptureId)) {
            stopPlayback();
            toast("Voice note stopped.");
            return;
        }
        stopPlayback();
        try {
            player = new MediaPlayer();
            player.setDataSource(file.getAbsolutePath());
            player.setOnCompletionListener(mp -> stopPlayback());
            player.prepare();
            player.start();
            playingVoiceCaptureId = capture.optString("id");
            toast("Playing voice note… tap Play again to stop.");
        } catch (Exception e) {
            stopPlayback();
            toast("Could not play voice note"
                    + (e.getMessage() == null ? "." : ": " + e.getMessage()));
        }
    }

    private void stopPlayback() {
        playingVoiceCaptureId = null;
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
            player = null;
        }
    }

    private void deleteVoice(JSONObject capture) {
        String voice = capture.optString("voice_file");
        stopPlayback();
        if (!voice.trim().isEmpty()) {
            ProjectStore.childFile(ProjectStore.projectDir(this, projectId), voice).delete();
        }
        boolean ok = false;
        try {
            JSONObject patch = new JSONObject();
            patch.put("voice_file", "");
            JSONObject updated = ProjectStore.updateCapture(this, projectId,
                    capture.optString("id"), patch);
            ok = updated != null;
            ProjectStore.maybeAutoUpload(this, projectId, updated);
        } catch (Exception ignored) {
        }
        toast(ok ? "Voice note deleted."
                : "Voice file removed but metadata update failed.");
        reload(capture.optString("id"));
    }

    // ----- speech-to-text -----

    private void dictate() {
        if (current() == null) return;
        pendingDictationCaptureId = current().optString("id");
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT,
                "Dictate a note for this capture");
        // Ask for on-device recognition; the recogniser service decides
        // what it can do offline. SiteCam itself sends nothing anywhere.
        intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
        if (!SpeechRecognizer.isRecognitionAvailable(this)
                || intent.resolveActivity(getPackageManager()) == null) {
            toast("No speech recogniser is available on this device. "
                    + "You can still record a voice note and type the note.");
            return;
        }
        try {
            startActivityForResult(intent, REQ_SPEECH);
        } catch (Exception e) {
            toast("Speech recogniser could not start: " + e.getMessage());
        }
    }

    // ----- barcode / QR -----

    private void scanCode() {
        if (current() == null) return;
        pendingScanCaptureId = current().optString("id");
        // ZXing scanner-app intent. SiteCam does not bundle a barcode
        // engine (see FEATURES.md); any installed scanner app that
        // answers this intent works, otherwise manual entry is offered.
        Intent intent = new Intent("com.google.zxing.client.android.SCAN");
        intent.putExtra("SCAN_MODE", "QR_CODE_MODE,PRODUCT_MODE,ONE_D_MODE");
        if (intent.resolveActivity(getPackageManager()) == null) {
            toast("No barcode scanner app found. Install one (e.g. a ZXing "
                    + "scanner) or enter the code manually.");
            manualCodeDialog(current());
            return;
        }
        try {
            startActivityForResult(intent, REQ_SCAN);
        } catch (Exception e) {
            toast("Scanner could not start: " + e.getMessage());
        }
    }

    private void manualCodeDialog(JSONObject capture) {
        if (capture == null) return;
        EditText input = new EditText(this);
        input.setHint("Code value (e.g. serial number under the barcode)");
        new AlertDialog.Builder(this)
                .setTitle("Enter code manually")
                .setView(input)
                .setPositiveButton("Save", (d, w) ->
                        addCode(capture, "manual", input.getText().toString()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void addCode(JSONObject capture, String format, String value) {
        if (capture == null || value == null || value.trim().isEmpty()) {
            toast("Empty code — nothing saved.");
            return;
        }
        try {
            JSONArray codes = capture.optJSONArray("codes");
            if (codes == null) codes = new JSONArray();
            for (int i = 0; i < codes.length(); i++) {
                JSONObject existing = codes.optJSONObject(i);
                if (existing != null
                        && format.equals(existing.optString("format"))
                        && value.trim().equals(existing.optString("value"))) {
                    toast("That code is already recorded.");
                    return;
                }
            }
            JSONObject code = new JSONObject();
            code.put("format", format);
            code.put("value", value.trim());
            code.put("scanned_at", System.currentTimeMillis() / 1000);
            codes.put(code);
            JSONObject patch = new JSONObject();
            patch.put("codes", codes);
            JSONObject updated = ProjectStore.updateCapture(this, projectId,
                    capture.optString("id"), patch);
            if (updated == null) {
                toast("Could not save code.");
                return;
            }
            ProjectStore.maybeAutoUpload(this, projectId, updated);
            toast("Code saved: " + value.trim());
            reload(capture.optString("id"));
        } catch (Exception e) {
            toast("Could not save code.");
        }
    }

    // ----- before/after pairing -----

    private JSONObject pairFor(String captureId) {
        if (captureId == null || projectId == null) return null;
        JSONObject project = ProjectStore.load(this, projectId);
        JSONArray pairs = project == null ? null : project.optJSONArray("pairs");
        if (pairs == null) return null;
        for (int i = 0; i < pairs.length(); i++) {
            JSONObject pair = pairs.optJSONObject(i);
            if (pair != null && (captureId.equals(pair.optString("before_id"))
                    || captureId.equals(pair.optString("after_id")))) {
                return pair;
            }
        }
        return null;
    }

    private void openCompare(JSONObject capture) {
        JSONObject pair = pairFor(capture.optString("id"));
        if (pair == null) {
            if (CrewStore.canWrite(this)) {
                // Compare with nothing paired: go straight to
                // pairing instead of a toast-only dead end.
                pairDialog(capture);
            } else {
                toast("This capture is not paired for before/after.");
            }
            return;
        }
        Intent intent = new Intent(this, CompareActivity.class);
        intent.putExtra(CompareActivity.EXTRA_PROJECT_ID, projectId);
        intent.putExtra(CompareActivity.EXTRA_BEFORE_ID,
                pair.optString("before_id"));
        intent.putExtra(CompareActivity.EXTRA_AFTER_ID,
                pair.optString("after_id"));
        startActivity(intent);
    }

    private void pairDialog(JSONObject capture) {
        String captureId = capture.optString("id");
        List<JSONObject> others = new ArrayList<>();
        for (JSONObject c : captures) {
            if (!captureId.equals(c.optString("id"))) others.add(c);
        }
        if (others.isEmpty()) {
            toast("Take another capture first — a pair needs two.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("This capture is the…")
                .setItems(new String[]{"Before photo", "After photo"},
                        (dialog, which) -> {
                            boolean thisIsBefore = which == 0;
                            String[] labels = new String[others.size()];
                            for (int i = 0; i < others.size(); i++) {
                                JSONObject other = others.get(i);
                                boolean hasGps = !other.isNull("latitude")
                                        && !other.isNull("longitude");
                                labels[i] = AppSettings.stamp(this, other.optLong("taken_at"),
                                        hasGps ? other.optDouble("latitude") : 0,
                                        hasGps ? other.optDouble("longitude") : 0,
                                        hasGps)
                                        + (other.optString("note").isEmpty() ? ""
                                                : " · " + other.optString("note"))
                                        + "\n" + other.optString("file_name");
                            }
                            new AlertDialog.Builder(this)
                                    .setTitle(thisIsBefore
                                            ? "Pick the after photo"
                                            : "Pick the before photo")
                                    .setItems(labels, (d2, picked) -> {
                                        JSONObject other = others.get(picked);
                                        savePair(thisIsBefore ? captureId
                                                        : other.optString("id"),
                                                thisIsBefore
                                                        ? other.optString("id")
                                                        : captureId);
                                    })
                                    .show();
                        })
                .show();
    }

    private void savePair(String beforeId, String afterId) {
        JSONObject project = projectId == null ? null
                : ProjectStore.load(this, projectId);
        if (project == null) {
            toast("Could not save pair.");
            return;
        }
        try {
            JSONArray pairs = project.optJSONArray("pairs");
            if (pairs == null) {
                pairs = new JSONArray();
                project.put("pairs", pairs);
            }
            // A capture belongs to at most one pair (mirrors Rust core).
            for (int i = pairs.length() - 1; i >= 0; i--) {
                JSONObject pair = pairs.optJSONObject(i);
                if (pair != null && (beforeId.equals(pair.optString("before_id"))
                        || beforeId.equals(pair.optString("after_id"))
                        || afterId.equals(pair.optString("before_id"))
                        || afterId.equals(pair.optString("after_id")))) {
                    pairs.remove(i);
                }
            }
            JSONObject pair = new JSONObject();
            pair.put("id", java.util.UUID.randomUUID().toString());
            pair.put("label", "");
            pair.put("before_id", beforeId);
            pair.put("after_id", afterId);
            pair.put("created_at", System.currentTimeMillis() / 1000);
            pairs.put(pair);
            ProjectStore.save(this, project);
            toast("Before/after pair saved.");
            JSONObject capture = current();
            if (capture != null) openCompare(capture);
        } catch (Exception e) {
            toast("Could not save pair.");
        }
    }

    // ----- results / lifecycle -----

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        JSONObject capture = current();
        if (requestCode == REQ_MARKUP
                || requestCode == CaptureActions.REQ_REFRESH) {
            // Markup or comments: re-read so edits show immediately.
            if (capture != null) reload(capture.optString("id"));
            return;
        }
        if (resultCode != RESULT_OK) return;
        // Speech/scan results belong to the capture they were
        // started on, even if the viewer moved meanwhile.
        if (requestCode == REQ_SPEECH && pendingDictationCaptureId != null) {
            JSONObject target = captureById(pendingDictationCaptureId);
            if (target != null) capture = target;
            pendingDictationCaptureId = null;
        }
        if (requestCode == REQ_SCAN && pendingScanCaptureId != null) {
            JSONObject target = captureById(pendingScanCaptureId);
            if (target != null) capture = target;
            pendingScanCaptureId = null;
        }
        if (capture == null) return;
        if (requestCode == REQ_SPEECH && data != null) {
            ArrayList<String> results = data.getStringArrayListExtra(
                    RecognizerIntent.EXTRA_RESULTS);
            if (results == null || results.isEmpty()
                    || results.get(0).trim().isEmpty()) {
                toast("Nothing was recognised.");
                return;
            }
            String dictated = results.get(0).trim();
            String transcript = capture.optString("transcript").trim();
            transcript = transcript.isEmpty() ? dictated
                    : transcript + " " + dictated;
            try {
                JSONObject patch = new JSONObject();
                patch.put("transcript", transcript);
                JSONObject updated = ProjectStore.updateCapture(this, projectId,
                        capture.optString("id"), patch);
                if (updated == null) {
                    toast("Could not save transcript.");
                    return;
                }
                ProjectStore.maybeAutoUpload(this, projectId, updated);
                toast("Transcript saved.");
                reload(capture.optString("id"));
            } catch (Exception e) {
                toast("Could not save transcript.");
            }
        } else if (requestCode == REQ_SCAN && data != null) {
            String contents = data.getStringExtra("SCAN_RESULT");
            String format = data.getStringExtra("SCAN_RESULT_FORMAT");
            if (contents == null || contents.trim().isEmpty()) {
                toast("Scan returned no code.");
                return;
            }
            addCode(capture, format == null || format.trim().isEmpty()
                    ? "scanned" : format.trim(), contents);
        }
    }

    private JSONObject captureById(String captureId) {
        if (captureId == null) return null;
        for (JSONObject c : captures) {
            if (captureId.equals(c.optString("id"))) return c;
        }
        return null;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_AUDIO_PERMISSION) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            JSONObject capture = current();
            if (granted && capture != null) startRecording(capture);
            else if (!granted) {
                toast("Microphone permission denied — voice notes are off, "
                        + "everything else still works.");
            }
        }
    }

    @Override
    protected void onDestroy() {
        decodeGeneration++;
        decodePool.shutdownNow();
        handler.removeCallbacks(recordingTick);
        if (recordingDialog != null) {
            recordingDialog.dismiss();
            recordingDialog = null;
        }
        if (recorder != null) {
            try { recorder.stop(); } catch (Exception ignored) {}
            releaseRecorder();
            // Unsaved temp recording: previous voice note (if any)
            // is untouched and still referenced.
            if (recordingFile != null) recordingFile.delete();
            recordingFile = null;
        }
        stopPlayback();
        if (shownBitmap != null && !shownBitmap.isRecycled()) {
            shownBitmap.recycle();
        }
        shownBitmap = null;
        super.onDestroy();
    }
}
