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
        options.put("branding",
                BrandingSettings.load(context).toJson(context, true));
        String html = Native.reportHtmlOptions(project.toString(),
                options.toString());
        // Rewrite capture references to <date>/<file> server paths
        // and make sure those files are on the server.
        File dir = ProjectStore.projectDir(context, projectId);
        JSONArray captures = project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null) continue;
                for (String field : new String[]{"markup_file", "scan_file",
                        "stamped_file", "thumbnail_file", "file_name",
                        "voice_file"}) {
                    String name = c.optString(field);
                    if (name.trim().isEmpty()) continue;
                    String key = Native.uploadKey(projectName,
                            c.optLong("taken_at"), name);
                    String relative = key.substring(
                            key.indexOf('/') + 1);
                    html = html.replace("src=\"" + name + "\"",
                            "src=\"" + relative + "\"");
                    File local = new File(dir, name);
                    if (local.exists() && !UploadQueue.isDone(
                            context, projectId, name)) {
                        Uploader.putKey(settings, key, local);
                    }
                }
            }
        }
        JSONArray signoffs = project.optJSONArray("signoffs");
        if (signoffs != null) {
            for (int i = 0; i < signoffs.length(); i++) {
                JSONObject s = signoffs.optJSONObject(i);
                if (s == null) continue;
                String name = s.optString("signature_file");
                if (name.isEmpty()) continue;
                String key = Native.uploadKey(projectName,
                        s.optLong("signed_at"), name);
                html = html.replace("src=\"" + name + "\"",
                        "src=\"" + key.substring(key.indexOf('/') + 1)
                                + "\"");
                File local = new File(dir, name);
                if (local.exists()) Uploader.putKey(settings, key, local);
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
        if (!UploadQueue.isDone(context, projectId, display.getName())) {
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
        File file = new File(ProjectStore.projectDir(context, projectId),
                fileName);
        if (!file.exists()) {
            throw new Exception("Generate the report first.");
        }
        String key = SyncEngine.projectSegment(project.optString("name"))
                + "/" + fileName;
        Uploader.putKey(settings, key, file);
        ActivityLog.log(context, projectId, "share",
                "Shared a link to " + fileName, "");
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
