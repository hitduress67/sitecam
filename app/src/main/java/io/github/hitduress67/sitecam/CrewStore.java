package io.github.hitduress67.sitecam;

import android.content.Context;
import android.graphics.Color;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Local crew profiles (0.5.0 "Crew"). There are no SiteCam accounts:
 * profiles live in filesDir/crew.json on this phone, the current
 * user stamps captures/comments/forms/invoices, and a snapshot of
 * the crew travels inside each project.json so teammates sharing
 * the same WebDAV/S3 folder see the same names and roles.
 *
 * Roles gate this phone's UI: admin (everything, including crew and
 * server settings), crew (capture, comment, forms, invoices) and
 * viewer (client viewer, read-only). They are not server-enforced:
 * anyone with write access to the server folder can write files
 * there — the crew screen says so plainly.
 */
final class CrewStore {
    static final String ROLE_ADMIN = "admin";
    static final String ROLE_CREW = "crew";
    static final String ROLE_VIEWER = "viewer";

    static final String[] COLOURS = {
            "#E08A3C", "#4C9AFF", "#36B37E", "#FF5630",
            "#8777D9", "#00B8D9", "#FFAB00", "#FF8B00",
    };

    private CrewStore() {}

    private static File file(Context context) {
        return new File(context.getFilesDir(), "crew.json");
    }

    /** {members: [...], current_id: "..."}; creates a default admin
     *  profile ("Me") on first use so author stamping always works. */
    static JSONObject load(Context context) {
        try {
            File f = file(context);
            if (f.exists()) {
                JSONObject root = ProjectStore.readJsonObject(f);
                if (root != null && root.optJSONArray("members") != null
                        && root.optJSONArray("members").length() > 0) {
                    return root;
                }
            }
        } catch (Exception ignored) {
            // Fall through to a fresh default profile.
        }
        JSONObject root = new JSONObject();
        try {
            JSONObject me = newMember("Me", ROLE_ADMIN, COLOURS[0]);
            JSONArray members = new JSONArray();
            members.put(me);
            root.put("members", members);
            root.put("current_id", me.getString("id"));
            save(context, root);
        } catch (Exception ignored) {
        }
        return root;
    }

    static void save(Context context, JSONObject root) {
        try {
            ProjectStore.writeText(file(context), root.toString(2));
        } catch (Exception ignored) {
        }
    }

    static JSONObject newMember(String name, String role, String colour)
            throws Exception {
        JSONObject member = new JSONObject();
        member.put("id", UUID.randomUUID().toString());
        member.put("name", name == null || name.trim().isEmpty()
                ? "Crew member" : name.trim());
        member.put("role", normaliseRole(role));
        member.put("colour", colour == null ? COLOURS[0] : colour);
        member.put("created_at", System.currentTimeMillis() / 1000);
        return member;
    }

    static String normaliseRole(String role) {
        if (role == null) return ROLE_CREW;
        switch (role.trim().toLowerCase(java.util.Locale.US)) {
            case "admin": return ROLE_ADMIN;
            case "viewer":
            case "client":
            case "client-viewer": return ROLE_VIEWER;
            default: return ROLE_CREW;
        }
    }

    static String roleLabel(String role) {
        switch (normaliseRole(role)) {
            case ROLE_ADMIN: return "Admin";
            case ROLE_VIEWER: return "Client viewer (read-only)";
            default: return "Crew";
        }
    }

