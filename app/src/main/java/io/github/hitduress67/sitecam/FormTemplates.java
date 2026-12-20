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
    private static final int MAX_ITEMS = 200;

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

    /**
     * Save a template (assigning an id if it has none), replacing
     * any existing template with the same id instead of appending
     * duplicates on every save.
     */
    static boolean saveCustom(Context context, JSONObject template) {
        synchronized (LOCK) {
            try {
                if (template == null
                        || template.optString("name").trim().isEmpty()) {
                    return false;
                }
                JSONArray items = template.optJSONArray("items");
                if (items == null || items.length() == 0
                        || items.length() > MAX_ITEMS) {
                    return false;
                }
                if (template.optString("id").trim().isEmpty()) {
                    template.put("id", UUID.randomUUID().toString());
                }
                JSONArray all = loadCustom(context);
                JSONArray kept = new JSONArray();
                for (int i = 0; i < all.length(); i++) {
                    JSONObject existing = all.optJSONObject(i);
                    if (existing != null && !template.optString("id")
                            .equals(existing.optString("id"))) {
                        kept.put(existing);
                    }
                }
                if (kept.length() >= MAX_CUSTOM_TEMPLATES) return false;
                kept.put(template);
                ProjectStore.writeText(customFile(context),
                        kept.toString(2));
                return true;
            } catch (Exception e) {
                return false;
            }
        }
    }

    /** Built-in templates followed by custom ones. */
    static List<JSONObject> all(Context context) {
        List<JSONObject> out = new ArrayList<>();
        try {
            JSONArray builtin = new JSONArray(Native.builtinTemplatesJson());
            for (int i = 0; i < builtin.length(); i++) {
                JSONObject t = builtin.optJSONObject(i);
                if (t != null) out.add(t);
            }
        } catch (Exception ignored) {
            // Core templates unavailable; custom ones still work.
        }
        JSONArray custom = loadCustom(context);
        for (int i = 0; i < custom.length(); i++) {
            JSONObject t = custom.optJSONObject(i);
            if (t != null) out.add(t);
        }
        return out;
    }

    /** Instantiate a template as a form on a project. */
    static JSONObject instantiate(JSONObject template) throws Exception {
        JSONObject form = new JSONObject();
        form.put("id", UUID.randomUUID().toString());
        form.put("name", template.optString("name"));
        form.put("template_name", template.optString("name"));
        form.put("created_at", System.currentTimeMillis() / 1000);
        JSONArray items = new JSONArray();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        JSONArray defs = template.optJSONArray("items");
        if (defs != null) {
            for (int i = 0; i < defs.length(); i++) {
                JSONObject def = defs.optJSONObject(i);
                if (def == null) continue;
                String label = def.optString("label").trim();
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
        template.put("name", name == null ? "" : name.trim());
        JSONArray items = new JSONArray();
        java.util.Set<String> seenIds = new java.util.HashSet<>();
        JSONArray formItems = form.optJSONArray("items");
        if (formItems != null) {
            for (int i = 0; i < formItems.length(); i++) {
                JSONObject item = formItems.optJSONObject(i);
                if (item == null) continue;
                String label = item.optString("label").trim();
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
