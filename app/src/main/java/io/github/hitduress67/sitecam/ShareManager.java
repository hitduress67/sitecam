package io.github.hitduress67.sitecam;

import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;

/**
 * Client updates and share links (0.5.0), the own-server equivalent
 * of cloud share links: the file is uploaded to the user's server
 * and the link is simply its URL there, shared through the Android
 * share sheet. Whether the link opens for the recipient depends
 * entirely on how the user has configured their server (public
 * folder, share link, login) — SiteCam cannot make a private
 * server public, and every share flow says so.
 */
final class ShareManager {
    private ShareManager() {}

    static final String HONESTY =
            "This link points at your own server. It will only open "
                    + "for the recipient if your server lets them in "
                    + "(public/shared folder or their own login) — "
                    + "SiteCam has no cloud to host it for you.";

    private static ServerSettings requireServer(Context context)
            throws Exception {
        ServerSettings settings = ServerSettings.load(context);
        if (!settings.isConfigured()) {
            throw new Exception("Configure your server first "
                    + "(Server settings) — share links point at it.");
        }
        return settings;
    }

    private static String url(ServerSettings settings, String key) {
        return Native.serverFileUrl(settings.type, settings.endpoint,
                settings.bucket, key);
    }

    /**
     * Generate the client-update page (client report template with
     * comments, branded), upload it and the capture files it
     * references to <Project>/ on the server, and return its URL.
     * Image references are rewritten to the date folders the
     * captures already upload into, so the page renders in place.
     */
    static String clientUpdateLink(Context context, String projectId)
            throws Exception {
        ServerSettings settings = requireServer(context);
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        String projectName = project.optString("name");
        JSONObject options = new JSONObject();
        options.put("template", "client");
        // Client-facing: no voice notes or transcripts
        // (include_transcripts gates both in the core).
        options.put("include_transcripts", false);
        options.put("branding",
                BrandingSettings.load(context).toJson(context, true));
        String html = Native.reportHtmlOptions(project.toString(),
                options.toString());
        requireHtml(html, "client update");
        // Upload ONLY the files the page actually references
        // (display file per capture + signoff signatures).
        // Uploading every variant — originals, voice notes — put
        // unreferenced private files in a folder the user may
        // have made public for the client.
        File dir = ProjectStore.projectDir(context, projectId);
        java.util.Map<String, String> uploaded =
                new java.util.HashMap<>();
        JSONArray captures = project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null) continue;
                String displayName = displayName(c);
                if (displayName.isEmpty()
                        || uploaded.containsKey(displayName)) {
                    continue;
                }
                String key = Native.uploadKey(projectName,
                        c.optLong("taken_at"), displayName);
                String relative = key.substring(
                        key.indexOf('/') + 1);
                html = rewriteSrc(html, displayName, relative);
                uploaded.put(displayName, relative);
                File local = ProjectStore.childFile(dir, displayName);
                if (local.isFile() && !UploadQueue.isDoneCurrent(
                        context, projectId, displayName, local)) {
                    Uploader.putKey(settings, key, local);
                }
            }
        }
        JSONArray signoffs = project.optJSONArray("signoffs");
        if (signoffs != null) {
            for (int i = 0; i < signoffs.length(); i++) {
                JSONObject s = signoffs.optJSONObject(i);
                if (s == null) continue;
                String name = s.optString("signature_file");
                if (name.isEmpty() || uploaded.containsKey(name)) {
                    continue;
                }
                String key = Native.uploadKey(projectName,
                        s.optLong("signed_at"), name);
                html = rewriteSrc(html, name,
                        key.substring(key.indexOf('/') + 1));
                uploaded.put(name, key);
                File local = ProjectStore.childFile(dir, name);
                if (local.isFile()) {
                    Uploader.putKey(settings, key, local);
                }
            }
        }
        File page = new File(dir, "client-update.html");
        ProjectStore.writeText(page, html);
        String key = SyncEngine.projectSegment(projectName)
                + "/client-update.html";
        Uploader.putKey(settings, key, page);
        ActivityLog.log(context, projectId, "share",
                "Client update page uploaded to your server", "");
        return url(settings, key);
    }

    /** Display-file choice mirroring the Rust core. */
    private static String displayName(JSONObject capture) {
        for (String field : new String[]{"markup_file", "scan_file",
                "stamped_file"}) {
            String name = capture.optString(field);
            if (!name.trim().isEmpty()) return name;
        }
        if (!capture.optBoolean("original_removed")
                && !capture.optString("file_name").trim().isEmpty()) {
            return capture.optString("file_name");
        }
        return capture.optString("thumbnail_file");
    }

    /**
     * Rewrite src="name" to the date-folder path. Rust percent-
     * encodes src values, so match the encoded form too; the
     * replacement path is encoded segment by segment.
     */
    private static String rewriteSrc(String html, String name,
                                     String relative) {
        String encodedRelative = encodePath(relative);
        String out = html.replace("src=\"" + encodePath(name) + "\"",
                "src=\"" + encodedRelative + "\"");
        out = out.replace("src=\"" + name + "\"",
                "src=\"" + encodedRelative + "\"");
        return out;
    }

    private static String encodePath(String path) {
        StringBuilder out = new StringBuilder();
        for (String segment : path.split("/", -1)) {
            if (out.length() > 0) out.append('/');
            for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
                int c = b & 0xff;
                boolean unreserved = (c >= 'A' && c <= 'Z')
                        || (c >= 'a' && c <= 'z')
                        || (c >= '0' && c <= '9')
                        || c == '-' || c == '.' || c == '_'
                        || c == '~';
                if (unreserved) {
                    out.append((char) c);
                } else {
                    out.append(String.format("%%%02X", c));
                }
            }
        }
        return out.toString();
    }

    /** Rust returns an HTML comment on failure, not a page. */
    static void requireHtml(String html, String what) throws Exception {
        if (html == null || html.startsWith("<!-- SiteCam:")) {
            throw new Exception("Could not generate the " + what
                    + ": " + (html == null ? "no output"
                            : html.replace("<!--", "")
                                    .replace("-->", "").trim()));
        }
    }

    /** Upload one capture's display file (if needed) and link to it. */
    static String captureLink(Context context, String projectId,
                              JSONObject capture) throws Exception {
        ServerSettings settings = requireServer(context);
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        File display = ProjectStore.displayFile(context, projectId, capture);
        if (!display.exists()) {
            throw new Exception("That capture file is not on this phone "
                    + "(original deleted after upload?). Sync the "
                    + "project to fetch it back first.");
        }
        String key = Native.uploadKey(project.optString("name"),
                capture.optLong("taken_at"), display.getName());
        if (!UploadQueue.isDoneCurrent(context, projectId,
                display.getName(), display)) {
            Uploader.putKey(settings, key, display);
        }
        ActivityLog.log(context, projectId, "share",
                "Shared a link to " + display.getName(),
                capture.optString("id"));
        return url(settings, key);
    }

    /** Upload a generated report/invoice file and link to it. */
    static String reportLink(Context context, String projectId,
                             String fileName) throws Exception {
        ServerSettings settings = requireServer(context);
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        File file = ProjectStore.childFile(
                ProjectStore.projectDir(context, projectId), fileName);
        if (!file.isFile()) {
            throw new Exception("Generate the report first.");
        }
        String key = SyncEngine.projectSegment(project.optString("name"))
                + "/" + file.getName();
        Uploader.putKey(settings, key, file);
        ActivityLog.log(context, projectId, "share",
                "Shared a link to " + file.getName(), "");
        return url(settings, key);
    }

    /** Link to the project folder on the server. */
    static String projectLink(Context context, String projectId)
            throws Exception {
        ServerSettings settings = requireServer(context);
        JSONObject project = ProjectStore.load(context, projectId);
        if (project == null) throw new Exception("Project not found.");
        return url(settings,
                SyncEngine.projectSegment(project.optString("name")) + "/");
    }

    /** Share-sheet intent carrying the link plus the honesty note. */
    static Intent shareIntent(String title, String link) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, title);
        send.putExtra(Intent.EXTRA_TEXT,
                title + "\n" + link + "\n\n" + HONESTY);
        return Intent.createChooser(send, title);
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
