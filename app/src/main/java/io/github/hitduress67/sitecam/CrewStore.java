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

    private static final Object LOCK = new Object();
    private static final int MAX_MEMBERS = 200;

    private CrewStore() {}

    private static File file(Context context) {
        return new File(context.getFilesDir(), "crew.json");
    }

    /** A load-modify-save step run under the crew lock. Return
     *  false to abort without writing (validation failed). */
    interface Mutation {
        boolean apply(JSONObject root) throws Exception;
    }

    /**
     * Transactional load-modify-save under one lock: the mutation
     * sees the stored state as it is now (not a stale dialog
     * snapshot), and no merge/save from another thread can slip
     * between the read and the write and be overwritten.
     */
    static boolean mutate(Context context, Mutation mutation) {
        synchronized (LOCK) {
            try {
                JSONObject root = loadLocked(context);
                if (!mutation.apply(root)) return false;
                return saveLocked(context, root);
            } catch (Exception e) {
                android.util.Log.e("SiteCam", "crew mutation failed", e);
                return false;
            }
        }
    }

    /**
     * {members: [...], current_id: "..."}. First run (no crew
     * file, backup or quarantined copy has ever existed) creates
     * a default admin profile ("Me") so author stamping works.
     * A crew file that exists but is unusable is NOT first run:
     * it is quarantined and the fallback is a read-only viewer
     * profile flagged {@code recovered_from_corrupt}, so corrupt
     * or tampered data can never silently mint an admin. Admin
     * access is restored from the crew screen after proving
     * control of the phone (device credential / biometrics).
     */
    static JSONObject load(Context context) {
        synchronized (LOCK) {
            return loadLocked(context);
        }
    }

    private static boolean hadCrewData(Context context) {
        File f = file(context);
        if (f.exists()
                || new File(f.getParentFile(), "crew.json.bak").exists()) {
            return true;
        }
        File[] siblings = f.getParentFile() == null
                ? null : f.getParentFile().listFiles();
        if (siblings != null) {
            for (File sibling : siblings) {
                if (sibling.getName().startsWith("crew.json.corrupt-")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static JSONObject loadLocked(Context context) {
        boolean hadData = hadCrewData(context);
        try {
            File f = file(context);
            if (f.exists() || hadData) {
                // readJsonObject heals from crew.json.bak and
                // quarantines a corrupt main file itself.
                JSONObject root = ProjectStore.readJsonObject(f);
                if (root != null && root.optJSONArray("members") != null) {
                    JSONArray clean = sanitiseMembers(
                            root.optJSONArray("members"));
                    if (clean.length() > 0) {
                        root.put("members", clean);
                        return root;
                    }
                }
                // Valid JSON with no usable members, or nothing
                // readable at all: quarantine whatever is left
                // rather than overwriting it with a fresh admin.
                if (f.exists()) ProjectStore.quarantine(f);
            }
        } catch (Exception ignored) {
            // Fall through to the fallback profile below.
        }
        JSONObject root = new JSONObject();
        try {
            JSONObject me = hadData
                    ? newMember("Recovered profile", ROLE_VIEWER,
                            COLOURS[1])
                    : newMember("Me", ROLE_ADMIN, COLOURS[0]);
            JSONArray members = new JSONArray();
            members.put(me);
            root.put("members", members);
            root.put("current_id", me.getString("id"));
            if (hadData) root.put("recovered_from_corrupt", true);
            saveLocked(context, root);
        } catch (Exception ignored) {
        }
        return root;
    }

    /** True when crew data was corrupt and the fallback viewer
     *  profile is in use pending an authenticated recovery. */
    static boolean recoveredFromCorrupt(Context context) {
        return load(context).optBoolean("recovered_from_corrupt", false);
    }

    /**
     * Restore admin access after a corrupt-crew fallback or a
     * profile downgrade trap. Only called after the user proved
     * control of the phone (device credential / biometrics):
     * switches to an existing admin profile when one survives,
     * otherwise promotes the current profile. Returns the name
     * of the admin profile now current, or "" on failure.
     */
    static String recoverAdmin(Context context) {
        String[] recovered = {""};
        boolean ok = mutate(context, root -> {
            JSONArray members = sanitiseMembers(
                    root.optJSONArray("members"));
            if (members.length() == 0) return false;
            JSONObject admin = null;
            for (int i = 0; i < members.length(); i++) {
                JSONObject m = members.optJSONObject(i);
                if (m != null && ROLE_ADMIN.equals(
                        normaliseRole(m.optString("role")))) {
                    admin = m;
                    break;
                }
            }
            if (admin == null) {
                admin = find(members, root.optString("current_id"));
                if (admin == null) admin = members.optJSONObject(0);
                if (admin == null) return false;
                admin.put("role", ROLE_ADMIN);
                if ("Recovered profile".equals(admin.optString("name"))) {
                    admin.put("name", "Me");
                }
            }
            root.put("members", members);
            root.put("current_id", admin.optString("id"));
            root.remove("recovered_from_corrupt");
            recovered[0] = admin.optString("name");
            return true;
        });
        return ok ? recovered[0] : "";
    }

    /** False when the write failed (callers should say so). */
    static boolean save(Context context, JSONObject root) {
        synchronized (LOCK) {
            return saveLocked(context, root);
        }
    }

    private static boolean saveLocked(Context context, JSONObject root) {
        try {
            // Never persist a crew with nobody in it, or with no
            // admin at all (outside the corrupt-data fallback):
            // either would trap the phone with no way back in.
            JSONArray clean = sanitiseMembers(
                    root.optJSONArray("members"));
            if (clean.length() == 0) return false;
            boolean hasAdmin = false;
            for (int i = 0; i < clean.length(); i++) {
                JSONObject m = clean.optJSONObject(i);
                if (m != null && ROLE_ADMIN.equals(
                        normaliseRole(m.optString("role")))) {
                    hasAdmin = true;
                }
            }
            if (!hasAdmin
                    && !root.optBoolean("recovered_from_corrupt", false)) {
                return false;
            }
            root.put("members", clean);
            if (find(clean, root.optString("current_id")) == null) {
                root.put("current_id",
                        clean.getJSONObject(0).optString("id"));
            }
            ProjectStore.writeText(file(context), root.toString(2));
            return true;
        } catch (Exception e) {
            android.util.Log.e("SiteCam", "crew save failed", e);
            return false;
        }
    }

    /**
     * Drop malformed/duplicate members from a loaded or imported
     * crew list and normalise roles/colours/names. Empty ids and
     * duplicate ids are dropped (they would make "current user"
     * ambiguous); unknown roles become viewer, never crew.
     */
    static JSONArray sanitiseMembers(JSONArray members) {
        JSONArray out = new JSONArray();
        if (members == null) return out;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < members.length() && out.length() < MAX_MEMBERS;
                i++) {
            JSONObject m = members.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("id").trim();
            // Ids are UUIDs this app minted; anything with
            // whitespace/controls or absurd length is imported
            // junk that would break lookups and mentions.
            if (id.isEmpty() || id.length() > 128
                    || !id.equals(cleanText(id, 128).replace(" ", ""))
                    || !seen.add(id)) {
                continue;
            }
            try {
                JSONObject clean = new JSONObject();
                clean.put("id", id);
                String name = cleanText(m.optString("name"), 80);
                clean.put("name", name.isEmpty() ? "Crew member" : name);
                clean.put("role", normaliseRole(m.optString("role")));
                clean.put("colour", paletteColour(
                        m.optString("colour", COLOURS[0])));
                clean.put("created_at", m.optLong("created_at"));
                out.put(clean);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    /**
     * Display text from any source (typed, imported, synced):
     * strips control and bidi-override characters that can spoof
     * names/labels, collapses whitespace runs, and truncates
     * code-point-safely. Zero-width joiner/non-joiner are kept so
     * legitimate names/emoji sequences survive.
     */
    static String cleanText(String text, int maxCodePoints) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder();
        boolean pendingSpace = false;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x200D || cp == 0x200C) {
                out.appendCodePoint(cp);
                continue;
            }
            int type = Character.getType(cp);
            if (type == Character.CONTROL
                    || type == Character.FORMAT
                    || cp == 0x2028 || cp == 0x2029
                    || cp == 0xFEFF) {
                // Controls, bidi overrides/isolates, zero-width
                // and BOM characters: drop (whitespace controls
                // become a single space below).
                if (Character.isWhitespace(cp)) pendingSpace = true;
                continue;
            }
            if (Character.isWhitespace(cp)) {
                pendingSpace = true;
                continue;
            }
            if (pendingSpace && out.length() > 0) out.append(' ');
            pendingSpace = false;
            out.appendCodePoint(cp);
        }
        return truncate(out.toString(), maxCodePoints);
    }

    /**
     * Only palette colours survive sanitising: an imported
     * arbitrary hex (white, near-background) would make the
     * initials chip unreadable. Palette colours are checked for
     * chip contrast in the crew screen.
     */
    static String paletteColour(String colour) {
        if (colour != null) {
            for (String allowed : COLOURS) {
                if (allowed.equalsIgnoreCase(colour.trim())) {
                    return allowed;
                }
            }
        }
        return COLOURS[0];
    }

    /** Code-point-safe truncation (never splits a surrogate pair). */
    static String truncate(String text, int maxCodePoints) {
        if (text == null) return "";
        if (text.codePointCount(0, text.length()) <= maxCodePoints) {
            return text;
        }
        return text.substring(0,
                text.offsetByCodePoints(0, maxCodePoints));
    }

    static JSONObject newMember(String name, String role, String colour)
            throws Exception {
        JSONObject member = new JSONObject();
        member.put("id", UUID.randomUUID().toString());
        String cleanName = cleanText(name, 80);
        member.put("name", cleanName.isEmpty() ? "Crew member" : cleanName);
        member.put("role", normaliseRole(role));
        member.put("colour", paletteColour(colour));
        member.put("created_at", System.currentTimeMillis() / 1000);
        return member;
    }

    static String normaliseRole(String role) {
        if (role == null) return ROLE_VIEWER;
        switch (role.trim().toLowerCase(java.util.Locale.US)) {
            case "admin": return ROLE_ADMIN;
            case "crew": return ROLE_CREW;
            default: return ROLE_VIEWER;
        }
    }

    /** Privilege rank for anti-escalation checks. */
    static int roleRank(String role) {
        switch (normaliseRole(role)) {
            case ROLE_ADMIN: return 2;
            case ROLE_CREW: return 1;
            default: return 0;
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
        return me == null ? ROLE_VIEWER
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
        if (member == null) return Color.rgb(0xE0, 0x8A, 0x3C);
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
        synchronized (LOCK) {
            try {
                JSONObject root = loadLocked(context);
                JSONArray local = sanitiseMembers(
                        root.optJSONArray("members"));
                String currentId = root.optString("current_id");
                java.util.Set<String> tombstones =
                        new java.util.HashSet<>();
                for (JSONArray source : new JSONArray[]{
                        root.optJSONArray("deleted_ids"),
                        project.optJSONArray("crew_deleted")}) {
                    if (source == null) continue;
                    for (int i = 0; i < source.length()
                            && tombstones.size() < 1000; i++) {
                        String id = source.optString(i).trim();
                        if (!id.isEmpty()) tombstones.add(id);
                    }
                }
                // An imported/synced snapshot must never delete
                // this phone's current user or every local admin —
                // that would silently hand the phone to whoever
                // wrote the snapshot (their profile would become
                // current, with nobody able to administer crew).
                // Local deletions already removed the member
                // locally, so protecting these loses nothing
                // legitimate. Note the count must include admins
                // the snapshot wants tombstoned: with two admins
                // both tombstoned, "surviving admins" is zero and
                // protecting only a survivor protects nobody.
                tombstones.remove(currentId);
                java.util.List<String> localAdminIds =
                        new ArrayList<>();
                for (int i = 0; i < local.length(); i++) {
                    JSONObject m = local.optJSONObject(i);
                    if (m != null && ROLE_ADMIN.equals(
                            normaliseRole(m.optString("role")))) {
                        localAdminIds.add(m.optString("id"));
                    }
                }
                boolean anyAdminSurvives = false;
                for (String adminId : localAdminIds) {
                    if (!tombstones.contains(adminId)) {
                        anyAdminSurvives = true;
                    }
                }
                if (!localAdminIds.isEmpty() && !anyAdminSurvives) {
                    // Keep one local admin: the current user if
                    // they are an admin, else the first local one.
                    String keep = localAdminIds.contains(currentId)
                            ? currentId : localAdminIds.get(0);
                    tombstones.remove(keep);
                }
                JSONArray snapshot = sanitiseMembers(
                        project.optJSONArray("crew"));
                java.util.Map<String, JSONObject> byId =
                        new java.util.LinkedHashMap<>();
                for (int i = 0; i < snapshot.length(); i++) {
                    JSONObject m = snapshot.optJSONObject(i);
                    if (m != null
                            && !tombstones.contains(m.optString("id"))) {
                        byId.put(m.optString("id"), m);
                    }
                }
                for (int i = 0; i < local.length(); i++) {
                    JSONObject m = local.optJSONObject(i);
                    if (m != null
                            && !tombstones.contains(m.optString("id"))) {
                        byId.put(m.optString("id"), m);
                    }
                }
                if (byId.isEmpty()) return;
                // Cap the union at MAX_MEMBERS, keeping the current
                // user, local members and admins first so the next
                // load's sanitise cannot drop them.
                java.util.List<JSONObject> ordered =
                        new ArrayList<>(byId.values());
                java.util.Set<String> localIds =
                        new java.util.HashSet<>();
                for (int i = 0; i < local.length(); i++) {
                    JSONObject m = local.optJSONObject(i);
                    if (m != null) localIds.add(m.optString("id"));
                }
                ordered.sort((a, b) -> Integer.compare(
                        mergePriority(b, currentId, localIds),
                        mergePriority(a, currentId, localIds)));
                JSONArray merged = new JSONArray();
                for (JSONObject m : ordered) {
                    if (merged.length() >= MAX_MEMBERS) break;
                    merged.put(m);
                }
                byId.keySet().retainAll(collectIds(merged));
                JSONArray deleted = new JSONArray();
                for (String id : tombstones) deleted.put(id);
                root.put("members", merged);
                root.put("deleted_ids", deleted);
                if (!byId.containsKey(currentId)) {
                    // Prefer a surviving local profile over an
                    // imported one as the new current user.
                    String fallback = merged.getJSONObject(0)
                            .optString("id");
                    for (int i = 0; i < local.length(); i++) {
                        JSONObject m = local.optJSONObject(i);
                        if (m != null && byId.containsKey(
                                m.optString("id"))) {
                            fallback = m.optString("id");
                            break;
                        }
                    }
                    root.put("current_id", fallback);
                }
                // saveLocked refuses a no-admin crew outside the
                // corrupt fallback; a snapshot that would leave
                // this phone admin-less must not be persisted or
                // echoed back into the project.
                if (!saveLocked(context, root)) return;
                project.put("crew", new JSONArray(merged.toString()));
                project.put("crew_deleted", deleted);
            } catch (Exception ignored) {
            }
        }
    }

    private static int mergePriority(JSONObject member,
                                     String currentId,
                                     java.util.Set<String> localIds) {
        int priority = 0;
        if (member.optString("id").equals(currentId)) priority += 4;
        if (localIds.contains(member.optString("id"))) priority += 2;
        if (ROLE_ADMIN.equals(normaliseRole(member.optString("role")))) {
            priority += 1;
        }
        return priority;
    }

    private static java.util.Set<String> collectIds(JSONArray members) {
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m != null) ids.add(m.optString("id"));
        }
        return ids;
    }

    /** Record a deleted profile id so snapshots cannot revive it.
     *  Refuses to tombstone the current user or the last admin:
     *  a tombstone for either would be honoured by the next merge
     *  on another phone and could strand it admin-less. */
    static void tombstone(Context context, String memberId) {
        if (memberId == null || memberId.isEmpty()) return;
        mutate(context, root -> {
            JSONArray members = sanitiseMembers(
                    root.optJSONArray("members"));
            if (memberId.equals(root.optString("current_id"))) {
                return false;
            }
            JSONObject target = find(members, memberId);
            if (target != null && ROLE_ADMIN.equals(
                    normaliseRole(target.optString("role")))) {
                int admins = 0;
                for (int i = 0; i < members.length(); i++) {
                    JSONObject m = members.optJSONObject(i);
                    if (m != null && ROLE_ADMIN.equals(
                            normaliseRole(m.optString("role")))) {
                        admins++;
                    }
                }
                if (admins <= 1) return false;
            }
            JSONArray deleted = root.optJSONArray("deleted_ids");
            if (deleted == null) deleted = new JSONArray();
            boolean present = false;
            for (int i = 0; i < deleted.length(); i++) {
                if (memberId.equals(deleted.optString(i))) present = true;
            }
            if (!present) {
                while (deleted.length() >= 1000) deleted.remove(0);
                deleted.put(memberId);
            }
            root.put("deleted_ids", deleted);
            return true;
        });
    }

    static JSONObject find(JSONArray members, String id) {
        if (members == null || id == null) return null;
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m != null && id.equals(m.optString("id"))) return m;
        }
        return null;
    }

    /**
     * Crew JSON array for mention resolution (local + project).
     * Both sources are sanitised (names stripped of controls/bidi
     * spoofing, roles/colours normalised, ids validated) and the
     * union is capped, so a synced snapshot cannot feed the
     * mention resolver unbounded or spoofed entries. Only the
     * fields mention resolution needs are passed on.
     */
    static JSONArray crewJsonForMentions(Context context, JSONObject project) {
        JSONArray out = new JSONArray();
        java.util.Set<String> seen = new java.util.HashSet<>();
        JSONArray local = load(context).optJSONArray("members");
        JSONArray snapshot = project == null ? null
                : project.optJSONArray("crew");
        for (JSONArray source : new JSONArray[]{local, snapshot}) {
            if (source == null) continue;
            JSONArray clean = sanitiseMembers(source);
            for (int i = 0; i < clean.length()
                    && out.length() < MAX_MEMBERS; i++) {
                JSONObject m = clean.optJSONObject(i);
                if (m != null && seen.add(m.optString("id"))) {
                    try {
                        JSONObject slim = new JSONObject();
                        slim.put("id", m.optString("id"));
                        slim.put("name", m.optString("name"));
                        slim.put("role", m.optString("role"));
                        out.put(slim);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return out;
    }
}
