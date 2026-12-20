package io.github.hitduress67.sitecam;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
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
 * Talks only to the endpoint the user configured (redirects are
 * followed only to https, never downgraded). Server layout is
 * {@code <Project>/<YYYY-MM-DD>/<file>} (see Native.uploadKey).
 * Secrets are sent only in Authorization headers to that endpoint
 * and are never logged or included in error messages.
 */
final class Uploader {
    private Uploader() {}

    /**
     * WebDAV parent folders already MKCOL'd this process, keyed by
     * endpoint + path. Every upload used to re-MKCOL its project
     * and date folders — two extra round trips per file, so a
     * 1,000-capture backlog paid ~6,000 requests that changed
     * nothing. Bounded; a failed PUT evicts its parents so a
     * folder deleted server-side is recreated on the retry.
     */
    private static final java.util.Set<String> MKCOL_DONE =
            java.util.Collections.synchronizedSet(
                    new java.util.LinkedHashSet<String>() {
                        @Override
                        public boolean add(String key) {
                            if (size() >= 512) clear();
                            return super.add(key);
                        }
                    });

    private static final long MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024;
    private static final long MAX_LISTING_BYTES = 32L * 1024 * 1024;
    private static final int MAX_REDIRECTS = 5;

    /** HTTP failure with the status code and any Retry-After. */
    static final class HttpException extends IOException {
        final int code;
        final long retryAfterMs;

        HttpException(String message, int code, long retryAfterMs) {
            super(message);
            this.code = code;
            this.retryAfterMs = retryAfterMs;
        }
    }

    private static final class Response {
        final HttpURLConnection conn;
        final int code;

        Response(HttpURLConnection conn, int code) {
            this.conn = conn;
            this.code = code;
        }
    }

    /** Upload one file. Throws IOException with a user-readable reason. */
    static void upload(ServerSettings settings, String projectName,
                       long takenAt, File file) throws IOException {
        String key = Native.uploadKey(projectName, takenAt, file.getName());
        putKey(settings, key, file);
    }

    /**
     * Probe the configured server, including a real write: a tiny
     * test file is PUT and then deleted, because a server that
     * answers HEAD/PROPFIND can still refuse uploads (read-only
     * share, wrong bucket policy, full disk). Returns a
     * user-readable result.
     */
    static String testConnection(ServerSettings settings) {
        if (!settings.isConfigured()) {
            return "Fill in the endpoint and credentials first.";
        }
        File probe = null;
        try {
            probe = File.createTempFile("sitecam-test", ".txt");
            try (FileOutputStream out = new FileOutputStream(probe)) {
                out.write("SiteCam connection test — safe to delete.\n"
                        .getBytes(StandardCharsets.UTF_8));
            }
            String key = "sitecam-connection-test.txt";
            putKey(settings, key, probe);
            boolean removed = deleteKey(settings, key);
            String kind = ServerSettings.TYPE_S3.equals(settings.type)
                    ? "bucket" : "folder";
            return "Connected — test file written to your " + kind
                    + (removed ? " and removed again."
                            : ", but it could not be deleted; "
                                    + "remove sitecam-connection-test.txt "
                                    + "from the server when convenient.")
                    + (settings.usesPlainHttp()
                            ? " Warning: this endpoint is plain http, so "
                                    + "credentials and photos travel "
                                    + "unencrypted."
                            : "");
        } catch (HttpException e) {
            if (e.code == 401 || e.code == 403) {
                return "Server reached, but access was denied (HTTP "
                        + e.code + "). Check the credentials"
                        + (ServerSettings.TYPE_S3.equals(settings.type)
                                ? ", bucket name and bucket permissions."
                                : " and that this account may write there.");
            }
            if (e.code == 404) {
                return "Server reached, but the "
                        + (ServerSettings.TYPE_S3.equals(settings.type)
                                ? "bucket" : "folder")
                        + " was not found (HTTP 404). Check the endpoint"
                        + (ServerSettings.TYPE_S3.equals(settings.type)
                                ? " and bucket name." : " path.");
            }
            return "Server answered: " + e.getMessage();
        } catch (Exception e) {
            return "Could not reach server: " + friendly(e);
        } finally {
            if (probe != null) probe.delete();
        }
    }

    // ---------- request plumbing (redirects, auth, errors) ----------

