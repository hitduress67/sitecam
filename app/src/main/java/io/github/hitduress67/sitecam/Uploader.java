package io.github.hitduress67.sitecam;

import android.net.Uri;
import android.util.Base64;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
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
        // Streaming (1.0.0): SigV4 needs the payload hash before
        // signing, so hash the file in chunks first, then stream the
        // body — very large videos never sit in memory.
        String payloadHash;
        try {
            payloadHash = ProjectStore.sha256File(file);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Could not read " + file.getName()
                    + " for upload: " + friendly(e));
        }
        String path = "/" + encodeSegment(settings.bucket) + "/" + encodePath(key);
        HttpURLConnection conn = open(settings.endpoint + path, "PUT");
        signS3(settings, conn, "PUT", path, payloadHash);
        streamFile(conn, file);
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

    /** User-readable reason for a network failure (1.0.0). */
    static String friendly(Exception e) {
        if (e instanceof java.net.UnknownHostException) {
            return "server name could not be resolved — check the "
                    + "endpoint address and your connection";
        }
        if (e instanceof java.net.ConnectException) {
            return "connection refused — is the server running and "
                    + "the port right?";
        }
        if (e instanceof java.net.SocketTimeoutException) {
            return "server did not answer in time — it will retry";
        }
        if (e instanceof javax.net.ssl.SSLException) {
            return "TLS/certificate problem — check the endpoint is "
                    + "https with a valid certificate";
        }
        if (e instanceof java.io.FileNotFoundException) {
            return "file missing on this phone";
        }
        String message = e.getMessage();
        if (message == null || message.isEmpty()) {
            message = e.getClass().getSimpleName();
        }
        return message;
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
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    // ---------- two-way sync transport (0.5.0) ----------
    // Same rule as uploads: only the user's configured endpoint is
    // ever contacted, credentials only in Authorization headers.

    /** PUT one file to an explicit server key (sync/share paths). */
    static void putKey(ServerSettings settings, String key, File file)
            throws IOException {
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

    /** PUT bytes to an explicit server key via a temp staging file. */
    static void putBytes(ServerSettings settings, String key, byte[] bytes,
                         java.io.File stagingDir) throws IOException {
        String base = key.substring(key.lastIndexOf('/') + 1);
        if (base.isEmpty()) base = "upload.bin";
        java.io.File staging = new java.io.File(stagingDir,
                "sync-staging-" + Math.abs(key.hashCode()) + "-" + base);
        try (FileOutputStream out = new FileOutputStream(staging)) {
            out.write(bytes);
        }
        try {
            // putKey names content type from the file; the key is what
            // the server stores, so staging name does not leak.
            putKey(settings, key, staging);
        } finally {
            staging.delete();
        }
    }

    /**
     * GET a server key's bytes, or null when the server says it does
     * not exist (404). HTTPS-PUT endpoints are write-only by design,
     * so sync download is WebDAV/S3 only and says so.
     */
    static byte[] getBytes(ServerSettings settings, String key)
            throws IOException {
        HttpURLConnection conn = openGet(settings, key);
        int code = conn.getResponseCode();
        if (code == 404) {
            conn.disconnect();
            return null;
        }
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new IOException("Download failed: HTTP " + code
                    + authHint(code));
        }
        try (InputStream in = conn.getInputStream();
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toByteArray();
        } finally {
            conn.disconnect();
        }
    }

    /** Download a server key straight to a file. False on 404. */
    static boolean downloadToFile(ServerSettings settings, String key,
                                  File target) throws IOException {
        HttpURLConnection conn = openGet(settings, key);
        int code = conn.getResponseCode();
        if (code == 404) {
            conn.disconnect();
            return false;
        }
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new IOException("Download failed: HTTP " + code
                    + authHint(code));
        }
        File partial = new File(target.getParentFile(),
                target.getName() + ".part");
        try (InputStream in = conn.getInputStream();
             FileOutputStream out = new FileOutputStream(partial)) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
        } finally {
            conn.disconnect();
        }
        if (target.exists()) target.delete();
        if (!partial.renameTo(target)) {
            partial.delete();
            throw new IOException("Could not save downloaded file "
                    + target.getName());
        }
        return true;
    }

    private static HttpURLConnection openGet(ServerSettings settings,
                                             String key) throws IOException {
        switch (settings.type) {
            case ServerSettings.TYPE_S3: {
                String path = "/" + encodeSegment(settings.bucket)
                        + "/" + encodePath(key);
                HttpURLConnection conn = open(settings.endpoint + path, "GET");
                signS3(settings, conn, "GET", path,
                        Native.sha256Hex(new byte[0]));
                return conn;
            }
            case ServerSettings.TYPE_HTTPS:
                throw new IOException("HTTPS PUT endpoints are write-only, "
                        + "so two-way sync needs WebDAV or S3. Uploads "
                        + "and share links still work.");
            default: {
                HttpURLConnection conn = open(
                        settings.endpoint + "/" + encodePath(key), "GET");
                basicAuth(settings, conn);
                return conn;
            }
        }
    }

    /**
     * List a server folder/prefix. Returns RemoteEntry JSON (parsed
     * in the Rust core). WebDAV: PROPFIND with the given depth
     * ("1" or "infinity"). S3: ListObjectsV2 signed GET, with
     * delimiter when {@code delimiter} is true.
     */
    static org.json.JSONArray list(ServerSettings settings, String prefix,
                                   boolean delimiter) throws Exception {
        String xml;
        switch (settings.type) {
            case ServerSettings.TYPE_S3: {
                StringBuilder query = new StringBuilder("list-type=2");
                if (delimiter) query.append("&delimiter=%2F");
                if (prefix != null && !prefix.isEmpty()) {
                    query.append("&prefix=").append(
                            encodeQueryValue(prefix));
                }
                // Canonical query: parameters sorted by name, values
                // percent-encoded (delimiter, list-type, prefix).
                String canonical = canonicalQuery(query.toString());
                String path = "/" + encodeSegment(settings.bucket);
                HttpURLConnection conn = open(
                        settings.endpoint + path + "?" + canonical, "GET");
                signS3Query(settings, conn, "GET", path, canonical,
                        Native.sha256Hex(new byte[0]));
                xml = readResponse(conn, "S3 list");
                return new org.json.JSONArray(Native.s3ListingJson(xml));
            }
            case ServerSettings.TYPE_HTTPS:
                throw new IOException("HTTPS PUT endpoints cannot be "
                        + "listed, so two-way sync needs WebDAV or S3.");
            default: {
                String path = prefix == null || prefix.isEmpty()
                        ? "" : "/" + encodePath(prefix);
                HttpURLConnection conn = open(
                        settings.endpoint + path, "PROPFIND");
                conn.setRequestProperty("Depth",
                        delimiter ? "1" : "infinity");
                conn.setRequestProperty("Content-Type",
                        "application/xml; charset=utf-8");
                basicAuth(settings, conn);
                xml = readResponse(conn, "WebDAV PROPFIND");
                return new org.json.JSONArray(
                        Native.webdavListingJson(xml));
            }
        }
    }

    private static String readResponse(HttpURLConnection conn, String what)
            throws IOException {
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            throw new IOException(what + " failed: HTTP " + code
                    + authHint(code));
        }
        try (InputStream in = conn.getInputStream();
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toString(StandardCharsets.UTF_8.name());
        } finally {
            conn.disconnect();
        }
    }

    /** Sort query parameters by name for SigV4 canonicalisation. */
    private static String canonicalQuery(String query) {
        String[] pairs = query.split("&");
        java.util.Arrays.sort(pairs);
        return String.join("&", pairs);
    }

    private static String encodeQueryValue(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                out.append(c);
            } else {
                out.append(String.format("%%%02X", b & 0xFF));
            }
        }
        return out.toString();
    }

    private static void signS3Query(ServerSettings settings,
            HttpURLConnection conn, String method, String path,
            String canonicalQuery, String payloadHash) {
        URL url = conn.getURL();
        String host = url.getHost()
                + (url.getPort() >= 0 ? ":" + url.getPort() : "");
        SimpleDateFormat amzFormat = new SimpleDateFormat(
                "yyyyMMdd'T'HHmmss'Z'", Locale.US);
        amzFormat.setTimeZone(TimeZone.getTimeZone("UTC"));
        String amzDate = amzFormat.format(new Date());
        String date = amzDate.substring(0, 8);
        conn.setRequestProperty("x-amz-date", amzDate);
        conn.setRequestProperty("x-amz-content-sha256", payloadHash);
        conn.setRequestProperty("Authorization",
                Native.sigv4AuthorizationQuery(method, host, path,
                        canonicalQuery, settings.region,
                        settings.username, settings.secret, payloadHash,
                        amzDate, date));
    }
}
