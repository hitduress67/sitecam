package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Capture actions shared by the grid and viewer: comments, share
 * link, edit, markup and delete — gated by crew role (0.5.0):
 * viewers get comments (read-only) and share links, crew can edit
 * and mark up, only admins can delete.
 */
final class CaptureActions {
    private CaptureActions() {}

    /** Request code shared with MainActivity's REQ_VIEWER (3): the
     *  caller just refreshes on return. PhotoViewerActivity also
     *  treats 3 as "reload" for comments opened from there. */
    static final int REQ_REFRESH = 3;
    private static final java.util.concurrent.atomic.AtomicBoolean SHARING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    static void longPressMenu(Activity activity, String projectId,
                              JSONObject capture, Runnable onChanged) {
        if (activity == null || capture == null
                || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        boolean isVideo = "video".equals(capture.optString("kind"))
                || capture.optString("file_name")
                        .toLowerCase(java.util.Locale.US).endsWith(".mp4");
        // Labels and action ids move together; dispatch is by id,
        // never by matching label text (the old else-branch sent
        // every unrecognised label to Delete).
        List<String> items = new ArrayList<>();
        List<String> actions = new ArrayList<>();
        items.add("Comments"); actions.add("comments");
        items.add("Share link (uploads to my server)");
        actions.add("share");
        boolean canWrite = CrewStore.canWrite(activity);
        // Favourite is shared project metadata, not a personal
        // bookmark: viewers (read-only) do not get to change it.
        if (canWrite) {
            items.add(capture.optBoolean("favourite")
                    ? "Remove favourite" : "Mark as favourite");
            actions.add("favourite");
            items.add("Use as project cover photo");
            actions.add("cover");
        }
        if (!capture.isNull("latitude") && !capture.isNull("longitude")) {
            items.add("Open location in Maps");
            actions.add("maps");
        }
        if (canWrite) {
            items.add("Edit note and tags"); actions.add("edit");
            if (!isVideo) {
                items.add("Draw on photo / measure");
                actions.add("markup");
                items.add("Check photo quality");
                actions.add("check");
            }
            items.add("Select several captures\u2026");
            actions.add("bulk");
        }
        if (CrewStore.isAdmin(activity)) {
            items.add("Delete capture"); actions.add("delete");
        }
        String title = capture.optString("file_name");
        new AlertDialog.Builder(activity)
                .setTitle(title.isEmpty() ? "Capture" : title)
                .setItems(items.toArray(new String[0]), (dialog, which) -> {
                    switch (actions.get(which)) {
                        case "comments":
                            openComments(activity, projectId, capture);
                            break;
                        case "share":
                            shareLink(activity, projectId, capture);
                            break;
                        case "favourite":
                            toggleFavourite(activity, projectId, capture,
                                    onChanged);
                            break;
                        case "cover":
                            setCover(activity, projectId, capture,
                                    onChanged);
                            break;
                        case "maps":
                            openInMaps(activity, capture);
                            break;
                        case "edit":
                            editDialog(activity, projectId, capture,
                                    onChanged);
                            break;
                        case "check":
                            photoCheck(activity, projectId, capture,
                                    onChanged);
                            break;
                        case "markup": {
                            Intent intent = new Intent(activity,
                                    MarkupActivity.class);
                            intent.putExtra(
                                    MarkupActivity.EXTRA_PROJECT_ID,
                                    projectId);
                            intent.putExtra(
                                    MarkupActivity.EXTRA_CAPTURE_ID,
                                    capture.optString("id"));
                            activity.startActivityForResult(intent,
                                    REQ_REFRESH);
                            break;
                        }
                        case "bulk":
                            bulkDialog(activity, projectId,
                                    capture.optString("id"), onChanged);
                            break;
                        case "delete":
                            confirmDelete(activity, projectId, capture,
                                    onChanged);
                            break;
                        default:
                            break;
                    }
                })
                .show();
    }

    static void openComments(Activity activity, String projectId,
                             JSONObject capture) {
        if (activity == null || capture == null) return;
        Intent intent = new Intent(activity, FeedActivity.class);
        intent.putExtra(FeedActivity.EXTRA_PROJECT_ID, projectId);
        intent.putExtra(FeedActivity.EXTRA_CAPTURE_ID,
                capture.optString("id"));
        activity.startActivityForResult(intent, REQ_REFRESH);
    }

    /** Upload (if needed) and share the capture's server URL. */
    static void shareLink(Activity activity, String projectId,
                          JSONObject capture) {
        if (activity == null || capture == null) return;
        if (!SHARING.compareAndSet(false, true)) {
            Toast.makeText(activity, "Already preparing a share link…",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(activity, "Uploading to your server…",
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                String link = ShareManager.captureLink(
                        activity, projectId, capture);
                activity.runOnUiThread(() -> {
                    SHARING.set(false);
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    if (link == null || link.trim().isEmpty()) {
                        Toast.makeText(activity,
                                "Could not create a share link.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    new AlertDialog.Builder(activity)
                            .setTitle("Share link")
                            .setMessage(link + "\n\n" + ShareManager.HONESTY)
                            .setPositiveButton("Share link", (d, w) -> {
                                try {
                                    AppLock.beginExternalActivity();
                                    activity.startActivity(
                                            ShareManager.shareIntent(
                                                    capture.optString("file_name")
                                                            + " — SiteCam",
                                                    link));
                                } catch (Exception e) {
                                    Toast.makeText(activity,
                                            "No app found to share with. "
                                                    + "Copy the link above "
                                                    + "instead.",
                                            Toast.LENGTH_LONG).show();
                                }
                            })
                            .setNegativeButton("Close", null)
                            .show();
                });
            } catch (Exception e) {
                String message = e.getMessage() == null
                        ? "Could not create a share link." : e.getMessage();
                activity.runOnUiThread(() -> {
                    SHARING.set(false);
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        Toast.makeText(activity, message,
                                Toast.LENGTH_LONG).show();
                    }
                });
            }
        }).start();
    }

    static void editDialog(Activity activity, String projectId,
                           JSONObject capture, Runnable onChanged) {
        if (activity == null || capture == null) return;
        if (!CrewStore.canWrite(activity)) {
            Toast.makeText(activity, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText note = new EditText(activity);
        note.setHint("Note (e.g. Before: old boiler still in)");
        note.setText(capture.optString("note"));
        EditText tags = new EditText(activity);
        tags.setHint("Tags, comma separated (e.g. before, boiler)");
        tags.setText(ProjectStore.tagsCsv(capture));
        form.addView(note);
        form.addView(tags);
        // On-device tag suggestions (GPS cluster, same-day tags,
        // trade words, quality flags) with reasons. Tapping the
        // button only fills the field — Save still decides.
        JSONObject project = ProjectStore.load(activity, projectId);
        JSONArray suggestions = new JSONArray();
        if (project != null) {
            try {
                suggestions = new JSONArray(Native.suggestTagsJson(
                        project.toString(), capture.optString("id")));
            } catch (Exception ignored) {
            }
        }
        if (suggestions.length() > 0) {
            StringBuilder label = new StringBuilder("Suggested tags: ");
            List<String> suggestedTags = new ArrayList<>();
            for (int i = 0; i < suggestions.length(); i++) {
                JSONObject suggestion = suggestions.optJSONObject(i);
                if (suggestion == null) continue;
                if (!suggestedTags.isEmpty()) label.append(", ");
                label.append(suggestion.optString("tag"))
                        .append(" (")
                        .append(suggestion.optString("reason"))
                        .append(")");
                suggestedTags.add(suggestion.optString("tag"));
            }
            android.widget.TextView suggestionText =
                    new android.widget.TextView(activity);
            suggestionText.setText(label.toString());
            suggestionText.setPadding(0, 16, 0, 8);
            form.addView(suggestionText);
            android.widget.Button addSuggested =
                    new android.widget.Button(activity);
            addSuggested.setText("Add suggested tags");
            addSuggested.setAllCaps(false);
            addSuggested.setMinHeight(48);
            addSuggested.setOnClickListener(v -> {
                String current = tags.getText().toString().trim();
                java.util.Set<String> present = new java.util.HashSet<>();
                for (String t : current.split(",")) {
                    present.add(t.trim().toLowerCase(
                            java.util.Locale.US));
                }
                StringBuilder merged = new StringBuilder(current);
                for (String tag : suggestedTags) {
                    if (present.add(tag.toLowerCase(
                            java.util.Locale.US))) {
                        if (merged.length() > 0) merged.append(", ");
                        merged.append(tag);
                    }
                }
                tags.setText(merged.toString());
            });
            form.addView(addSuggested);
        }
        new AlertDialog.Builder(activity)
                .setTitle("Edit capture")
                .setView(form)
                .setPositiveButton("Save", (dialog, which) -> {
                    String newNote = note.getText().toString().trim();
                    String newTags = tags.getText().toString().trim();
                    if (newNote.length() > 2000) {
                        Toast.makeText(activity,
                                "Note is too long (2,000 characters "
                                        + "max) — shorten it and save "
                                        + "again.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    boolean changed = !newNote.equals(
                                    capture.optString("note").trim())
                            || !newTags.equals(
                                    ProjectStore.tagsCsv(capture));
                    boolean ok = ProjectStore.updateNoteTags(activity,
                            projectId, capture.optString("id"),
                            newNote, newTags);
                    if (ok && changed) {
                        ActivityLog.log(activity, projectId, "capture",
                                "Edited note/tags on "
                                        + capture.optString("file_name"),
                                capture.optString("id"));
                    }
                    Toast.makeText(activity,
                            ok ? "Capture updated."
                                    : "Could not update capture.",
                            Toast.LENGTH_LONG).show();
                    if (ok && onChanged != null) onChanged.run();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * On-device photo check: sharpness/exposure verdict plus the
     * closest similar capture in the project, if any. Analysis
     * runs off the UI thread and is stored on the capture.
     */
    static void photoCheck(Activity activity, String projectId,
                           JSONObject capture, Runnable onChanged) {
        if (activity == null || capture == null) return;
        if (!CrewStore.canWrite(activity)) {
            Toast.makeText(activity, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(activity, "Analysing on this phone…",
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
          try {
            JSONObject analysis = ImageAnalysis.analyseAndStore(
                    activity, projectId, capture);
            String similarTo = null;
            if (analysis != null) {
                JSONObject project = ProjectStore.load(
                        activity, projectId);
                similarTo = ImageAnalysis.nearestMatch(project,
                        analysis.optString("phash"),
                        capture.optString("id"));
            }
            String message = ImageAnalysis.describe(analysis)
                    + (similarTo == null ? ""
                            : "\n\n≈ Looks like earlier capture "
                                    + similarTo
                                    + " (near-duplicate check).");
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                new AlertDialog.Builder(activity)
                        .setTitle("Photo check — "
                                + capture.optString("file_name"))
                        .setMessage(message)
                        .setPositiveButton("Done", null)
                        .show();
                if (analysis != null && onChanged != null) {
                    onChanged.run();
                }
            });
          } catch (Exception e) {
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing()
                        && !activity.isDestroyed()) {
                    Toast.makeText(activity,
                            "Photo check failed on this capture.",
                            Toast.LENGTH_LONG).show();
                }
            });
          }
        }).start();
    }

    static void confirmDelete(Activity activity, String projectId,
                              JSONObject capture, Runnable onChanged) {
        if (activity == null || capture == null) return;
        if (!CrewStore.isAdmin(activity)) {
            Toast.makeText(activity,
                    "Only an admin profile can delete captures.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle("Delete this capture?")
                .setMessage(capture.optString("file_name")
                        + "\n\nThe photo, its stamped/markup/scan copies, "
                        + "voice note, comments and metadata "
                        + "will be removed from this project. "
                        + "This cannot be undone.")
                .setPositiveButton("Delete", (dialog, which) -> {
                    boolean ok = ProjectStore.deleteCapture(activity, projectId,
                            capture.optString("id"));
                    if (ok) {
                        ActivityLog.log(activity, projectId, "capture",
                                "Deleted capture "
                                        + capture.optString("file_name"), "");
                    }
                    Toast.makeText(activity,
                            ok ? "Capture deleted." : "Could not delete capture.",
                            Toast.LENGTH_LONG).show();
                    if (ok && onChanged != null) onChanged.run();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
    /** Star/unstar a capture (0.6.0); stored in project.json + sidecar. */
    static void toggleFavourite(Activity activity, String projectId,
                                JSONObject capture, Runnable onChanged) {
        if (activity == null || capture == null) return;
        if (!CrewStore.canWrite(activity)) {
            Toast.makeText(activity, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        boolean now = !capture.optBoolean("favourite");
        try {
            JSONObject patch = new JSONObject();
            patch.put("favourite", now);
            JSONObject updated = ProjectStore.updateCapture(
                    activity, projectId, capture.optString("id"), patch);
            if (updated != null) {
                ActivityLog.log(activity, projectId, "capture",
                        (now ? "Marked favourite: "
                                : "Removed favourite: ")
                                + capture.optString("file_name"),
                        capture.optString("id"));
            }
            Toast.makeText(activity, updated == null
                    ? "Could not update the capture."
                    : now ? "Marked as favourite."
                            : "Favourite removed.",
                    Toast.LENGTH_SHORT).show();
            if (updated != null && onChanged != null) onChanged.run();
        } catch (Exception e) {
            Toast.makeText(activity, "Could not update the capture.",
                    Toast.LENGTH_LONG).show();
        }
    }

    /** Make this capture the project's cover photo (0.6.0). */
    static void setCover(Activity activity, String projectId,
                         JSONObject capture, Runnable onChanged) {
        if (activity == null || capture == null) return;
        if (!CrewStore.canWrite(activity)) {
            Toast.makeText(activity, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String captureId = capture.optString("id");
        boolean ok = false;
        boolean already = false;
        // Load-modify-save under the store lock: without it this
        // could overwrite a concurrent edit with a stale copy.
        synchronized (ProjectStore.LOCK) {
            JSONObject project = projectId == null ? null
                    : ProjectStore.load(activity, projectId);
            if (project != null
                    && ProjectStore.findCapture(project, captureId)
                            != null) {
                already = captureId.equals(
                        project.optString("cover_capture_id"));
                if (!already) {
                    try {
                        project.put("cover_capture_id", captureId);
                        ActivityLog.append(activity, project,
                                "capture",
                                "Set project cover photo to "
                                        + capture.optString("file_name"),
                                captureId);
                        ProjectStore.save(activity, project);
                        ok = true;
                    } catch (Exception ignored) {
                        ok = false;
                    }
                } else {
                    ok = true;
                }
            }
        }
        Toast.makeText(activity, !ok
                ? "Could not set the cover photo."
                : already ? "This is already the cover photo."
                        : "Cover photo set.",
                Toast.LENGTH_SHORT).show();
        if (ok && !already && onChanged != null) onChanged.run();
    }

    static void openInMaps(Activity activity, JSONObject capture) {
        if (activity == null || capture == null) return;
        if (capture.isNull("latitude") || capture.isNull("longitude")) {
            Toast.makeText(activity, "No GPS location on this capture.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        double lat = capture.optDouble("latitude");
        double lon = capture.optDouble("longitude");
        if (lat < -90 || lat > 90 || lon < -180 || lon > 180) {
            Toast.makeText(activity, "GPS location on this capture "
                    + "looks invalid.", Toast.LENGTH_LONG).show();
            return;
        }
        String uri = String.format(java.util.Locale.US,
                "geo:%f,%f?q=%f,%f(%s)", lat, lon, lat, lon,
                android.net.Uri.encode(capture.optString("file_name")));
        try {
            AppLock.beginExternalActivity();
            activity.startActivity(new Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse(uri)));
        } catch (Exception e) {
            Toast.makeText(activity, "No maps app found on this device.",
                    Toast.LENGTH_LONG).show();
        }
    }

    // ---------- bulk actions (wave 2) ----------

    /**
     * Multi-select over the project's captures (newest first, the
     * long-pressed capture pre-ticked), then one bulk action: add
     * a tag, mark/remove favourite, add to a walkthrough, or
     * (admins) delete. Each capture goes through the same
     * ProjectStore calls as the single-capture actions, off the UI
     * thread, with an honest done/failed count at the end.
     */
    static void bulkDialog(Activity activity, String projectId,
                           String preselectId, Runnable onChanged) {
        if (activity == null) return;
        if (!CrewStore.canWrite(activity)) {
            Toast.makeText(activity, "Client viewer is read-only.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        JSONObject project = projectId == null ? null
                : ProjectStore.load(activity, projectId);
        JSONArray all = project == null ? null
                : project.optJSONArray("captures");
        List<JSONObject> captures = new ArrayList<>();
        if (all != null) {
            for (int i = all.length() - 1; i >= 0; i--) {
                JSONObject c = all.optJSONObject(i);
                if (c != null && !c.optString("id").isEmpty()) {
                    captures.add(c);
                }
            }
        }
        if (captures.isEmpty()) {
            Toast.makeText(activity, "No captures in this project yet.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String[] labels = new String[captures.size()];
        boolean[] checked = new boolean[captures.size()];
        for (int i = 0; i < captures.size(); i++) {
            JSONObject c = captures.get(i);
            String note = c.optString("note").trim();
            labels[i] = c.optString("file_name")
                    + (c.optBoolean("favourite") ? " (favourite)" : "")
                    + (note.isEmpty() ? "" : " — " + note);
            checked[i] = c.optString("id").equals(preselectId);
        }
        new AlertDialog.Builder(activity)
                .setTitle("Select captures")
                .setMultiChoiceItems(labels, checked,
                        (dialog, which, isChecked) ->
                                checked[which] = isChecked)
                .setPositiveButton("Choose action…", (dialog, which) -> {
                    List<JSONObject> selected = new ArrayList<>();
                    for (int i = 0; i < captures.size(); i++) {
                        if (checked[i]) selected.add(captures.get(i));
                    }
                    if (selected.isEmpty()) {
                        Toast.makeText(activity,
                                "Nothing selected — tick at least "
                                        + "one capture.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    bulkActionMenu(activity, projectId, selected,
                            onChanged);
                })
                .setNeutralButton("Select all", (dialog, which) -> {
                    java.util.Arrays.fill(checked, true);
                    // Reopen so the ticks are visible before acting.
                    bulkDialogChecked(activity, projectId, captures,
                            checked, onChanged);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void bulkDialogChecked(Activity activity,
            String projectId, List<JSONObject> captures,
            boolean[] checked, Runnable onChanged) {
        String[] labels = new String[captures.size()];
        for (int i = 0; i < captures.size(); i++) {
            JSONObject c = captures.get(i);
            String note = c.optString("note").trim();
            labels[i] = c.optString("file_name")
                    + (c.optBoolean("favourite") ? " (favourite)" : "")
                    + (note.isEmpty() ? "" : " — " + note);
        }
        new AlertDialog.Builder(activity)
                .setTitle("Select captures")
                .setMultiChoiceItems(labels, checked,
                        (dialog, which, isChecked) ->
                                checked[which] = isChecked)
                .setPositiveButton("Choose action…", (dialog, which) -> {
                    List<JSONObject> selected = new ArrayList<>();
                    for (int i = 0; i < captures.size(); i++) {
                        if (checked[i]) selected.add(captures.get(i));
                    }
                    if (selected.isEmpty()) {
                        Toast.makeText(activity,
                                "Nothing selected — tick at least "
                                        + "one capture.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    bulkActionMenu(activity, projectId, selected,
                            onChanged);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void bulkActionMenu(Activity activity,
            String projectId, List<JSONObject> selected,
            Runnable onChanged) {
        List<String> items = new ArrayList<>();
        List<String> actions = new ArrayList<>();
        items.add("Add a tag to all"); actions.add("tag");
        items.add("Mark all as favourite"); actions.add("fav");
        items.add("Remove favourite from all"); actions.add("unfav");
        items.add("Add all to a walkthrough…");
        actions.add("walkthrough");
        if (CrewStore.isAdmin(activity)) {
            items.add("Delete all selected"); actions.add("delete");
        }
        new AlertDialog.Builder(activity)
                .setTitle(selected.size() + " capture"
                        + (selected.size() == 1 ? "" : "s")
                        + " selected")
                .setItems(items.toArray(new String[0]),
                        (dialog, which) -> {
                    switch (actions.get(which)) {
                        case "tag":
                            bulkTagDialog(activity, projectId,
                                    selected, onChanged);
                            break;
                        case "fav":
                            bulkFavourite(activity, projectId,
                                    selected, true, onChanged);
                            break;
                        case "unfav":
                            bulkFavourite(activity, projectId,
                                    selected, false, onChanged);
                            break;
                        case "walkthrough":
                            bulkWalkthroughDialog(activity, projectId,
                                    selected, onChanged);
                            break;
                        case "delete":
                            bulkDeleteConfirm(activity, projectId,
                                    selected, onChanged);
                            break;
                        default:
                            break;
                    }
                })
                .show();
    }

    private static void bulkTagDialog(Activity activity,
            String projectId, List<JSONObject> selected,
            Runnable onChanged) {
        EditText input = new EditText(activity);
        input.setHint("Tag to add (e.g. before)");
        input.setContentDescription("Tag to add to selected captures");
        new AlertDialog.Builder(activity)
                .setTitle("Add a tag to " + selected.size()
                        + " capture"
                        + (selected.size() == 1 ? "" : "s"))
                .setMessage("Existing tags and notes are kept. "
                        + "Captures that already have this tag "
                        + "are left as they are.")
                .setView(input)
                .setPositiveButton("Add tag", (dialog, which) -> {
                    String tag = input.getText().toString().trim()
                            .replace(",", " ").trim();
                    if (tag.isEmpty()) {
                        Toast.makeText(activity,
                                "Type a tag first.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    runBulk(activity, projectId, selected, onChanged,
                            capture -> {
                        // Re-read: the dialog copy may be stale.
                        JSONObject fresh = ProjectStore.findCapture(
                                ProjectStore.load(activity, projectId),
                                capture.optString("id"));
                        if (fresh == null) return false;
                        java.util.Set<String> present =
                                new java.util.HashSet<>();
                        JSONArray tags = fresh.optJSONArray("tags");
                        if (tags != null) {
                            for (int i = 0; i < tags.length(); i++) {
                                present.add(tags.optString(i)
                                        .toLowerCase(
                                                java.util.Locale.US));
                            }
                        }
                        if (present.contains(tag.toLowerCase(
                                java.util.Locale.US))) {
                            return true; // already tagged: done
                        }
                        String csv = ProjectStore.tagsCsv(fresh);
                        return ProjectStore.updateNoteTags(activity,
                                projectId, capture.optString("id"),
                                fresh.optString("note"),
                                csv.isEmpty() ? tag : csv + ", " + tag);
                    }, "Added tag \u201c" + tag + "\u201d");
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void bulkFavourite(Activity activity,
            String projectId, List<JSONObject> selected,
            boolean favourite, Runnable onChanged) {
        runBulk(activity, projectId, selected, onChanged, capture -> {
            JSONObject patch = new JSONObject();
            patch.put("favourite", favourite);
            return ProjectStore.updateCapture(activity, projectId,
                    capture.optString("id"), patch) != null;
        }, favourite ? "Marked favourite" : "Removed favourite");
    }

    private static void bulkDeleteConfirm(Activity activity,
            String projectId, List<JSONObject> selected,
            Runnable onChanged) {
        if (!CrewStore.isAdmin(activity)) {
            Toast.makeText(activity,
                    "Only an admin profile can delete captures.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < Math.min(5, selected.size()); i++) {
            if (i > 0) names.append("\n");
            names.append(selected.get(i).optString("file_name"));
        }
        if (selected.size() > 5) {
            names.append("\n…and ").append(selected.size() - 5)
                    .append(" more");
        }
        new AlertDialog.Builder(activity)
                .setTitle("Delete " + selected.size() + " capture"
                        + (selected.size() == 1 ? "" : "s") + "?")
                .setMessage(names + "\n\nThe photos, their copies, "
                        + "voice notes, comments and metadata will "
                        + "be removed from this project. "
                        + "This cannot be undone.")
                .setPositiveButton("Delete", (dialog, which) ->
                        runBulk(activity, projectId, selected,
                                onChanged,
                                capture -> ProjectStore.deleteCapture(
                                        activity, projectId,
                                        capture.optString("id")),
                                "Deleted captures"))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void bulkWalkthroughDialog(Activity activity,
            String projectId, List<JSONObject> selected,
            Runnable onChanged) {
        JSONObject project = ProjectStore.load(activity, projectId);
        JSONArray sequences = project == null ? null
                : project.optJSONArray("sequences");
        List<JSONObject> existing = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        if (sequences != null) {
            for (int i = 0; i < sequences.length(); i++) {
                JSONObject seq = sequences.optJSONObject(i);
                if (seq == null) continue;
                existing.add(seq);
                JSONArray ids = seq.optJSONArray("capture_ids");
                labels.add(seq.optString("name") + " ("
                        + (ids == null ? 0 : ids.length())
                        + " captures)");
            }
        }
        labels.add("New walkthrough…");
        new AlertDialog.Builder(activity)
                .setTitle("Add to which walkthrough?")
                .setMessage("Captures are added in the order they "
                        + "were taken. Ones already in the "
                        + "walkthrough are skipped.")
                .setItems(labels.toArray(new String[0]),
                        (dialog, which) -> {
                    if (which < existing.size()) {
                        addToWalkthrough(activity, projectId, selected,
                                existing.get(which).optString("id"),
                                null, onChanged);
                    } else {
                        EditText input = new EditText(activity);
                        input.setHint("Walkthrough name "
                                + "(e.g. Kitchen refit)");
                        input.setContentDescription(
                                "New walkthrough name");
                        new AlertDialog.Builder(activity)
                                .setTitle("New walkthrough")
                                .setView(input)
                                .setPositiveButton("Create",
                                        (d2, w2) -> {
                                    String name = input.getText()
                                            .toString().trim();
                                    if (name.isEmpty()) {
                                        Toast.makeText(activity,
                                                "Give the walkthrough "
                                                        + "a name first.",
                                                Toast.LENGTH_LONG)
                                                .show();
                                        return;
                                    }
                                    addToWalkthrough(activity,
                                            projectId, selected, null,
                                            name, onChanged);
                                })
                                .setNegativeButton("Cancel", null)
                                .show();
                    }
                })
                .show();
    }

    private static void addToWalkthrough(Activity activity,
            String projectId, List<JSONObject> selected,
            String sequenceId, String newName, Runnable onChanged) {
        // Oldest first: a walkthrough reads in taken order.
        List<JSONObject> ordered = new ArrayList<>(selected);
        ordered.sort((a, b) -> {
            int byTime = Long.compare(a.optLong("taken_at"),
                    b.optLong("taken_at"));
            return byTime != 0 ? byTime : a.optString("file_name")
                    .compareTo(b.optString("file_name"));
        });
        new Thread(() -> {
            int added = 0;
            int skipped = 0;
            String name = newName;
            boolean ok = false;
            synchronized (ProjectStore.LOCK) {
                JSONObject project = ProjectStore.load(activity,
                        projectId);
                if (project != null) {
                    try {
                        JSONArray sequences = project
                                .optJSONArray("sequences");
                        if (sequences == null) {
                            sequences = new JSONArray();
                            project.put("sequences", sequences);
                        }
                        JSONObject sequence = null;
                        if (sequenceId != null) {
                            for (int i = 0; i < sequences.length();
                                    i++) {
                                JSONObject seq = sequences
                                        .optJSONObject(i);
                                if (seq != null && sequenceId.equals(
                                        seq.optString("id"))) {
                                    sequence = seq;
                                    break;
                                }
                            }
                        }
                        if (sequence == null && newName != null) {
                            sequence = new JSONObject();
                            sequence.put("id", java.util.UUID
                                    .randomUUID().toString());
                            sequence.put("name", newName);
                            sequence.put("capture_ids",
                                    new JSONArray());
                            sequence.put("created_at",
                                    System.currentTimeMillis() / 1000);
                            sequences.put(sequence);
                        }
                        if (sequence != null) {
                            name = sequence.optString("name");
                            JSONArray ids = sequence
                                    .optJSONArray("capture_ids");
                            if (ids == null) {
                                ids = new JSONArray();
                                sequence.put("capture_ids", ids);
                            }
                            java.util.Set<String> present =
                                    new java.util.HashSet<>();
                            for (int i = 0; i < ids.length(); i++) {
                                present.add(ids.optString(i));
                            }
                            for (JSONObject capture : ordered) {
                                String id = capture.optString("id");
                                // Only add captures still in the
                                // project; a stale selection must
                                // not plant dangling ids.
                                if (ProjectStore.findCapture(project,
                                        id) == null
                                        || !present.add(id)) {
                                    skipped++;
                                } else {
                                    ids.put(id);
                                    added++;
                                }
                            }
                            if (added > 0) {
                                ActivityLog.append(activity, project,
                                        "project",
                                        "Added " + added
                                                + " capture"
                                                + (added == 1 ? ""
                                                        : "s")
                                                + " to walkthrough "
                                                + name,
                                        "");
                                ProjectStore.save(activity, project);
                            }
                            ok = true;
                        }
                    } catch (Exception ignored) {
                        ok = false;
                    }
                }
            }
            int addedCount = added;
            int skippedCount = skipped;
            String finalName = name;
            boolean success = ok;
            activity.runOnUiThread(() -> {
                if (activity.isFinishing()
                        || activity.isDestroyed()) {
                    return;
                }
                Toast.makeText(activity, !success
                        ? "Could not update the walkthrough."
                        : "Added " + addedCount + " capture"
                                + (addedCount == 1 ? "" : "s")
                                + " to \u201c" + finalName + "\u201d"
                                + (skippedCount > 0
                                        ? " (" + skippedCount
                                                + " already there or "
                                                + "removed)"
                                        : "") + ".",
                        Toast.LENGTH_LONG).show();
                if (success && addedCount > 0
                        && onChanged != null) {
                    onChanged.run();
                }
            });
        }).start();
    }

    private interface BulkOp {
        boolean apply(JSONObject capture) throws Exception;
    }

    /** Run a per-capture bulk op off the UI thread; report counts. */
    private static void runBulk(Activity activity, String projectId,
            List<JSONObject> selected, Runnable onChanged,
            BulkOp op, String doneVerb) {
        Toast.makeText(activity, "Working on " + selected.size()
                + " capture" + (selected.size() == 1 ? "" : "s")
                + "…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int done = 0;
            int failed = 0;
            for (JSONObject capture : selected) {
                try {
                    if (op.apply(capture)) done++;
                    else failed++;
                } catch (Exception e) {
                    failed++;
                }
            }
            if (done > 0) {
                ActivityLog.log(activity, projectId, "capture",
                        doneVerb + " on " + done + " capture"
                                + (done == 1 ? "" : "s")
                                + (failed > 0 ? " (" + failed
                                        + " failed)" : ""),
                        "");
            }
            int doneCount = done;
            int failedCount = failed;
            activity.runOnUiThread(() -> {
                if (activity.isFinishing()
                        || activity.isDestroyed()) {
                    return;
                }
                Toast.makeText(activity, failedCount == 0
                        ? doneVerb + " on " + doneCount + " capture"
                                + (doneCount == 1 ? "" : "s") + "."
                        : doneVerb + " on " + doneCount + " of "
                                + selected.size() + " captures — "
                                + failedCount + " failed (they may "
                                + "have been removed).",
                        Toast.LENGTH_LONG).show();
                if (doneCount > 0 && onChanged != null) {
                    onChanged.run();
                }
            });
        }).start();
    }
}
