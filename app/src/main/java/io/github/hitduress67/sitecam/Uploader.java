package io.github.hitduress67.sitecam;

import android.net.Uri;
import android.util.Base64;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Upload transport over HttpURLConnection — no extra dependencies.
 * Talks only to the endpoint the user configured. Server layout is
 * {@code <Project>/<YYYY-MM-DD>/<file>} (see Native.uploadKey).
 * Secrets are sent only in Authorization headers to that endpoint and
 * are never logged or included in error messages.
 */
final class Uploader {
    private Uploader() {}

    /** Upload one file. Throws IOException with a user-readable reason. */
    static void upload(ServerSettings settings, String projectName,
                       long takenAt, File file) throws IOException {
        String key = Native.uploadKey(projectName, takenAt, file.getName());
        switch (settings.type) {
            case ServerSettings.TYPE_S3:
                putS3(settings, key, file);
                break;
            case ServerSettings.TYPE_HTTPS:
                putHttps(settings, key, file);
                break;
            default:
                putWebDav(settings, key, file);
                break;
        }
    }

    /** Probe the configured server. Returns a user-readable result. */
    static String testConnection(ServerSettings settings) {
        if (!settings.isConfigured()) {
            return "Fill in the endpoint and credentials first.";
        }
        try {
            switch (settings.type) {
                case ServerSettings.TYPE_S3: {
                    // Signed HEAD on the bucket.
                    String path = "/" + encodePath(settings.bucket);
                    HttpURLConnection conn = open(settings.endpoint + path, "HEAD");
                    signS3(settings, conn, "HEAD", path,
                            Native.sha256Hex(new byte[0]));
                    int code = conn.getResponseCode();
                    conn.disconnect();
                    if (code == 200) return "Connected — bucket reachable.";
                    if (code == 403) return "Server reached, but access denied (403). "
                            + "Check the access key, secret and bucket permissions.";
                    if (code == 404) return "Server reached, but bucket not found (404).";
                    return "Server answered HTTP " + code + ".";
                }
                case ServerSettings.TYPE_HTTPS: {
                    HttpURLConnection conn = open(settings.endpoint, "HEAD");
                    conn.setRequestProperty("Authorization", "Bearer " + settings.secret);
                    int code = conn.getResponseCode();
                    conn.disconnect();
                    if (code == 401 || code == 403) {
                        return "Server reached, but the token was rejected (" + code + ").";
                    }
                    return "Server reachable (HTTP " + code + "). "
                            + "Uploads will PUT to " + settings.endpoint + "/<project>/<date>/<file>.";
                }
                default: {
                    HttpURLConnection conn = open(settings.endpoint, "PROPFIND");
                    conn.setRequestProperty("Depth", "0");
                    basicAuth(settings, conn);
                    int code = conn.getResponseCode();
                    conn.disconnect();
                    if (code == 207 || code == 200) return "Connected — WebDAV folder reachable.";
                    if (code == 401 || code == 403) {
                        return "Server reached, but login failed (" + code + "). "
                                + "Check username and password.";
                    }
                    return "Server answered HTTP " + code + " to PROPFIND — "
                            + "is this a WebDAV endpoint?";
                }
            }
        } catch (Exception e) {
            return "Could not reach server: " + friendly(e);
        }
    }

    // ---------- WebDAV ----------

