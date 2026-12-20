package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Project feed (0.5.0): the activity timeline plus comments —
 * project-level here, per-capture from the viewer (or by picking a
 * capture here). Comments support @mentions resolved against the
 * crew list in the Rust core. Viewers are read-only; authors can
 * edit/delete their own comments, admins any.
 */
public class FeedActivity extends Activity {
    static final String EXTRA_PROJECT_ID = "project_id";
    static final String EXTRA_CAPTURE_ID = "capture_id";

    private String projectId;
    private String captureId; // null/empty = project feed
    private LinearLayout root;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        captureId = getIntent().getStringExtra(EXTRA_CAPTURE_ID);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);
        setContentView(scroll);
        show();
    }

    private String when(long seconds) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                .format(new Date(seconds * 1000));
    }

    private JSONObject captureById(JSONObject project, String id) {
        return ProjectStore.findCapture(project, id);
    }

    private void show() {
        JSONObject project = ProjectStore.load(this, projectId);
        root.removeAllViews();
        if (project == null) {
            root.addView(Ui.text(this, "Project not found.", 16, Ui.TEXT));
            return;
        }
        boolean captureMode = captureId != null && !captureId.isEmpty();
        root.addView(Ui.text(this,
                captureMode ? "Capture comments" : "Project feed",
                26, Ui.TEXT));
        root.addView(Ui.text(this, project.optString("name")
                + " · you are " + CrewStore.describeCurrent(this),
                14, Ui.MUTED));
        if (captureMode) {
            JSONObject capture = captureById(project, captureId);
            if (capture != null) {
                root.addView(Ui.text(this,
                        capture.optString("file_name")
                                + (capture.optString("note").isEmpty() ? ""
                                        : " · " + capture.optString("note")),
                        14, Ui.ACCENT));
            }
        }

        // Comments thread.
        root.addView(Ui.text(this, "Comments", 19, Ui.TEXT));
        List<JSONObject> comments = commentsFor(project,
                captureMode ? captureId : "");
        if (comments.isEmpty()) {
            root.addView(Ui.text(this, "No comments yet.", 15, Ui.MUTED));
        }
        for (JSONObject comment : comments) {
            addCommentView(project, comment);
        }
        if (!captureMode) {
            // Capture comments, grouped under their capture.
            JSONArray all = project.optJSONArray("comments");
            boolean anyCaptureComments = false;
            if (all != null) {
                for (int i = 0; i < all.length(); i++) {
                    JSONObject c = all.optJSONObject(i);
                    if (c != null && !c.optString("capture_id").isEmpty()) {
                        anyCaptureComments = true;
                        break;
                    }
                }
            }
            if (anyCaptureComments) {
                root.addView(Ui.text(this, "On captures", 19, Ui.TEXT));
                JSONArray captures = project.optJSONArray("captures");
                if (captures != null) {
                    for (int i = captures.length() - 1; i >= 0; i--) {
                        JSONObject capture = captures.optJSONObject(i);
                        if (capture == null) continue;
                        List<JSONObject> thread = commentsFor(project,
                                capture.optString("id"));
                        if (thread.isEmpty()) continue;
                        root.addView(Ui.text(this,
                                capture.optString("file_name"),
                                15, Ui.ACCENT));
                        for (JSONObject comment : thread) {
                            addCommentView(project, comment);
                        }
                    }
                }
            }
        }

        if (CrewStore.canWrite(this)) {
            root.addView(Ui.button(this,
                    captureMode ? "+ Comment on this capture"
                            : "+ Comment on this project",
                    v -> commentDialog(null,
                            captureMode ? captureId : "")));
            if (!captureMode) {
                root.addView(Ui.button(this,
                        "+ Comment on a capture…", v -> pickCapture()));
            }
        } else {
            root.addView(Ui.text(this,
                    "Client viewer is read-only — comments are disabled.",
                    14, Ui.MUTED));
        }

        if (!captureMode) {
            root.addView(Ui.text(this, "Activity", 19, Ui.TEXT));
            JSONArray activity = project.optJSONArray("activity");
            if (activity == null || activity.length() == 0) {
                root.addView(Ui.text(this,
                        "Nothing yet. Captures, comments, forms, "
                                + "invoices, uploads and syncs land here.",
                        15, Ui.MUTED));
            } else {
                List<JSONObject> events = new ArrayList<>();
                for (int i = 0; i < activity.length(); i++) {
                    JSONObject e = activity.optJSONObject(i);
                    if (e != null) events.add(e);
                }
                events.sort((a, b) -> Long.compare(
                        b.optLong("created_at"), a.optLong("created_at")));
                String currentDay = null;
                java.text.SimpleDateFormat dayFormat =
                        new java.text.SimpleDateFormat("yyyy-MM-dd",
                                java.util.Locale.US);
                for (JSONObject event : events) {
                    String day = dayFormat.format(
                            new java.util.Date(event.optLong("created_at") * 1000));
                    if (!day.equals(currentDay)) {
                        currentDay = day;
                        root.addView(Ui.text(this, day, 15, Ui.ACCENT));
                    }
                    root.addView(Ui.text(this,
                            when(event.optLong("created_at")) + " · "
                                    + event.optString("actor_name")
                                    + " — " + event.optString("detail"),
                            14, Ui.MUTED));
                }
            }
        }
        root.addView(Ui.button(this, "← Back", v -> finish()));
    }

    private List<JSONObject> commentsFor(JSONObject project, String forCapture) {
        List<JSONObject> out = new ArrayList<>();
        JSONArray comments = project.optJSONArray("comments");
        if (comments != null) {
            for (int i = 0; i < comments.length(); i++) {
                JSONObject c = comments.optJSONObject(i);
                if (c != null && forCapture.equals(
                        c.optString("capture_id"))) {
                    out.add(c);
                }
            }
        }
        out.sort((a, b) -> Long.compare(a.optLong("created_at"),
                b.optLong("created_at")));
        return out;
    }

    private void addCommentView(JSONObject project, JSONObject comment) {
        StringBuilder line = new StringBuilder();
        line.append(Native.initials(comment.optString("author_name")))
                .append(" · ").append(comment.optString("author_name"))
                .append(" · ").append(when(comment.optLong("created_at")));
        if (comment.optLong("edited_at") > 0) line.append(" (edited)");
        JSONArray mentions = comment.optJSONArray("mentions");
        if (mentions != null && mentions.length() > 0) {
            List<String> names = new ArrayList<>();
            JSONArray crew = CrewStore.crewJsonForMentions(this, project);
            for (int i = 0; i < mentions.length(); i++) {
                JSONObject member = CrewStore.find(crew,
                        mentions.optString(i));
                if (member != null) names.add(member.optString("name"));
            }
            if (!names.isEmpty()) {
                line.append("\nMentions: ").append(String.join(", ", names));
            }
        }
        root.addView(Ui.text(this, line.toString(), 13, Ui.ACCENT));
        root.addView(Ui.text(this, comment.optString("body"), 16, Ui.TEXT));
        boolean mine = CrewStore.currentId(this)
                .equals(comment.optString("author_id"));
        if (CrewStore.canWrite(this) && (mine || CrewStore.isAdmin(this))) {
            root.addView(Ui.button(this, "Edit / delete comment", v -> {
                new AlertDialog.Builder(this)
                        .setTitle("Comment")
                        .setItems(new String[]{"Edit", "Delete"},
                                (d, which) -> {
                                    if (which == 0) {
                                        commentDialog(comment,
                                                comment.optString(
                                                        "capture_id"));
                                    } else {
                                        deleteComment(comment);
                                    }
                                })
                        .show();
            }));
        }
    }

    private void pickCapture() {
        JSONObject project = ProjectStore.load(this, projectId);
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures == null || captures.length() == 0) {
            Toast.makeText(this, "No captures yet.", Toast.LENGTH_LONG)
                    .show();
            return;
        }
        List<JSONObject> list = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (int i = captures.length() - 1; i >= 0; i--) {
            JSONObject c = captures.optJSONObject(i);
            if (c == null) continue;
            list.add(c);
            labels.add(c.optString("file_name")
                    + (c.optString("note").isEmpty() ? ""
                            : " · " + c.optString("note")));
        }
        new AlertDialog.Builder(this)
                .setTitle("Comment on which capture?")
                .setItems(labels.toArray(new String[0]), (d, which) ->
                        commentDialog(null,
                                list.get(which).optString("id")))
                .show();
    }

    private void commentDialog(JSONObject existing, String forCaptureId) {
        JSONObject project = ProjectStore.load(this, projectId);
        EditText input = new EditText(this);
        input.setHint("Comment — @Name mentions a crew member");
        if (existing != null) input.setText(existing.optString("body"));
        StringBuilder hint = new StringBuilder();
        if (project != null) {
            JSONArray crew = CrewStore.crewJsonForMentions(this, project);
            for (int i = 0; i < crew.length(); i++) {
                JSONObject m = crew.optJSONObject(i);
                if (m == null) continue;
                if (hint.length() > 0) hint.append(", ");
                hint.append("@").append(m.optString("name"));
            }
        }
        new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Add comment" : "Edit comment")
                .setMessage(hint.length() == 0 ? null
                        : "Mention crew with " + hint)
                .setView(input)
                .setPositiveButton("Save", (d, w) -> {
                    String body = input.getText().toString().trim();
                    if (body.isEmpty()) return;
                    saveComment(existing, forCaptureId, body);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void saveComment(JSONObject existing, String forCaptureId,
                             String body) {
        JSONObject project = ProjectStore.load(this, projectId);
        if (project == null) return;
        try {
            JSONArray comments = project.optJSONArray("comments");
            if (comments == null) {
                comments = new JSONArray();
                project.put("comments", comments);
            }
            JSONArray crew = CrewStore.crewJsonForMentions(this, project);
            JSONArray mentions = new JSONArray(
                    Native.mentionsJson(body, crew.toString()));
            if (existing == null) {
                JSONObject comment = new JSONObject();
                comment.put("id", UUID.randomUUID().toString());
                comment.put("capture_id",
                        forCaptureId == null ? "" : forCaptureId);
                CrewStore.stampAuthor(this, comment);
                comment.put("body", body);
                comment.put("created_at", System.currentTimeMillis() / 1000);
                comment.put("edited_at", 0);
                comment.put("mentions", mentions);
                comments.put(comment);
                ActivityLog.append(this, project, "comment",
                        (forCaptureId == null || forCaptureId.isEmpty()
                                ? "Commented on the project: "
                                : "Commented on a capture: ")
                                + preview(body),
                        forCaptureId == null ? "" : forCaptureId);
            } else {
                for (int i = 0; i < comments.length(); i++) {
                    JSONObject c = comments.optJSONObject(i);
                    if (c != null && existing.optString("id")
                            .equals(c.optString("id"))) {
                        c.put("body", body);
                        c.put("edited_at", System.currentTimeMillis() / 1000);
                        c.put("mentions", mentions);
                        break;
                    }
                }
            }
            ProjectStore.save(this, project);
            Toast.makeText(this, "Comment saved.", Toast.LENGTH_LONG).show();
            show();
        } catch (Exception e) {
            Toast.makeText(this, "Could not save comment: "
                    + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void deleteComment(JSONObject comment) {
        JSONObject project = ProjectStore.load(this, projectId);
        if (project == null) return;
        JSONArray comments = project.optJSONArray("comments");
        if (comments != null) {
            for (int i = comments.length() - 1; i >= 0; i--) {
                JSONObject c = comments.optJSONObject(i);
                if (c != null && comment.optString("id")
                        .equals(c.optString("id"))) {
                    comments.remove(i);
                }
            }
        }
        try {
            ProjectStore.save(this, project);
        } catch (Exception ignored) {
        }
        Toast.makeText(this, "Comment deleted.", Toast.LENGTH_LONG).show();
        show();
    }

    private String preview(String body) {
        String oneLine = body.replace('\n', ' ');
        return oneLine.length() > 80
                ? oneLine.substring(0, 80) + "…" : oneLine;
    }
}