    static List<JSONObject> members(Context context) {
        List<JSONObject> out = new ArrayList<>();
        JSONArray array = load(context).optJSONArray("members");
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject m = array.optJSONObject(i);
                if (m != null) out.add(m);
            }
        }
        return out;
    }

    /** The selected current user; falls back to the first member. */
    static JSONObject current(Context context) {
        JSONObject root = load(context);
        String currentId = root.optString("current_id");
        JSONArray array = root.optJSONArray("members");
        JSONObject first = null;
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject m = array.optJSONObject(i);
                if (m == null) continue;
                if (first == null) first = m;
                if (currentId.equals(m.optString("id"))) return m;
            }
        }
        return first;
    }

    static String currentId(Context context) {
        JSONObject me = current(context);
        return me == null ? "" : me.optString("id");
    }

    static String currentName(Context context) {
        JSONObject me = current(context);
        return me == null ? "Me" : me.optString("name", "Me");
    }

    static String currentRole(Context context) {
        JSONObject me = current(context);
        return me == null ? ROLE_ADMIN
                : normaliseRole(me.optString("role"));
    }

    static boolean isAdmin(Context context) {
        return ROLE_ADMIN.equals(currentRole(context));
    }

    static boolean isViewer(Context context) {
        return ROLE_VIEWER.equals(currentRole(context));
    }

    static boolean canWrite(Context context) {
        return !isViewer(context);
    }

    /** Stamp author_id/author_name on a capture/comment/form/invoice. */
    static void stampAuthor(Context context, JSONObject target) {
        try {
            target.put("author_id", currentId(context));
            target.put("author_name", currentName(context));
        } catch (Exception ignored) {
        }
    }

    /** "● Jo Smith · Admin" style chip text for headers. */
    static String describeCurrent(Context context) {
        JSONObject me = current(context);
        if (me == null) return "No crew profile";
        return Native.initials(me.optString("name")) + " · "
                + me.optString("name") + " · "
                + roleLabel(me.optString("role"));
    }

    static int colourOf(JSONObject member) {
        try {
            return Color.parseColor(member.optString("colour", COLOURS[0]));
        } catch (Exception e) {
            return Color.rgb(0xE0, 0x8A, 0x3C);
        }
    }

    /**
     * Merge the local crew with a project's crew snapshot (union by
     * id; the local profile wins for the same id, since this phone
     * owns its copy), so a downloaded shared project brings its
     * crew with it and a pushed project carries the whole crew.
     * Deleted profile ids are tombstoned in both crew.json and the
     * project ("crew_deleted") so a snapshot can never resurrect a
     * deleted member. Does not change the current user unless they
     * were deleted elsewhere.
     */
    static void mergeWithProject(Context context, JSONObject project) {
        if (project == null) return;
        try {
            JSONObject root = load(context);
            JSONArray local = root.optJSONArray("members");
            if (local == null) {
                local = new JSONArray();
                root.put("members", local);
            }
            java.util.Set<String> tombstones = new java.util.HashSet<>();
            for (JSONArray source : new JSONArray[]{
                    root.optJSONArray("deleted_ids"),
                    project.optJSONArray("crew_deleted")}) {
                if (source == null) continue;
                for (int i = 0; i < source.length(); i++) {
                    tombstones.add(source.optString(i));
                }
            }
            JSONArray snapshot = project.optJSONArray("crew");
            if (snapshot == null) snapshot = new JSONArray();
            java.util.Map<String, JSONObject> byId =
                    new java.util.LinkedHashMap<>();
            for (int i = 0; i < snapshot.length(); i++) {
                JSONObject m = snapshot.optJSONObject(i);
                if (m != null && !tombstones.contains(m.optString("id"))) {
                    byId.put(m.optString("id"),
                            new JSONObject(m.toString()));
                }
            }
            for (int i = 0; i < local.length(); i++) {
                JSONObject m = local.optJSONObject(i);
                if (m != null && !tombstones.contains(m.optString("id"))) {
                    byId.put(m.optString("id"),
                            new JSONObject(m.toString()));
                }
            }
            JSONArray merged = new JSONArray();
            for (JSONObject m : byId.values()) merged.put(m);
            JSONArray deleted = new JSONArray();
            for (String id : tombstones) deleted.put(id);
            root.put("members", merged);
            root.put("deleted_ids", deleted);
            if (!byId.containsKey(root.optString("current_id"))
                    && merged.length() > 0) {
                root.put("current_id",
                        merged.getJSONObject(0).optString("id"));
            }
            save(context, root);
            project.put("crew", new JSONArray(merged.toString()));
            project.put("crew_deleted", deleted);
        } catch (Exception ignored) {
        }
    }

    /** Record a deleted profile id so snapshots cannot revive it. */
    static void tombstone(Context context, String memberId) {
        JSONObject root = load(context);
        try {
            JSONArray deleted = root.optJSONArray("deleted_ids");
            if (deleted == null) deleted = new JSONArray();
            boolean present = false;
            for (int i = 0; i < deleted.length(); i++) {
                if (memberId.equals(deleted.optString(i))) present = true;
            }
            if (!present) deleted.put(memberId);
            root.put("deleted_ids", deleted);
            save(context, root);
        } catch (Exception ignored) {
        }
    }

    static JSONObject find(JSONArray members, String id) {
        if (members == null || id == null) return null;
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m != null && id.equals(m.optString("id"))) return m;
        }
        return null;
    }

    /** Crew JSON array for mention resolution (local + project). */
    static JSONArray crewJsonForMentions(Context context, JSONObject project) {
        JSONArray out = new JSONArray();
        java.util.Set<String> seen = new java.util.HashSet<>();
        JSONArray local = load(context).optJSONArray("members");
        JSONArray snapshot = project == null ? null
                : project.optJSONArray("crew");
        for (JSONArray source : new JSONArray[]{local, snapshot}) {
            if (source == null) continue;
            for (int i = 0; i < source.length(); i++) {
                JSONObject m = source.optJSONObject(i);
                if (m != null && seen.add(m.optString("id"))) {
                    out.put(m);
                }
            }
        }
        return out;
    }
}