    /**
     * One request with manual redirect handling. Auth is re-applied
     * per hop (S3 is re-signed for the new host/path, e.g. region
     * redirects); a redirect that downgrades https to http is
     * refused so credentials/photos never leak onto a plain
     * connection the user did not configure.
     */
    private static Response request(ServerSettings settings, String method,
                                    String url, File bodyFile,
                                    String payloadHash,
                                    String canonicalQuery)
            throws IOException {
        return request(settings, method, url, bodyFile, payloadHash,
                canonicalQuery, null);
    }

    private static Response request(ServerSettings settings, String method,
                                    String url, File bodyFile,
                                    String payloadHash,
                                    String canonicalQuery,
                                    java.util.Map<String, String> headers)
            throws IOException {
        String currentMethod = method;
        String currentUrl = url;
        File currentBody = bodyFile;
        URL origin = new URL(url);
        for (int hop = 0; ; hop++) {
            HttpURLConnection conn = open(currentUrl, currentMethod);
            if (headers != null) {
                for (java.util.Map.Entry<String, String> h
                        : headers.entrySet()) {
                    conn.setRequestProperty(h.getKey(), h.getValue());
                }
            }
            // Basic/Bearer secrets only go to the configured
            // origin (or its http->https upgrade): a redirect to
            // another host must not harvest them. SigV4 signatures
            // do not reveal the secret and S3 region redirects are
            // legitimate, so S3 re-signs per hop.
            if (ServerSettings.TYPE_S3.equals(settings.type)
                    || sameOrigin(origin, conn.getURL())) {
                applyAuth(settings, conn, currentMethod, payloadHash,
                        canonicalQuery);
            }
            if (currentBody != null) {
                streamFile(conn, currentBody);
            }
            int code = conn.getResponseCode();
            boolean redirect = code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308;
            String location = conn.getHeaderField("Location");
            if (!redirect || location == null || location.trim().isEmpty()) {
                return new Response(conn, code);
            }
            conn.disconnect();
            if (hop >= MAX_REDIRECTS) {
                throw new IOException("Server redirected too many times.");
            }
            URL next = new URL(conn.getURL(), location.trim());
            if ("https".equalsIgnoreCase(conn.getURL().getProtocol())
                    && !"https".equalsIgnoreCase(next.getProtocol())) {
                throw new IOException("Server tried to redirect from "
                        + "https to plain http — refusing, so your "
                        + "credentials and photos are not sent "
                        + "unencrypted. Fix the endpoint to the https "
                        + "address the server wants.");
            }
            if (code == 303 && !"HEAD".equals(currentMethod)) {
                currentMethod = "GET";
                currentBody = null;
            }
            currentUrl = next.toString();
        }
    }

    private static boolean sameOrigin(URL a, URL b) {
        if (!a.getHost().equalsIgnoreCase(b.getHost())) return false;
        int portA = a.getPort() >= 0 ? a.getPort() : a.getDefaultPort();
        int portB = b.getPort() >= 0 ? b.getPort() : b.getDefaultPort();
        if (a.getProtocol().equalsIgnoreCase(b.getProtocol())) {
            return portA == portB;
        }
        // http -> https upgrade on the same host (default ports).
        return "http".equalsIgnoreCase(a.getProtocol())
                && "https".equalsIgnoreCase(b.getProtocol())
                && portA == 80 && portB == 443;
    }

    private static void applyAuth(ServerSettings settings,
                                  HttpURLConnection conn, String method,
                                  String payloadHash, String canonicalQuery) {
        switch (settings.type) {
            case ServerSettings.TYPE_S3:
                signS3(settings, conn, method,
                        payloadHash == null
                                ? Native.sha256Hex(new byte[0]) : payloadHash,
                        canonicalQuery == null ? "" : canonicalQuery);
                break;
            case ServerSettings.TYPE_HTTPS:
                conn.setRequestProperty("Authorization",
                        "Bearer " + settings.secret);
                break;
            default:
                basicAuth(settings, conn);
                break;
        }
    }

    private static String urlForKey(ServerSettings settings, String key) {
        if (ServerSettings.TYPE_S3.equals(settings.type)) {
            return settings.endpoint + "/"
                    + encodeSegment(settings.bucket) + "/" + encodePath(key);
        }
        return settings.endpoint + "/" + encodePath(key);
    }

