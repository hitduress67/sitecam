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

    /** Append a template (assigning an id if it has none). */
    static boolean saveCustom(Context context, JSONObject template) {
        try {
            if (template.optString("id").trim().isEmpty()) {
                template.put("id", UUID.randomUUID().toString());
            }
            JSONArray all = loadCustom(context);
            all.put(template);
            ProjectStore.writeText(customFile(context), all.toString(2));
            return true;
        } catch (Exception e) {
            return false;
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
        JSONArray defs = template.optJSONArray("items");
        if (defs != null) {
            for (int i = 0; i < defs.length(); i++) {
                JSONObject def = defs.optJSONObject(i);
                if (def == null) continue;
                JSONObject item = new JSONObject();
                item.put("id", def.optString("id", UUID.randomUUID().toString()));
                item.put("label", def.optString("label"));
                item.put("kind", def.optString("kind", "check"));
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
        template.put("name", name);
        JSONArray items = new JSONArray();
        JSONArray formItems = form.optJSONArray("items");
        if (formItems != null) {
            for (int i = 0; i < formItems.length(); i++) {
                JSONObject item = formItems.optJSONObject(i);
                if (item == null) continue;
                JSONObject def = new JSONObject();
                def.put("id", item.optString("id"));
                def.put("label", item.optString("label"));
                def.put("kind", item.optString("kind", "check"));
                def.put("required", item.optBoolean("required"));
                def.put("required_photo", item.optBoolean("required_photo"));
                items.put(def);
            }
        }
        template.put("items", items);
        return template;
    }
}
