package io.github.hitduress67.sitecam;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Form templates: built-ins from the Rust core (first fix, second
 * fix, snagging) plus the user's own, stored as JSON in
 * filesDir/form_templates.json. Templates can be duplicated and
 * shared as JSON (export/import below); imported templates always
 * get fresh ids so a shared file can never overwrite an existing
 * template or shadow a built-in.
 */
final class FormTemplates {
    private FormTemplates() {}

    private static File customFile(Context context) {
        return new File(context.getFilesDir(), "form_templates.json");
    }

    static JSONArray loadCustom(Context context) {
        try {
            File f = customFile(context);
            if (!f.exists()) return new JSONArray();
            JSONArray parsed = ProjectStore.readJsonArray(f);
            return parsed == null ? new JSONArray() : parsed;
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static final Object LOCK = new Object();
    private static final int MAX_CUSTOM_TEMPLATES = 200;
    // Matches the Rust core's parse_template_lines cap: at 200 a
    // 201-500 item template parsed fine, then saveCustom refused
    // it with a generic "could not save".
    private static final int MAX_ITEMS = 500;
    private static final int MAX_NAME_CHARS = 120;
    private static final int MAX_LABEL_CHARS = 300;
    private static final int MAX_DESCRIPTION_CHARS = 300;
    private static final int MAX_ID_CHARS = 128;
    /** Import guards: a pasted/shared file is untrusted input. */
    static final int MAX_IMPORT_CHARS = 1_000_000;
    private static final int MAX_IMPORT_TEMPLATES = 50;

    static String normaliseKind(String kind) {
        String k = kind == null ? "" : kind.trim()
                .toLowerCase(java.util.Locale.US);
        switch (k) {
            case "check":
            case "text":
            case "number":
            case "yesno":
            case "date":
                return k;
            // Spellings other tools / hand-written JSON use.
            case "checkbox":
            case "tick":
            case "tickbox":
                return "check";
            case "yes/no":
            case "yes_no":
            case "yes-no":
            case "y/n":
            case "boolean":
                return "yesno";
            case "numeric":
            case "amount":
                return "number";
            default:
                return "check";
        }
    }

    private static String capText(String value, int maxChars) {
        // Control characters (incl. newlines) in a name/label
        // break picker rows and PDF lines; collapse them to
        // spaces before trimming/capping.
        String trimmed = value == null ? ""
                : value.replaceAll("[\\u0000-\\u001F\\u007F]+", " ")
                        .trim();
        return trimmed.length() > maxChars
                ? trimmed.substring(0, maxChars).trim() : trimmed;
    }

    /**
     * A clean copy of a template definition: trimmed/capped
     * name and labels, empty-label items dropped, kinds
     * normalised, item ids made unique. Null when nothing
     * usable remains. Applied on save so a restored/imported
     * form_templates.json cannot smuggle in a 10,000-item or
     * duplicate-id template that hangs the form screen or
     * attaches answers to the wrong item.
     */
    static JSONObject normalise(JSONObject template) {
        try {
            if (template == null) return null;
            String name = capText(template.optString("name"),
                    MAX_NAME_CHARS);
            if (name.isEmpty()) return null;
            JSONArray defs = template.optJSONArray("items");
            if (defs == null) return null;
            JSONArray items = new JSONArray();
            java.util.Set<String> seenIds = new java.util.HashSet<>();
            for (int i = 0; i < defs.length()
                    && items.length() < MAX_ITEMS; i++) {
                JSONObject def = defs.optJSONObject(i);
                if (def == null) continue;
                String label = capText(def.optString("label"),
                        MAX_LABEL_CHARS);
                if (label.isEmpty()) continue;
                String itemId = def.optString("id").trim();
                if (itemId.isEmpty() || itemId.length() > MAX_ID_CHARS
                        || !seenIds.add(itemId)) {
                    itemId = UUID.randomUUID().toString();
                    seenIds.add(itemId);
                }
                JSONObject item = new JSONObject();
                item.put("id", itemId);
                item.put("label", label);
                item.put("kind", normaliseKind(def.optString("kind")));
                item.put("required", def.optBoolean("required"));
                item.put("required_photo",
                        def.optBoolean("required_photo"));
                items.put(item);
            }
            if (items.length() == 0) return null;
            JSONObject out = new JSONObject();
            String id = template.optString("id").trim();
            out.put("id", id.isEmpty() || id.length() > MAX_ID_CHARS
                    ? UUID.randomUUID().toString() : id);
            out.put("name", name);
            String description = capText(
                    template.optString("description"),
                    MAX_DESCRIPTION_CHARS);
            if (!description.isEmpty()) {
                out.put("description", description);
            }
            out.put("items", items);
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Save a template (assigning an id if it has none), replacing
     * any existing template with the same id instead of appending
     * duplicates on every save. The stored copy is normalised;
     * the caller's object is updated to match (id + items), so
     * instantiating it right after saving uses the clean form.
     */
    static boolean saveCustom(Context context, JSONObject template) {
        synchronized (LOCK) {
            try {
                JSONObject clean = normalise(template);
                if (clean == null) return false;
                JSONArray all = loadCustom(context);
                JSONArray kept = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject existing = all.optJSONObject(i);
                    if (existing != null && !clean.optString("id")
                            .equals(existing.optString("id"))) {
                        kept.put(existing);
                    }
                }
                if (kept.length() >= MAX_CUSTOM_TEMPLATES) return false;
                kept.put(clean);
                ProjectStore.writeText(customFile(context),
                        kept.toString(2));
                template.put("id", clean.optString("id"));
                template.put("name", clean.optString("name"));
                if (clean.has("description")) {
                    template.put("description",
                            clean.optString("description"));
                } else {
                    template.remove("description");
                }
                template.put("items", clean.optJSONArray("items"));
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    /** True when id belongs to a user-saved (deletable) template. */
    static boolean isCustom(Context context, String templateId) {
        if (templateId == null || templateId.isEmpty()) return false;
        JSONArray custom = loadCustom(context);
        for (int i = 0; i < custom.length(); i++) {
            JSONObject t = custom.optJSONObject(i);
            if (t != null && templateId.equals(t.optString("id"))) {
                return true;
            }
        }
        return false;
    }

    /** Delete a user-saved template. Built-ins cannot be deleted
     *  (they are not in the custom file, so this returns false). */
    static boolean deleteCustom(Context context, String templateId) {
        synchronized (LOCK) {
            try {
                JSONArray all = loadCustom(context);
                JSONArray kept = new JSONArray();
                boolean removed = false;
                for (int i = 0; i < all.length(); i++) {
                    JSONObject existing = all.optJSONObject(i);
                    if (existing == null) continue;
                    if (templateId != null && templateId
                            .equals(existing.optString("id"))) {
                        removed = true;
                    } else {
                        kept.put(existing);
                    }
                }
                if (!removed) return false;
                ProjectStore.writeText(customFile(context),
                        kept.toString(2));
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    /** Plain-English description for a built-in template id
     *  (the Rust core ships names/items only), or "" otherwise. */
    static String builtinDescription(String templateId) {
        if (templateId == null) return "";
        switch (templateId) {
            case "builtin-first-fix":
                return "First-fix stage: services routed, boxes "
                        + "fitted and tests passed before walls "
                        + "are closed up.";
            case "builtin-second-fix":
                return "Second-fix stage: fittings installed, "
                        + "sealed, tested and shown to the customer.";
            case "builtin-snagging":
                return "Record a defect: photo, description, "
                        + "severity, then proof it was put right.";
            default:
                return "";
        }
    }

    /** Description to show in the gallery: the template's own,
     *  else the built-in wording, else "". */
    static String descriptionOf(JSONObject template) {
        if (template == null) return "";
        String own = capText(template.optString("description"),
                MAX_DESCRIPTION_CHARS);
        return own.isEmpty()
                ? builtinDescription(template.optString("id")) : own;
    }

    /** One-line gallery summary, e.g. "6 items · 3 required ·
     *  2 need a photo". */
    static String summaryLine(JSONObject template) {
        JSONArray items = template == null
                ? null : template.optJSONArray("items");
        int count = items == null ? 0 : items.length();
        int required = 0;
        int photos = 0;
        if (items != null) {
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                if (item.optBoolean("required")) required++;
                if (item.optBoolean("required_photo")) photos++;
            }
        }
        StringBuilder sb = new StringBuilder()
                .append(count).append(count == 1 ? " item" : " items");
        if (required > 0) {
            sb.append(" · ").append(required).append(" required");
        }
        if (photos > 0) {
            sb.append(" · ").append(photos)
                    .append(photos == 1 ? " needs a photo"
                            : " need a photo");
        }
        return sb.toString();
    }

    /** Plain-English name for an item kind. */
    static String kindLabel(String kind) {
        switch (normaliseKind(kind)) {
            case "text": return "Written answer";
            case "number": return "Number";
            case "yesno": return "Yes / No";
            case "date": return "Date";
            default: return "Tick box";
        }
    }

    /** Built-in templates followed by custom ones. Duplicate
     *  ids (e.g. a restored custom file shadowing a built-in)
     *  appear once, built-in first; unusable custom entries
     *  (no name/items) are skipped rather than offered. Custom
     *  entries are normalised on the way out too, so a restored
     *  file with duplicate item ids or 10,000 items cannot reach
     *  the picker raw. */
    static List<JSONObject> all(Context context) {
        List<JSONObject> out = new ArrayList<>();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        try {
            JSONArray builtin = new JSONArray(Native.builtinTemplatesJson());
            for (int i = 0; i < builtin.length(); i++) {
                JSONObject t = normalise(builtin.optJSONObject(i));
                if (t != null && seenIds.add(t.optString("id"))) {
                    String description =
                            builtinDescription(t.optString("id"));
                    if (!description.isEmpty()
                            && !t.has("description")) {
                        t.put("description", description);
                    }
                    out.add(t);
                }
            }
        } catch (Exception ignored) {
            // Core templates unavailable; custom ones still work.
        }
        JSONArray custom = loadCustom(context);
        for (int i = 0; i < custom.length(); i++) {
            JSONObject raw = custom.optJSONObject(i);
            String rawId = raw == null ? "" : raw.optString("id").trim();
            // A custom entry claiming a built-in's id is a
            // shadow attempt (or a bad restore): built-in wins.
            if (!rawId.isEmpty() && seenIds.contains(rawId)) continue;
            JSONObject t = normalise(raw);
            if (t == null) continue;
            if (!seenIds.add(t.optString("id"))) continue;
            out.add(t);
        }
        return out;
    }

    /** Names already in use (built-in + custom), lower-cased. */
    private static java.util.Set<String> takenNames(Context context) {
        java.util.Set<String> taken = new java.util.HashSet<>();
        for (JSONObject t : all(context)) {
            taken.add(t.optString("name").trim()
                    .toLowerCase(java.util.Locale.US));
        }
        return taken;
    }

    /** "Name copy", "Name copy 2", … — first variant not taken.
     *  The base is shortened so the suffix always fits the cap. */
    static String uniqueCopyName(String base,
                                 java.util.Set<String> takenLower) {
        String stem = capText(base, MAX_NAME_CHARS);
        if (stem.isEmpty()) stem = "Template";
        for (int n = 1; n < 10_000; n++) {
            String suffix = n == 1 ? " copy" : " copy " + n;
            String trimmedStem = stem.length() + suffix.length()
                    > MAX_NAME_CHARS
                    ? stem.substring(0, MAX_NAME_CHARS
                            - suffix.length()).trim() : stem;
            String candidate = trimmedStem + suffix;
            if (!takenLower.contains(candidate
                    .toLowerCase(java.util.Locale.US))) {
                return candidate;
            }
        }
        return stem + " copy " + UUID.randomUUID()
                .toString().substring(0, 8);
    }

    /**
     * A copy of a template as a new custom template: fresh
     * template and item ids, "… copy" name that does not clash
     * with anything in the gallery. Works for built-ins too
     * (that is how a built-in gets customised). Null when the
     * source has nothing usable. Caller saves via saveCustom.
     */
    static JSONObject duplicate(Context context, JSONObject template) {
        JSONObject clean = normalise(template);
        if (clean == null) return null;
        try {
            clean.put("id", UUID.randomUUID().toString());
            clean.put("name", uniqueCopyName(clean.optString("name"),
                    takenNames(context)));
            JSONArray items = clean.optJSONArray("items");
            for (int i = 0; i < items.length(); i++) {
                items.getJSONObject(i)
                        .put("id", UUID.randomUUID().toString());
            }
            return clean;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- export / import (JSON) ----------

    /**
     * Shareable JSON for the given templates. Ids are stripped:
     * whoever imports gets fresh ones, so the file can be shared
     * and re-imported anywhere without collisions. Returns ""
     * when nothing usable was passed in.
     */
    static String exportJson(List<JSONObject> templates) {
        try {
            JSONArray out = new JSONArray();
            if (templates != null) {
                for (JSONObject template : templates) {
                    JSONObject clean = normalise(template);
                    if (clean == null) continue;
                    clean.remove("id");
                    JSONArray items = clean.optJSONArray("items");
                    for (int i = 0; i < items.length(); i++) {
                        items.getJSONObject(i).remove("id");
                    }
                    out.put(clean);
                }
            }
            if (out.length() == 0) return "";
            JSONObject envelope = new JSONObject();
            envelope.put("sitecam_form_templates", 1);
            envelope.put("exported_at",
                    System.currentTimeMillis() / 1000);
            envelope.put("templates", out);
            return envelope.toString(2);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Import templates from exported JSON. Accepts the export
     * envelope, a bare array of templates, or one template
     * object (hand-written files included). Every imported
     * template gets a fresh id and fresh item ids and a
     * non-clashing name ("… (imported)", then numbered), so an
     * import never overwrites or shadows anything. The whole
     * batch is written once; unusable entries are reported, not
     * silently dropped. Returns
     * {imported, skipped, names:[...], errors:[...]}.
     */
    static JSONObject importJson(Context context, String text) {
        JSONObject result = new JSONObject();
        JSONArray names = new JSONArray();
        JSONArray errors = new JSONArray();
        int imported = 0;
        int skipped = 0;
        try {
            result.put("names", names);
            result.put("errors", errors);
            if (text == null || text.trim().isEmpty()) {
                errors.put("Nothing to import — the file or "
                        + "pasted text was empty.");
                result.put("imported", 0);
                result.put("skipped", 0);
                return result;
            }
            if (text.length() > MAX_IMPORT_CHARS) {
                errors.put("That file is too large to be a "
                        + "template export (over 1 MB).");
                result.put("imported", 0);
                result.put("skipped", 0);
                return result;
            }
            JSONArray incoming = null;
            String trimmed = text.trim();
            try {
                if (trimmed.startsWith("[")) {
                    incoming = new JSONArray(trimmed);
                } else {
                    JSONObject object = new JSONObject(trimmed);
                    incoming = object.optJSONArray("templates");
                    if (incoming == null
                            && object.has("name")
                            && object.has("items")) {
                        incoming = new JSONArray().put(object);
                    }
                }
            } catch (Exception parseError) {
                errors.put("That is not valid template JSON. "
                        + "Export a template from SiteCam and "
                        + "import that file instead.");
            }
            if (incoming == null) {
                if (errors.length() == 0) {
                    errors.put("No templates found in that JSON.");
                }
                result.put("imported", 0);
                result.put("skipped", 0);
                return result;
            }
            synchronized (LOCK) {
                JSONArray stored = loadCustom(context);
                // Keep only usable stored entries, normalised,
                // so the rewrite also repairs a damaged file.
                JSONArray kept = new JSONArray();
                java.util.Set<String> storedIds =
                        new java.util.HashSet<>();
                for (int i = 0; i < stored.length(); i++) {
                    JSONObject clean = normalise(
                            stored.optJSONObject(i));
                    if (clean != null
                            && storedIds.add(clean.optString("id"))) {
                        kept.put(clean);
                    }
                }
                java.util.Set<String> taken = takenNames(context);
                int considered = Math.min(incoming.length(),
                        MAX_IMPORT_TEMPLATES);
                if (incoming.length() > considered) {
                    skipped += incoming.length() - considered;
                    errors.put("Only the first "
                            + MAX_IMPORT_TEMPLATES
                            + " templates in one import are "
                            + "taken; the rest were skipped.");
                }
                for (int i = 0; i < considered; i++) {
                    JSONObject clean = normalise(
                            incoming.optJSONObject(i));
                    if (clean == null) {
                        skipped++;
                        errors.put("Template " + (i + 1)
                                + " was skipped: it needs a name "
                                + "and at least one item with a "
                                + "label.");
                        continue;
                    }
                    if (kept.length() >= MAX_CUSTOM_TEMPLATES) {
                        skipped++;
                        errors.put("\u201c"
                                + clean.optString("name")
                                + "\u201d was skipped: you already "
                                + "have " + MAX_CUSTOM_TEMPLATES
                                + " saved templates (the limit). "
                                + "Delete some and import again.");
                        continue;
                    }
                    clean.put("id", UUID.randomUUID().toString());
                    JSONArray items = clean.optJSONArray("items");
                    for (int j = 0; j < items.length(); j++) {
                        items.getJSONObject(j).put("id",
                                UUID.randomUUID().toString());
                    }
                    String name = clean.optString("name");
                    if (taken.contains(name.toLowerCase(
                            java.util.Locale.US))) {
                        String renamed = uniqueImportedName(name,
                                taken);
                        clean.put("name", renamed);
                        name = renamed;
                    }
                    taken.add(name.toLowerCase(java.util.Locale.US));
                    kept.put(clean);
                    names.put(name);
                    imported++;
                }
                if (imported > 0) {
                    ProjectStore.writeText(customFile(context),
                            kept.toString(2));
                }
            }
        } catch (Exception e) {
            try {
                errors.put("Import failed: " + e.getMessage());
            } catch (Exception ignored) {
            }
        }
        try {
            result.put("imported", imported);
            result.put("skipped", skipped);
        } catch (Exception ignored) {
        }
        return result;
    }

    /** "Name (imported)", "Name (imported 2)", … not taken. */
    private static String uniqueImportedName(String base,
            java.util.Set<String> takenLower) {
        for (int n = 1; n < 10_000; n++) {
            String suffix = n == 1 ? " (imported)"
                    : " (imported " + n + ")";
            String stem = base.length() + suffix.length()
                    > MAX_NAME_CHARS
                    ? base.substring(0, MAX_NAME_CHARS
                            - suffix.length()).trim() : base;
            String candidate = stem + suffix;
            if (!takenLower.contains(candidate
                    .toLowerCase(java.util.Locale.US))) {
                return candidate;
            }
        }
        return base + " (imported "
                + UUID.randomUUID().toString().substring(0, 8) + ")";
    }

    /** Instantiate a template as a form on a project. */
    static JSONObject instantiate(JSONObject template) throws Exception {
        JSONObject form = new JSONObject();
        form.put("id", UUID.randomUUID().toString());
        String formName = capText(template.optString("name"),
                MAX_NAME_CHARS);
        form.put("name", formName.isEmpty() ? "Form" : formName);
        form.put("template_name", form.optString("name"));
        form.put("created_at", System.currentTimeMillis() / 1000);
        JSONArray items = new JSONArray();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        JSONArray defs = template.optJSONArray("items");
        if (defs != null) {
            for (int i = 0; i < defs.length()
                    && items.length() < MAX_ITEMS; i++) {
                JSONObject def = defs.optJSONObject(i);
                if (def == null) continue;
                String label = capText(def.optString("label"),
                        MAX_LABEL_CHARS);
                if (label.isEmpty()) continue;
                String itemId = def.optString("id").trim();
                if (itemId.isEmpty() || !seenIds.add(itemId)) {
                    // Empty/duplicate ids attach photos and answers
                    // to the wrong item.
                    itemId = UUID.randomUUID().toString();
                    seenIds.add(itemId);
                }
                JSONObject item = new JSONObject();
                item.put("id", itemId);
                item.put("label", label);
                item.put("kind", normaliseKind(def.optString("kind")));
                item.put("required", def.optBoolean("required"));
                item.put("required_photo", def.optBoolean("required_photo"));
                item.put("done", false);
                item.put("done_at", JSONObject.NULL);
                item.put("value", "");
                item.put("photo_capture_id", "");
                items.put(item);
            }
        }
        form.put("items", items);
        return form;
    }

    /** A form instance back into a reusable template definition. */
    static JSONObject asTemplate(JSONObject form, String name) throws Exception {
        JSONObject template = new JSONObject();
        template.put("id", UUID.randomUUID().toString());
        template.put("name", capText(name, MAX_NAME_CHARS));
        JSONArray items = new JSONArray();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        JSONArray formItems = form.optJSONArray("items");
        if (formItems != null) {
            for (int i = 0; i < formItems.length()
                    && items.length() < MAX_ITEMS; i++) {
                JSONObject item = formItems.optJSONObject(i);
                if (item == null) continue;
                String label = capText(item.optString("label"),
                        MAX_LABEL_CHARS);
                if (label.isEmpty()) continue;
                String itemId = item.optString("id").trim();
                if (itemId.isEmpty() || !seenIds.add(itemId)) {
                    itemId = UUID.randomUUID().toString();
                    seenIds.add(itemId);
                }
                JSONObject def = new JSONObject();
                def.put("id", itemId);
                def.put("label", label);
                def.put("kind", normaliseKind(item.optString("kind")));
                def.put("required", item.optBoolean("required"));
                def.put("required_photo", item.optBoolean("required_photo"));
                items.put(def);
            }
        }
        template.put("items", items);
        return template;
    }
}