    private static void basicAuth(ServerSettings settings,
                                  HttpURLConnection conn) {
        String credentials = settings.username + ":" + settings.secret;
        conn.setRequestProperty("Authorization", "Basic "
                + Base64.encodeToString(
                        credentials.getBytes(StandardCharsets.UTF_8),
                        Base64.NO_WRAP));
    }

    // ---------- PUT / DELETE / GET ----------

    /** PUT one file to an explicit server key (sync/share paths). */
    static void putKey(ServerSettings settings, String key, File file)
            throws IOException {
        if (!file.isFile()) {
            throw new IOException("file missing on this phone: "
                    + file.getName());
        }
        if (ServerSettings.TYPE_WEBDAV.equals(settings.type)) {
            mkcolParents(settings, key);
        }
        String payloadHash = null;
        if (ServerSettings.TYPE_S3.equals(settings.type)) {
            try {
                payloadHash = ProjectStore.sha256File(file);
            } catch (Exception e) {
                throw new IOException("Could not read " + file.getName()
                        + " for upload: " + friendly(e));
            }
        }
        try {
            Response response = request(settings, "PUT",
                    urlForKey(settings, key), file, payloadHash, "");
            expectSuccess(response, what(settings) + " PUT", settings);
        } catch (IOException e) {
            if (ServerSettings.TYPE_WEBDAV.equals(settings.type)) {
                forgetMkcolParents(settings, key);
            }
            throw e;
        }
    }

    private static String what(ServerSettings settings) {
        if (ServerSettings.TYPE_S3.equals(settings.type)) return "S3";
        if (ServerSettings.TYPE_HTTPS.equals(settings.type)) return "HTTPS";
        return "WebDAV";
    }