    private static void putWebDav(ServerSettings settings, String key, File file)
            throws IOException {
        String[] segments = key.split("/");
        // MKCOL each parent folder; 405 means it already exists.
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < segments.length - 1; i++) {
            path.append('/').append(encodeSegment(segments[i]));
            HttpURLConnection conn = open(settings.endpoint + path, "MKCOL");
            basicAuth(settings, conn);
            int code = conn.getResponseCode();
            conn.disconnect();
            if (code != 201 && code != 204 && code != 405 && code != 301) {
                throw new IOException("WebDAV MKCOL " + path + " failed: HTTP " + code
                        + authHint(code));
            }
        }
        HttpURLConnection conn = open(
                settings.endpoint + "/" + encodePath(key), "PUT");
        basicAuth(settings, conn);
        streamFile(conn, file);
        expectSuccess(conn, "WebDAV PUT");
    }

    private static void basicAuth(ServerSettings settings, HttpURLConnection conn) {
        String credentials = settings.username + ":" + settings.secret;
        conn.setRequestProperty("Authorization", "Basic " + Base64.encodeToString(
                credentials.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
    }

    // ---------- Generic HTTPS PUT + bearer ----------

    private static void putHttps(ServerSettings settings, String key, File file)
            throws IOException {
        HttpURLConnection conn = open(
                settings.endpoint + "/" + encodePath(key), "PUT");
        conn.setRequestProperty("Authorization", "Bearer " + settings.secret);
        streamFile(conn, file);
        expectSuccess(conn, "HTTPS PUT");
    }

    // ---------- S3-compatible (SigV4, path-style) ----------

    private static void putS3(ServerSettings settings, String key, File file)
            throws IOException {
        byte[] bytes = readAll(file);
        String payloadHash = Native.sha256Hex(bytes);
        String path = "/" + encodeSegment(settings.bucket) + "/" + encodePath(key);
        HttpURLConnection conn = open(settings.endpoint + path, "PUT");
        signS3(settings, conn, "PUT", path, payloadHash);
        conn.setRequestProperty("Content-Type", contentType(file.getName()));
        conn.setFixedLengthStreamingMode(bytes.length);
        conn.setDoOutput(true);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(bytes);
        }
        expectSuccess(conn, "S3 PUT");
    }

    private static void signS3(ServerSettings settings, HttpURLConnection conn,
                               String method, String path, String payloadHash) {
        URL url = conn.getURL();
        String host = url.getHost()
                + (url.getPort() >= 0 ? ":" + url.getPort() : "");
        SimpleDateFormat amzFormat = new SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US);
        amzFormat.setTimeZone(TimeZone.getTimeZone("UTC"));
        String amzDate = amzFormat.format(new Date());
        String date = amzDate.substring(0, 8);
        conn.setRequestProperty("x-amz-date", amzDate);
        conn.setRequestProperty("x-amz-content-sha256", payloadHash);
        conn.setRequestProperty("Authorization", Native.sigv4Authorization(
                method, host, path, settings.region,
                settings.username, settings.secret, payloadHash, amzDate, date));
    }

    // ---------- helpers ----------

    private static HttpURLConnection open(String url, String method) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(false);
        return conn;
    }

    private static void streamFile(HttpURLConnection conn, File file) throws IOException {
        conn.setRequestProperty("Content-Type", contentType(file.getName()));
        conn.setFixedLengthStreamingMode(file.length());
        conn.setDoOutput(true);
        try (FileInputStream in = new FileInputStream(file);
             OutputStream out = conn.getOutputStream()) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
        }
    }

    private static void expectSuccess(HttpURLConnection conn, String what)
            throws IOException {
        int code = conn.getResponseCode();
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new IOException(what + " failed: HTTP " + code + authHint(code));
        }
    }

    private static String authHint(int code) {
        if (code == 401 || code == 403) return " — check credentials";
        if (code == 404) return " — check endpoint/bucket";
        if (code == 507) return " — server storage full";
        return "";
    }

    static String friendly(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isEmpty()) {
            message = e.getClass().getSimpleName();
        }
        return message;
    }

    private static byte[] readAll(File file) throws IOException {
        try {
            return ProjectStore.readBytes(file);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage());
        }
    }

    static String encodeSegment(String segment) {
        return Uri.encode(segment);
    }

    static String encodePath(String key) {
        String[] segments = key.split("/");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) out.append('/');
            out.append(encodeSegment(segments[i]));
        }
        return out.toString();
    }

    private static String contentType(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".html")) return "text/html";
        return "application/octet-stream";
    }
}
