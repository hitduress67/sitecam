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
    /** Activity filter: all, capture, comment, share (share+
     *  upload+sync), other (forms/invoices/checklists/…). */
    private String activityFilter = "all";
    /** Crew list cached per show() — resolving mentions used to
     *  reload it once per comment. */
    private JSONArray crewCache;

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
        if (seconds <= 0) return "time unknown";
        long now = System.currentTimeMillis() / 1000;
        String absolute = new SimpleDateFormat("d MMM yyyy HH:mm",
                Locale.getDefault()).format(new Date(seconds * 1000));
        long diff = now - seconds;
        if (diff < -300) return absolute + " (in the future — "
                + "check the phone clock)";
        if (diff < 60) return "just now · " + absolute;
        if (diff < 3600) {
            long minutes = diff / 60;
            return minutes + " min ago · " + absolute;
        }
        if (diff < 86400) {
            long hours = diff / 3600;
            return hours + (hours == 1 ? " hour" : " hours")
                    + " ago · " + absolute;
        }
        return absolute;
    }

    private String timeOnly(long seconds) {
        if (seconds <= 0) return "--:--";
        return new SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(new Date(seconds * 1000));
    }

    private String dayLabel(long seconds) {
        if (seconds <= 0) return "Date unknown";
        java.util.Calendar day = java.util.Calendar.getInstance();
        day.setTimeInMillis(seconds * 1000);
        java.util.Calendar today = java.util.Calendar.getInstance();
        java.util.Calendar yesterday =
                java.util.Calendar.getInstance();
        yesterday.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (sameDay(day, today)) return "Today";
        if (sameDay(day, yesterday)) return "Yesterday";
        return new SimpleDateFormat("EEEE d MMMM yyyy",
                Locale.getDefault()).format(new Date(seconds * 1000));
    }

    private static boolean sameDay(java.util.Calendar a,
                                   java.util.Calendar b) {
        return a.get(java.util.Calendar.YEAR)
                        == b.get(java.util.Calendar.YEAR)
                && a.get(java.util.Calendar.DAY_OF_YEAR)
                        == b.get(java.util.Calendar.DAY_OF_YEAR);
    }

    /** Plain-English label for an activity kind. */
    private static String kindLabel(String kind) {
        switch (kind == null ? "" : kind) {
            case "capture": return "Capture";
            case "comment": return "Comment";
            case "form": return "Form";
            case "invoice": return "Invoice";
            case "upload": return "Upload";
            case "sync": return "Sync";
            case "share": return "Share";
            case "checklist": return "Checklist";
            case "backup": return "Backup";
            default: return "Project";
        }
    }

    private boolean activityMatches(JSONObject event) {
        String kind = event.optString("kind");
        switch (activityFilter) {
            case "capture": return "capture".equals(kind);
            case "comment": return "comment".equals(kind);
            case "share": return "share".equals(kind)
                    || "upload".equals(kind) || "sync".equals(kind);
            case "other": return !"capture".equals(kind)
                    && !"comment".equals(kind)
                    && !"share".equals(kind)
                    && !"upload".equals(kind)
                    && !"sync".equals(kind);
            default: return true;
        }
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
        crewCache = CrewStore.crewJsonForMentions(this, project);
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
                java.util.Set<String> knownIds =
                        new java.util.HashSet<>();
                if (captures != null) {
                    for (int i = captures.length() - 1; i >= 0; i--) {
                        JSONObject capture = captures.optJSONObject(i);
                        if (capture == null) continue;
                        knownIds.add(capture.optString("id"));
                        List<JSONObject> thread = byCapture.get(
                                capture.optString("id"));
                        if (thread == null || thread.isEmpty()) {
                            continue;
                        }
                        root.addView(Ui.text(this,
                                capture.optString("file_name"),
                                15, Ui.ACCENT));
                        for (JSONObject comment : thread) {
                            addCommentView(project, comment);
                        }
                    }
                }
                // Comments whose capture was removed (e.g. deleted
                // on another phone, then synced) used to be
                // invisible and impossible to delete. Show them.
                List<JSONObject> orphans = new ArrayList<>();
                for (java.util.Map.Entry<String,
                        List<JSONObject>> entry : byCapture.entrySet()) {
                    if (!knownIds.contains(entry.getKey())) {
                        orphans.addAll(entry.getValue());
                    }
                }
                if (!orphans.isEmpty()) {
                    orphans.sort((a, b) -> Long.compare(
                            a.optLong("created_at"),
                            b.optLong("created_at")));
                    root.addView(Ui.text(this,
                            "On removed captures", 15, Ui.ACCENT));
                    root.addView(Ui.text(this,
                            "These captures are no longer in the "
                                    + "project. The comments are "
                                    + "kept here so nothing is lost; "
                                    + "delete them if they are no "
                                    + "longer needed.",
                            14, Ui.MUTED));
                    for (JSONObject comment : orphans) {
                        addCommentView(project, comment);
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
                android.widget.HorizontalScrollView chipScroll =
                        new android.widget.HorizontalScrollView(this);
                LinearLayout chips = new LinearLayout(this);
                chips.setOrientation(LinearLayout.HORIZONTAL);
                String[][] filters = {
                        {"all", "Everything"},
                        {"capture", "Captures"},
                        {"comment", "Comments"},
                        {"share", "Uploads, sync & sharing"},
                        {"other", "Forms & other"}};
                for (String[] filter : filters) {
                    chips.addView(Ui.chip(this, filter[1],
                            filter[0].equals(activityFilter), v -> {
                                activityFilter = filter[0];
                                show();
                            }));
                }
                chipScroll.addView(chips);
                root.addView(chipScroll);
                List<JSONObject> events = new ArrayList<>();
                for (int i = 0; i < activity.length(); i++) {
                    JSONObject e = activity.optJSONObject(i);
                    if (e != null && activityMatches(e)) {
                        events.add(e);
                    }
                }
                // Newest first; seq (then array order, via the
                // stable sort on reversed input) keeps same-second
                // events in the order they actually happened.
                java.util.Collections.reverse(events);
                events.sort((a, b) -> {
                    int byTime = Long.compare(
                            b.optLong("created_at"),
                            a.optLong("created_at"));
                    return byTime != 0 ? byTime : Long.compare(
                            b.optLong("seq"), a.optLong("seq"));
                });
                if (events.isEmpty()) {
                    root.addView(Ui.text(this,
                            "Nothing in this filter yet — tap "
                                    + "\u201cEverything\u201d to see "
                                    + "the full history.",
                            15, Ui.MUTED));
                }
                String currentDay = null;
                for (JSONObject event : events) {
                    String day = dayLabel(
                            event.optLong("created_at"));
                    if (!day.equals(currentDay)) {
                        currentDay = day;
                        root.addView(Ui.text(this, day, 15,
                                Ui.ACCENT));
                    }
                    String actor = event.optString("actor_name")
                            .trim();
                    String detail = event.optString("detail")
                            .trim();
                    if (detail.isEmpty()) {
                        detail = ActivityLog.fallbackDetail(
                                event.optString("kind"));
                    }
                    root.addView(Ui.text(this,
                            timeOnly(event.optLong("created_at"))
                                    + " · "
                                    + kindLabel(
                                            event.optString("kind"))
                                    + " · "
                                    + (actor.isEmpty() ? "Someone"
                                            : actor)
                                    + " — " + detail,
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
        String author = comment.optString("author_name").trim();
        if (author.isEmpty()) author = "Unknown";
        StringBuilder line = new StringBuilder();
        line.append(Native.initials(author))
                .append(" · ").append(author)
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
            JSONArray crew = crewCache != null ? crewCache
                    : CrewStore.crewJsonForMentions(this, project);
            int unknown = 0;
            boolean mentionsMe = false;
            for (int i = 0; i < mentions.length(); i++) {
                String mentionId = mentions.optString(i);
                if (mentionId.equals(CrewStore.currentId(this))) {
                    mentionsMe = true;
                }
                JSONObject member = CrewStore.find(crew, mentionId);
                if (member != null
                        && !member.optString("name").isEmpty()) {
                    names.add(member.optString("name"));
                } else {
                    unknown++;
                }
            }
            if (!names.isEmpty() || unknown > 0) {
                line.append("\nMentions: ")
                        .append(String.join(", ", names));
                if (unknown > 0) {
                    if (!names.isEmpty()) line.append(", ");
                    line.append(unknown).append(" removed crew "
                            + "member").append(unknown == 1 ? "" : "s");
                }
                if (mentionsMe) line.append(" (including you)");
            }
        }
        root.addView(Ui.text(this, line.toString(), 13, Ui.ACCENT));
        String body = comment.optString("body");
        root.addView(Ui.text(this, body.trim().isEmpty()
                ? "(empty comment)" : body, 16, Ui.TEXT));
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
            if (CrewStore.currentId(this)
                    .equals(m.optString("id"))) {
                continue; // mentioning yourself notifies nobody
            }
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
            if (body.length() > 4000) {
                error.setText("Comment is too long (4,000 "
                        + "characters max) — shorten it and save "
                        + "again.");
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
        // Load-modify-save under the store lock, so a comment
        // cannot overwrite a concurrent edit (or be overwritten
        // by one) from a stale project copy.
        synchronized (ProjectStore.LOCK) {
            return saveCommentLocked(existing, forCaptureId, body);
        }
    }

    private boolean saveCommentLocked(JSONObject existing,
                                      String forCaptureId,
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
                        ActivityLog.append(this, project, "comment",
                                "Edited a comment: " + preview(body),
                                c.optString("capture_id"));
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
                .setMessage("\u201c" + preview(comment.optString("body"))
                        + "\u201d\n\nThis cannot be undone.")
                .setPositiveButton("Delete", (d, w) -> {
                    synchronized (ProjectStore.LOCK) {
                        deleteCommentLocked(comment);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void deleteCommentLocked(JSONObject comment) {
        JSONObject project = ProjectStore.load(this, projectId);
        if (project == null) {
            Toast.makeText(this,
                    "That project is no longer on this phone.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        JSONArray comments = project.optJSONArray("comments");
        boolean removed = false;
        String removedCaptureId = "";
        if (comments != null) {
            for (int i = comments.length() - 1; i >= 0; i--) {
                JSONObject c = comments.optJSONObject(i);
                if (c != null && comment.optString("id")
                        .equals(c.optString("id"))) {
                    boolean mine = CrewStore.currentId(this)
                            .equals(c.optString("author_id"));
                    if (!mine && !CrewStore.isAdmin(this)) {
                        Toast.makeText(this,
                                "Only the author or an admin can "
                                        + "delete this comment.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    removedCaptureId = c.optString("capture_id");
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
        ActivityLog.append(this, project, "comment",
                "Deleted a comment: "
                        + preview(comment.optString("body")),
                removedCaptureId);
        try {
            ProjectStore.save(this, project);
        } catch (Exception e) {
            Toast.makeText(this, "Could not delete comment: "
                    + e.getMessage(), Toast.LENGTH_LONG).show();
            show();
            return;
        }
        Toast.makeText(this, "Comment deleted.",
                Toast.LENGTH_LONG).show();
        show();
    }

    private String preview(String body) {
        String oneLine = body.replace('\n', ' ');
        return oneLine.codePointCount(0, oneLine.length()) > 80
                ? CrewStore.truncate(oneLine, 80) + "…" : oneLine;
    }
}
