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
 * filesDir/form_templates.json.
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
            default:
                return "check";
        }
    }

    private static String capText(String value, int maxChars) {
        String trimmed = value == null ? "" : value.trim();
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
                if (itemId.isEmpty() || !seenIds.add(itemId)) {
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
            out.put("id", id.isEmpty()
                    ? UUID.randomUUID().toString() : id);
            out.put("name", name);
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

    /** Built-in templates followed by custom ones. Duplicate
     *  ids (e.g. a restored custom file shadowing a built-in)
     *  appear once, built-in first; unusable custom entries
     *  (no name/items) are skipped rather than offered. */
    static List<JSONObject> all(Context context) {
        List<JSONObject> out = new ArrayList<>();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        try {
            JSONArray builtin = new JSONArray(Native.builtinTemplatesJson());
            for (int i = 0; i < builtin.length(); i++) {
                JSONObject t = builtin.optJSONObject(i);
                if (t != null && seenIds.add(t.optString("id"))) {
                    out.add(t);
                }
            }
        } catch (Exception ignored) {
            // Core templates unavailable; custom ones still work.
        }
        JSONArray custom = loadCustom(context);
        for (int i = 0; i < custom.length(); i++) {
            JSONObject t = custom.optJSONObject(i);
            if (t == null || t.optString("name").trim().isEmpty()) {
                continue;
            }
            JSONArray items = t.optJSONArray("items");
            if (items == null || items.length() == 0) continue;
            String id = t.optString("id");
            if (!id.isEmpty() && !seenIds.add(id)) continue;
            out.add(t);
        }
        return out;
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
