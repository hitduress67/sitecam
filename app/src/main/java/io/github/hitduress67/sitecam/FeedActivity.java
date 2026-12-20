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
    private boolean built;
    private boolean dialogShowing;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        projectId = getIntent().getStringExtra(EXTRA_PROJECT_ID);
        captureId = getIntent().getStringExtra(EXTRA_CAPTURE_ID);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scroll.addView(root);
        setContentView(scroll);
        AppLock.install(getApplication());
        show();
        built = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (built && !dialogShowing) show();
    }

    private String when(long seconds) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                .format(new Date(seconds * 1000));
    }

    private JSONObject captureById(JSONObject project, String id) {
        return ProjectStore.findCapture(project, id);
    }

    private void show() {
        JSONObject project = projectId == null || projectId.isEmpty()
                ? null : ProjectStore.load(this, projectId);
        root.removeAllViews();
        if (project == null) {
            root.addView(Ui.text(this, "Project not found.", 16, Ui.TEXT));
            root.addView(Ui.text(this,
                    "It may have been deleted on this phone.",
                    14, Ui.MUTED));
            root.addView(Ui.button(this, "← Back", v -> finish()));
            return;
        }
        boolean captureMode = captureId != null && !captureId.isEmpty();
        if (captureMode && captureById(project, captureId) == null) {
            // A bogus/deleted capture must not collect comments
            // that belong to nothing.
            root.addView(Ui.text(this, "Capture not found", 26, Ui.TEXT));
            root.addView(Ui.text(this,
                    "That capture is no longer in “"
                            + project.optString("name")
                            + "”, so it cannot be commented on.",
                    15, Ui.MUTED));
            root.addView(Ui.button(this, "Project feed", v -> {
                captureId = "";
                show();
            }));
            root.addView(Ui.button(this, "← Back", v -> finish()));
            return;
        }
        Ui.screenHeader(this, root,
                captureMode ? "Capture comments" : "Activity & comments",
                v -> finish());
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
        root.addView(Ui.sectionTitle(this, "Comments"));
        List<JSONObject> comments = commentsFor(project,
                captureMode ? captureId : "");
        if (comments.isEmpty()) {
            root.addView(Ui.text(this, CrewStore.canWrite(this)
                    ? "No comments yet. Add the first one below — "
                            + "use @name to mention a teammate."
                    : "No comments yet.", 15, Ui.MUTED));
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
                root.addView(Ui.sectionTitle(this, "On captures"));
                // Group once: commentsFor per capture rescanned
                // every comment for every capture.
                java.util.Map<String, List<JSONObject>> byCapture =
                        new java.util.HashMap<>();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject c = all.optJSONObject(i);
                    if (c != null && !c.optString("capture_id").isEmpty()) {
                        byCapture.computeIfAbsent(
                                c.optString("capture_id"),
                                k -> new ArrayList<>()).add(c);
                    }
                }
                for (List<JSONObject> thread : byCapture.values()) {
                    thread.sort((a, b) -> Long.compare(
                            a.optLong("created_at"),
                            b.optLong("created_at")));
                }
                JSONArray captures = project.optJSONArray("captures");
                if (captures != null) {
                    for (int i = captures.length() - 1; i >= 0; i--) {
                        JSONObject capture = captures.optJSONObject(i);
                        if (capture == null) continue;
                        List<JSONObject> thread = byCapture.get(
                                capture.optString("id"));
                        if (thread == null) thread = new ArrayList<>();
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
            root.addView(Ui.primaryButton(this,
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
            root.addView(Ui.sectionTitle(this, "Activity"));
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
        if (comment.optLong("edited_at") > 0) {
            String editor = comment.optString("edited_by_name");
            // An admin editing someone else's comment is attributed
            // to the admin, not silently to the author.
            line.append(editor.isEmpty()
                    || editor.equals(comment.optString("author_name"))
                    ? " (edited)" : " (edited by " + editor + ")");
        }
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
            Toast.makeText(this, "No captures yet — take a photo first, "
                            + "then comment on it.", Toast.LENGTH_LONG)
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
        if (!CrewStore.canWrite(this)) {
            Toast.makeText(this,
                    "Client viewer is read-only — comments are disabled.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        JSONObject project = ProjectStore.load(this, projectId);
        if (project == null) {
            Toast.makeText(this, "That project is no longer on this phone.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (forCaptureId != null && !forCaptureId.isEmpty()
                && captureById(project, forCaptureId) == null) {
            Toast.makeText(this,
                    "That capture is no longer in this project.",
                    Toast.LENGTH_LONG).show();
            show();
            return;
        }
        EditText input = new EditText(this);
        input.setHint("Comment — @Name mentions a crew member");
        input.setContentDescription("Comment");
        input.setMinHeight(Ui.dp(this, 56));
        if (existing != null) input.setText(existing.optString("body"));
        android.widget.TextView error =
                Ui.text(this, "", 14, Ui.DESTRUCTIVE);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.addView(input);
        form.addView(error);
        StringBuilder hint = new StringBuilder();
        JSONArray crew = CrewStore.crewJsonForMentions(this, project);
        for (int i = 0; i < crew.length(); i++) {
            JSONObject m = crew.optJSONObject(i);
            if (m == null) continue;
            if (hint.length() > 0) hint.append(", ");
            hint.append("@").append(m.optString("name"));
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Add comment" : "Edit comment")
                .setMessage(hint.length() == 0 ? null
                        : "Mention crew with " + hint)
                .setView(form)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null)
                .create();
        dialogShowing = true;
        dialog.setOnDismissListener(d -> dialogShowing = false);
        dialog.setOnShowListener(d -> dialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String body = input.getText().toString().trim();
            if (body.isEmpty()) {
                error.setText("Write a comment first, or tap Cancel.");
                return;
            }
            if (saveComment(existing, forCaptureId, body)) {
                dialog.dismiss();
            } else {
                error.setText("Could not save — see the message "
                        + "above and try again.");
            }
        }));
        dialog.show();
    }

    private boolean saveComment(JSONObject existing, String forCaptureId,
                                String body) {
        if (!CrewStore.canWrite(this)) {
            Toast.makeText(this,
                    "Client viewer is read-only — comments are disabled.",
                    Toast.LENGTH_LONG).show();
            return false;
        }
        JSONObject project = ProjectStore.load(this, projectId);
        if (project == null) {
            Toast.makeText(this, "That project is no longer on this phone.",
                    Toast.LENGTH_LONG).show();
            return false;
        }
        if (forCaptureId != null && !forCaptureId.isEmpty()
                && captureById(project, forCaptureId) == null) {
            Toast.makeText(this,
                    "That capture is no longer in this project.",
                    Toast.LENGTH_LONG).show();
            return false;
        }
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
                boolean found = false;
                for (int i = 0; i < comments.length(); i++) {
                    JSONObject c = comments.optJSONObject(i);
                    if (c != null && existing.optString("id")
                            .equals(c.optString("id"))) {
                        boolean mine = CrewStore.currentId(this)
                                .equals(c.optString("author_id"));
                        if (!mine && !CrewStore.isAdmin(this)) {
                            Toast.makeText(this,
                                    "Only the author or an admin can "
                                            + "edit this comment.",
                                    Toast.LENGTH_LONG).show();
                            return false;
                        }
                        c.put("body", body);
                        c.put("edited_at", System.currentTimeMillis() / 1000);
                        c.put("edited_by", CrewStore.currentId(this));
                        c.put("edited_by_name",
                                CrewStore.currentName(this));
                        c.put("mentions", mentions);
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    Toast.makeText(this,
                            "That comment has already been deleted.",
                            Toast.LENGTH_LONG).show();
                    show();
                    return false;
                }
            }
            ProjectStore.save(this, project);
            Toast.makeText(this, "Comment saved.", Toast.LENGTH_LONG).show();
            show();
            return true;
        } catch (Exception e) {
            Toast.makeText(this, "Could not save comment: "
                    + e.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private void deleteComment(JSONObject comment) {
        new AlertDialog.Builder(this)
                .setTitle("Delete this comment?")
                .setMessage("“" + preview(comment.optString("body"))
                        + "”\n\nThis cannot be undone.")
                .setPositiveButton("Delete", (d, w) -> {
                    JSONObject project =
                            ProjectStore.load(this, projectId);
                    if (project == null) {
                        Toast.makeText(this, "That project is no longer on this phone.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    JSONArray comments = project.optJSONArray("comments");
                    boolean removed = false;
                    if (comments != null) {
                        for (int i = comments.length() - 1; i >= 0; i--) {
                            JSONObject c = comments.optJSONObject(i);
                            if (c != null && comment.optString("id")
                                    .equals(c.optString("id"))) {
                                boolean mine = CrewStore.currentId(this)
                                        .equals(c.optString("author_id"));
                                if (!mine && !CrewStore.isAdmin(this)) {
                                    Toast.makeText(this,
                                            "Only the author or an "
                                                    + "admin can delete "
                                                    + "this comment.",
                                            Toast.LENGTH_LONG).show();
                                    return;
                                }
                                comments.remove(i);
                                removed = true;
                            }
                        }
                    }
                    if (!removed) {
                        Toast.makeText(this,
                                "That comment has already been deleted.",
                                Toast.LENGTH_LONG).show();
                        show();
                        return;
                    }
                    try {
                        ProjectStore.save(this, project);
                    } catch (Exception e) {
                        Toast.makeText(this,
                                "Could not delete comment: "
                                        + e.getMessage(),
                                Toast.LENGTH_LONG).show();
                        show();
                        return;
                    }
                    Toast.makeText(this, "Comment deleted.",
                            Toast.LENGTH_LONG).show();
                    show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String preview(String body) {
        String oneLine = body.replace('\n', ' ');
        return oneLine.codePointCount(0, oneLine.length()) > 80
                ? CrewStore.truncate(oneLine, 80) + "…" : oneLine;
    }
}