    /**
     * MKCOL each parent folder. A failure here is not fatal by
     * itself (some servers refuse MKCOL on existing/write-only
     * folders yet accept the PUT), so the PUT is always attempted
     * and its result decides.
     */
    private static void mkcolParents(ServerSettings settings, String key) {
        String[] segments = key.split("/");
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < segments.length - 1; i++) {
            if (segments[i].isEmpty()) continue;
            path.append('/').append(encodeSegment(segments[i]));
            String cacheKey = settings.endpoint + path;
            if (MKCOL_DONE.contains(cacheKey)) continue;
            try {
                Response response = request(settings, "MKCOL",
                        settings.endpoint + path, null, null, "");
                response.conn.disconnect();
                // Only remember a folder the server accepted (2xx)
                // or already had (405 on most WebDAV servers, 301
                // on some). A refusal is retried next upload, as
                // before — the PUT below surfaces the real error.
                if ((response.code >= 200 && response.code < 300)
                        || response.code == 405
                        || response.code == 301) {
                    MKCOL_DONE.add(cacheKey);
                }
            } catch (Exception ignored) {
                // The PUT below surfaces the real error.
                return;
            }
        }
    }

    private static void forgetMkcolParents(ServerSettings settings,
                                           String key) {
        String[] segments = key.split("/");
        StringBuilder path = new StringBuilder();
        for (int i = 0; i < segments.length - 1; i++) {
            if (segments[i].isEmpty()) continue;
            path.append('/').append(encodeSegment(segments[i]));
            MKCOL_DONE.remove(settings.endpoint + path);
        }
    }

    /** DELETE a server key. True when gone (or already absent). */
    static boolean deleteKey(ServerSettings settings, String key) {
        try {
            Response response = request(settings, "DELETE",
                    urlForKey(settings, key), null, null, "");
            int code = response.code;
            response.conn.disconnect();
            return (code >= 200 && code < 300) || code == 404;
        } catch (Exception e) {
            return false;
        }
    }

    /** PUT bytes to an explicit server key via a temp staging file. */
    static void putBytes(ServerSettings settings, String key, byte[] bytes,
                         File stagingDir) throws IOException {
        if (stagingDir != null) stagingDir.mkdirs();
        File staging = File.createTempFile("sync-staging-", ".tmp",
                stagingDir);
        // Keep the real extension so the Content-Type is right.
        String base = key.substring(key.lastIndexOf('/') + 1);
        int dot = base.lastIndexOf('.');
        File named = staging;
        if (dot > 0) {
            named = new File(staging.getParentFile(),
                    staging.getName() + base.substring(dot));
            if (!staging.renameTo(named)) named = staging;
        }
        try {
            try (FileOutputStream out = new FileOutputStream(named)) {
                out.write(bytes);
            }
            putKey(settings, key, named);
        } finally {
            named.delete();
            staging.delete();
        }
    }

    /**
     * GET a server key's bytes, or null when the server says it
     * does not exist (404). HTTPS-PUT endpoints are write-only by
     * design, so sync download is WebDAV/S3 only and says so.
     * Capped: a runaway/compromised server must not OOM the phone
     * with a "project.json" that is gigabytes.
     */
    static byte[] getBytes(ServerSettings settings, String key)
            throws IOException {
        Response response = openGet(settings, key);
        if (response.code == 404) {
            response.conn.disconnect();
            return null;
        }
        if (response.code < 200 || response.code >= 300) {
            throw httpError(response, "Download", settings);
        }
        try (InputStream in = response.conn.getInputStream();
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[65536];
            int n;
            long total = 0;
            while ((n = in.read(chunk)) > 0) {
                total += n;
                if (total > MAX_DOWNLOAD_BYTES) {
                    throw new IOException("Server file is larger than "
                            + Native.formatBytes(MAX_DOWNLOAD_BYTES)
                            + " — refusing to download it as a document.");
                }
                buf.write(chunk, 0, n);
            }
            return buf.toByteArray();
        } finally {
            response.conn.disconnect();
        }
    }

    /** Download a server key straight to a file. False on 404. */
    static boolean downloadToFile(ServerSettings settings, String key,
                                  File target) throws IOException {
        Response response = openGet(settings, key);
        if (response.code == 404) {
            response.conn.disconnect();
            return false;
        }
        if (response.code < 200 || response.code >= 300) {
            throw httpError(response, "Download", settings);
        }
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File partial = new File(parent, target.getName() + ".part-"
                + System.nanoTime());
        boolean done = false;
        try {
            long expected = response.conn.getContentLengthLong();
            long written = 0;
            try (InputStream in = response.conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(partial)) {
                byte[] chunk = new byte[65536];
                int n;
                while ((n = in.read(chunk)) > 0) {
                    out.write(chunk, 0, n);
                    written += n;
                }
                out.flush();
                try {
                    out.getFD().sync();
                } catch (Exception ignored) {
                }
            }
            if (expected >= 0 && written != expected) {
                throw new IOException("Download was truncated ("
                        + written + " of " + expected
                        + " bytes) — the local copy was left untouched.");
            }
            // Atomic replace: the old file survives until the new
            // one is complete on disk.
            try {
                ProjectStore.moveReplacing(partial, target);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e.getMessage(), e);
            }
            done = true;
            return true;
        } finally {
            response.conn.disconnect();
            if (!done) partial.delete();
        }
    }

    private static Response openGet(ServerSettings settings, String key)
            throws IOException {
        if (ServerSettings.TYPE_HTTPS.equals(settings.type)) {
            throw new IOException("HTTPS PUT endpoints are write-only, "
                    + "so two-way sync needs WebDAV or S3. Uploads "
                    + "and share links still work.");
        }
        return request(settings, "GET", urlForKey(settings, key),
                null, null, "");
    }

    // ---------- listing ----------

    /**
     * List a server folder/prefix. Returns RemoteEntry JSON (parsed
     * in the Rust core). WebDAV: PROPFIND with the given depth
     * ("1" or "infinity"). S3: ListObjectsV2 signed GET, following
     * continuation tokens so folders with more than 1000 objects
     * are not silently truncated.
     */
    static org.json.JSONArray list(ServerSettings settings, String prefix,
                                   boolean delimiter) throws Exception {
        if (ServerSettings.TYPE_HTTPS.equals(settings.type)) {
            throw new IOException("HTTPS PUT endpoints cannot be "
                    + "listed, so two-way sync needs WebDAV or S3.");
        }
        if (!ServerSettings.TYPE_S3.equals(settings.type)) {
            String path = prefix == null || prefix.isEmpty()
                    ? "" : "/" + encodePath(prefix);
            java.util.Map<String, String> headers =
                    new java.util.HashMap<>();
            headers.put("Depth", delimiter ? "1" : "infinity");
            headers.put("Content-Type", "application/xml; charset=utf-8");
            Response response = request(settings, "PROPFIND",
                    settings.endpoint + path, null, null, "", headers);
            String xml = readResponse(response, "WebDAV PROPFIND",
                    settings);
            return new org.json.JSONArray(Native.webdavListingJson(xml));
        }
        org.json.JSONArray all = new org.json.JSONArray();
        String token = null;
        for (int page = 0; page < 100; page++) {
            StringBuilder query = new StringBuilder("list-type=2");
            if (delimiter) query.append("&delimiter=%2F");
            if (prefix != null && !prefix.isEmpty()) {
                query.append("&prefix=").append(encodeQueryValue(prefix));
            }
            if (token != null) {
                query.append("&continuation-token=")
                        .append(encodeQueryValue(token));
            }
            String canonical = canonicalQuery(query.toString());
            String path = "/" + encodeSegment(settings.bucket);
            Response response = request(settings, "GET",
                    settings.endpoint + path + "?" + canonical,
                    null, null, canonical);
            String xml = readResponse(response, "S3 list", settings);
            org.json.JSONArray entries =
                    new org.json.JSONArray(Native.s3ListingJson(xml));
            for (int i = 0; i < entries.length(); i++) {
                all.put(entries.get(i));
            }
            if (!xml.contains("<IsTruncated>true</IsTruncated>")) break;
            token = xmlTag(xml, "NextContinuationToken");
            if (token == null || token.isEmpty()) break;
        }
        return all;
    }

    private static String xmlTag(String xml, String tag) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "<" + tag + ">([^<]*)</" + tag + ">").matcher(xml);
        if (!m.find()) return null;
        return m.group(1).replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'");
    }

    private static String readResponse(Response response, String what,
                                       ServerSettings settings)
            throws IOException {
        if (response.code < 200 || response.code >= 300) {
            throw httpError(response, what, settings);
        }
        try (InputStream in = response.conn.getInputStream();
             ByteArrayOutputStream buf = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[65536];
            int n;
            long total = 0;
            while ((n = in.read(chunk)) > 0) {
                total += n;
                if (total > MAX_LISTING_BYTES) {
                    throw new IOException(what + " response is "
                            + "unreasonably large — refusing it.");
                }
                buf.write(chunk, 0, n);
            }
            return buf.toString(StandardCharsets.UTF_8.name());
        } finally {
            response.conn.disconnect();
        }
    }

    /** Sort query parameters by name for SigV4 canonicalisation. */
    private static String canonicalQuery(String query) {
        String[] pairs = query.split("&");
        java.util.Arrays.sort(pairs, (a, b) -> {
            String an = a.split("=", 2)[0];
            String bn = b.split("=", 2)[0];
            int byName = an.compareTo(bn);
            return byName != 0 ? byName : a.compareTo(b);
        });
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
                out.append(String.format(Locale.US, "%%%02X", b & 0xFF));
            }
        }
        return out.toString();
    }

    // ---------- SigV4 ----------

    private static void signS3(ServerSettings settings,
                               HttpURLConnection conn, String method,
                               String payloadHash, String canonicalQuery) {
        URL url = conn.getURL();
        String host = url.getHost();
        if (host.contains(":")) host = "[" + host + "]"; // IPv6 literal
        if (url.getPort() >= 0) host += ":" + url.getPort();
        // Canonical URI is the actual request path, including any
        // path prefix in the configured endpoint (reverse-proxied
        // MinIO etc.) — signing only /bucket/key there fails.
        String path = url.getPath();
        if (path == null || path.isEmpty()) path = "/";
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

    // ---------- helpers ----------

    private static HttpURLConnection open(String url, String method)
            throws IOException {
        HttpURLConnection conn =
                (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("User-Agent", "SiteCam");
        return conn;
    }

    private static void streamFile(HttpURLConnection conn, File file)
            throws IOException {
        long length = file.length();
        conn.setRequestProperty("Content-Type", contentType(file.getName()));
        conn.setFixedLengthStreamingMode(length);
        conn.setDoOutput(true);
        long written = 0;
        try (FileInputStream in = new FileInputStream(file);
             OutputStream out = conn.getOutputStream()) {
            byte[] chunk = new byte[65536];
            int n;
            while ((n = in.read(chunk)) > 0) {
                out.write(chunk, 0, n);
                written += n;
            }
            out.flush();
        }
        if (written != length) {
            throw new IOException(file.getName()
                    + " changed while uploading — it will retry.");
        }
    }

    private static void expectSuccess(Response response, String what,
                                      ServerSettings settings)
            throws IOException {
        if (response.code < 200 || response.code >= 300) {
            throw httpError(response, what, settings);
        }
        response.conn.disconnect();
    }

    /**
     * Build an error from the response, including the server's own
     * error code/message (S3 XML, WebDAV) when present — "HTTP 403"
     * alone does not tell the user whether it is the key, the
     * bucket policy or a signature/clock problem. Bounded and with
     * the secret scrubbed if a server ever echoes it.
     */
    private static HttpException httpError(Response response, String what,
                                           ServerSettings settings) {
        String detail = "";
        try {
            InputStream err = response.conn.getErrorStream();
            if (err != null) {
                try (InputStream in = err;
                     ByteArrayOutputStream buf =
                             new ByteArrayOutputStream()) {
                    byte[] chunk = new byte[4096];
                    int n;
                    while ((n = in.read(chunk)) > 0
                            && buf.size() < 16384) {
                        buf.write(chunk, 0, Math.min(n,
                                16384 - buf.size()));
                    }
                    String body = buf.toString(
                            StandardCharsets.UTF_8.name());
                    String code = xmlTag(body, "Code");
                    String message = xmlTag(body, "Message");
                    if (message == null) {
                        message = xmlTag(body, "message");
                    }
                    if (code != null || message != null) {
                        detail = " — " + (code == null ? "" : code)
                                + (code != null && message != null
                                        ? ": " : "")
                                + (message == null ? "" : message);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        long retryAfterMs = 0;
        String retryAfter = response.conn.getHeaderField("Retry-After");
        if (retryAfter != null) {
            try {
                retryAfterMs = Long.parseLong(retryAfter.trim()) * 1000L;
            } catch (Exception ignored) {
                // HTTP-date form: the queue's own backoff applies.
            }
        }
        response.conn.disconnect();
        String text = what + " failed: HTTP " + response.code
                + authHint(response.code) + detail;
        if (settings != null && settings.secret != null
                && !settings.secret.isEmpty()) {
            text = text.replace(settings.secret, "***");
            // Also scrub encoded forms a server might echo back.
            String basic = Base64.encodeToString(
                    (settings.username + ":" + settings.secret)
                            .getBytes(StandardCharsets.UTF_8),
                    Base64.NO_WRAP);
            text = text.replace(basic, "***");
            try {
                text = text.replace(java.net.URLEncoder.encode(
                        settings.secret, StandardCharsets.UTF_8.name()),
                        "***");
            } catch (Exception ignored) {
            }
        }
        if (text.length() > 400) text = text.substring(0, 400) + "…";
        return new HttpException(text, response.code, retryAfterMs);
    }

    private static String authHint(int code) {
        if (code == 401 || code == 403) return " — check credentials";
        if (code == 404) return " — check endpoint/bucket";
        if (code == 409) return " — parent folder missing on the server";
        if (code == 413) return " — file too large for this server";
        if (code == 423) return " — file is locked on the server";
        if (code == 429 || code == 503) {
            return " — server busy, will retry";
        }
        if (code == 507) return " — server storage full";
        return "";
    }

    /** User-readable reason for a network failure. */
    static String friendly(Exception e) {
        if (e instanceof HttpException) return e.getMessage();
        if (e instanceof java.net.UnknownHostException) {
            return "server name could not be resolved — check the "
                    + "endpoint address and your connection";
        }
        if (e instanceof java.net.ConnectException) {
            return "connection refused — is the server running and "
                    + "the port right?";
        }
        if (e instanceof java.net.NoRouteToHostException) {
            return "no route to the server — check the address and "
                    + "that you are on the right network";
        }
        if (e instanceof java.net.SocketTimeoutException) {
            return "server did not answer in time — it will retry";
        }
        if (e instanceof javax.net.ssl.SSLException) {
            return "TLS/certificate problem — check the endpoint is "
                    + "https with a valid certificate";
        }
        if (e instanceof java.net.MalformedURLException) {
            return "the endpoint address is not a valid URL — it "
                    + "should look like https://example.com/dav";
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

    /**
     * RFC 3986 segment encoding (unreserved only). Uri.encode
     * leaves !'()* raw, which breaks SigV4 canonicalisation for
     * project/file names containing them.
     */
    static String encodeSegment(String segment) {
        StringBuilder out = new StringBuilder();
        for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                out.append(c);
            } else {
                out.append(String.format(Locale.US, "%%%02X", b & 0xFF));
            }
        }
        return out.toString();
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
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".html")) return "text/html";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }
}
