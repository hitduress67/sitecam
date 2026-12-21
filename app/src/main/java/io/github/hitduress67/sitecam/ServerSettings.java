package io.github.hitduress67.sitecam;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The user's own server configuration. Non-secret fields live in
 * SharedPreferences; the secret (WebDAV password, S3 secret key or
 * bearer token) is encrypted with an AndroidKeyStore AES-GCM key and
 * only ever stored as ciphertext. It is never logged.
 *
 * Types: {@code webdav} (PUT + basic auth, MKCOL folders),
 * {@code s3} (S3-compatible SigV4 PUT, path-style: MinIO, Backblaze
 * B2, AWS), {@code https} (generic HTTPS PUT with a bearer token).
 */
final class ServerSettings {
    static final String TYPE_WEBDAV = "webdav";
    static final String TYPE_S3 = "s3";
    static final String TYPE_HTTPS = "https";

    private static final String PREFS = "server";
    private static final String KEY_ALIAS = "sitecam_server_secret";

    String type = TYPE_WEBDAV;
    String endpoint = "";    // base URL, no trailing slash
    String username = "";    // WebDAV user / S3 access key (unused for https)
    String secret = "";      // password / secret key / bearer token
    String bucket = "";      // s3 only
    String region = "us-east-1"; // s3 only
    boolean autoUpload;
    boolean wifiOnly = true;
    /** Two-way sync a project when it is opened (0.5.0). */
    boolean autoSync;
    /**
     * Include exact GPS coordinates in client-facing share pages
     * (captions). Null = untouched by the caller: collectSettings
     * in the UI builds a fresh object, so save() must preserve the
     * stored value instead of resetting it. Default (never set)
     * is true, matching pre-control behaviour. Note the stamped
     * copy of a photo may still show coordinates burned into the
     * image itself; ShareManager says so where it applies this.
     */
    Boolean shareIncludeGps;

    boolean shareGps() {
        return shareIncludeGps == null || shareIncludeGps;
    }

    /** True when the stored secret could not be decrypted (e.g.
     *  the KeyStore key was invalidated). Saving must then not
     *  silently overwrite the ciphertext with an empty secret. */
    boolean secretUnreadable;
    private String storedSecretEnc = "";

    /** Carry the preserved (unreadable) ciphertext over from the
     *  loaded settings, so saving an edited copy cannot wipe it. */
    void inheritStoredSecret(ServerSettings other) {
        if (other == null) return;
        secretUnreadable = other.secretUnreadable;
        storedSecretEnc = other.storedSecretEnc;
    }

    boolean isConfigured() {
        if (endpoint.isEmpty() || secret.isEmpty()) return false;
        if (!endpoint.startsWith("https://")
                && !endpoint.startsWith("http://")) {
            return false;
        }
        // CR/LF in a credential can never be sent in an
        // Authorization header; reject it here instead of letting
        // HttpURLConnection throw mid-upload on every retry.
        if (secret.contains("\n") || secret.contains("\r")
                || username.contains("\n")
                || username.contains("\r")) {
            return false;
        }
        // Whitespace/control characters in the endpoint (a pasted
        // address with a stray space) parse as a "host" yet fail
        // every request with a malformed-URL error.
        for (int i = 0; i < endpoint.length(); i++) {
            char c = endpoint.charAt(i);
            if (c <= ' ' || c == 0x7f) return false;
        }
        try {
            // URL, not URI: URI.getHost() is null for underscore
            // LAN hostnames (my_server.local) that work fine.
            java.net.URL url = new java.net.URL(endpoint);
            if (url.getHost() == null || url.getHost().isEmpty()
                    || url.getPort() == 0 || url.getPort() > 65535) {
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        if (TYPE_S3.equals(type)) {
            return !username.isEmpty() && !bucket.isEmpty()
                    && bucket.matches("[A-Za-z0-9][A-Za-z0-9._-]*")
                    && region.matches("[A-Za-z0-9][A-Za-z0-9-]*");
        }
        if (TYPE_WEBDAV.equals(type)) {
            // A colon in a Basic-auth username cannot be encoded.
            return !username.isEmpty() && !username.contains(":");
        }
        if (TYPE_HTTPS.equals(type)) return true;
        return false;
    }

    /** Plain-http endpoints send credentials/data unencrypted;
     *  the UI should warn (LAN servers are the legitimate case). */
    boolean usesPlainHttp() {
        return endpoint.startsWith("http://");
    }

    /** Stable identity of the configured server, for queue/sync
     *  state that must not carry over to a different server. The
     *  secret is never part of it. */
    String fingerprint() {
        String material = type + "|" + endpoint + "|" + bucket
                + "|" + username + "|" + region;
        try {
            java.security.MessageDigest digest =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                    material.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i++) {
                sb.append(String.format(java.util.Locale.US, "%02x",
                        hash[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(material.hashCode());
        }
    }

    /**
     * Fingerprint of the saved settings without decrypting the
     * secret. The fingerprint material never included the secret,
     * so queue/grid code that only needs server identity must not
     * pay an AndroidKeyStore decrypt (on the UI thread, per grid
     * build) to get it. Must stay in step with load()'s
     * normalisation, which it mirrors field by field.
     */
    static String fingerprint(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(
                PREFS, Context.MODE_PRIVATE);
        ServerSettings s = new ServerSettings();
        s.type = normaliseType(prefs.getString("type", TYPE_WEBDAV));
        s.endpoint = normaliseEndpoint(prefs.getString("endpoint", ""));
        s.username = prefs.getString("username", "").trim();
        s.bucket = prefs.getString("bucket", "").trim();
        String region = prefs.getString("region", "us-east-1").trim();
        s.region = region.isEmpty() ? "us-east-1" : region;
        return s.fingerprint();
    }

    /**
     * True when the S3 endpoint already names the bucket as a
     * virtual host (bucket as subdomain of the S3 host), so the
     * bucket must not be added to the path again — doing so made
     * every request address a non-existent "my-bucket" key prefix
     * inside the bucket (or fail outright on AWS).
     */
    boolean s3VirtualHost() {
        if (!TYPE_S3.equals(type) || bucket.isEmpty()) return false;
        try {
            String host = new java.net.URL(endpoint).getHost();
            return host != null && host.toLowerCase(
                    java.util.Locale.US).startsWith(
                            bucket.toLowerCase(java.util.Locale.US)
                                    + ".");
        } catch (Exception e) {
            return false;
        }
    }

    static String normaliseType(String type) {
        if (TYPE_S3.equals(type) || TYPE_HTTPS.equals(type)) return type;
        return TYPE_WEBDAV;
    }

    /**
     * Clean an endpoint as typed: trim, drop trailing slashes,
     * strip any userinfo/query/fragment (credentials must never
     * ride in the URL, where they would leak into logs, share
     * links and error messages), and assume https when no scheme
     * was typed.
     */
    static String normaliseEndpoint(String raw) {
        String endpoint = raw == null ? "" : raw.trim();
        if (endpoint.isEmpty()) return "";
        int schemeAt = endpoint.indexOf("://");
        if (schemeAt < 0) {
            endpoint = "https://" + endpoint;
            schemeAt = 5;
        }
        String scheme = endpoint.substring(0, schemeAt)
                .toLowerCase(java.util.Locale.US);
        String rest = endpoint.substring(schemeAt + 3);
        int cut = rest.length();
        for (char c : new char[]{'?', '#'}) {
            int at = rest.indexOf(c);
            if (at >= 0) cut = Math.min(cut, at);
        }
        rest = rest.substring(0, cut);
        int slash = rest.indexOf('/');
        String authority = slash >= 0 ? rest.substring(0, slash) : rest;
        String path = slash >= 0 ? rest.substring(slash) : "";
        int atSign = authority.lastIndexOf('@');
        if (atSign >= 0) authority = authority.substring(atSign + 1);
        authority = normaliseAuthority(authority);
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (authority.isEmpty()) return "";
        return scheme + "://" + authority + encodeEndpointPath(path);
    }

    /** Lowercase/IDN-encode the host; keep any :port (and IPv6 []). */
    private static String normaliseAuthority(String authority) {
        String host = authority.trim();
        String port = "";
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            if (close < 0) return authority;
            port = host.substring(close + 1);
            host = host.substring(0, close + 1);
            return host.toLowerCase(java.util.Locale.US) + port;
        }
        int colon = host.lastIndexOf(':');
        if (colon >= 0) {
            port = host.substring(colon);
            host = host.substring(0, colon);
        }
        try {
            host = java.net.IDN.toASCII(
                    host.toLowerCase(java.util.Locale.US));
        } catch (Exception ignored) {
            // Leave it; isConfigured() rejects an unparseable host.
        }
        return host + port;
    }

    /**
     * Percent-encode an endpoint path as typed (spaces, non-ASCII
     * folder names in a Nextcloud path) without double-encoding
     * existing %XX escapes. An unencoded space made every request
     * fail with a malformed-URL error the user could not act on.
     */
    private static String encodeEndpointPath(String path) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < path.length();) {
            int cp = path.codePointAt(i);
            char c = path.charAt(i);
            if (c == '%' && i + 2 < path.length()
                    && Character.digit(path.charAt(i + 1), 16) >= 0
                    && Character.digit(path.charAt(i + 2), 16) >= 0) {
                out.append(path, i, i + 3);
                i += 3;
            } else if (cp < 128 && (Character.isLetterOrDigit(cp)
                    || "-._~!$&'()*+,;=:@/".indexOf(cp) >= 0)) {
                out.append((char) cp);
                i++;
            } else {
                // Whole code point, so surrogate pairs (emoji in
                // a folder name) encode as one UTF-8 sequence.
                for (byte b : new String(Character.toChars(cp))
                        .getBytes(StandardCharsets.UTF_8)) {
                    out.append(String.format(java.util.Locale.US,
                            "%%%02X", b & 0xFF));
                }
                i += Character.charCount(cp);
            }
        }
        return out.toString();
    }

    String describe() {
        if (!isConfigured()) return "No server configured — captures stay on this phone.";
        String kind = TYPE_S3.equals(type) ? "S3-compatible"
                : TYPE_HTTPS.equals(type) ? "HTTPS PUT" : "WebDAV";
        String hint = endpointHint();
        return kind + " · " + endpoint + (TYPE_S3.equals(type) ? "/" + bucket : "")
                + (autoUpload ? " · auto-upload on" + (wifiOnly ? " (Wi-Fi only)" : "")
                              : " · auto-upload off")
                + (autoSync ? " · auto-sync on" : "")
                + (hint.isEmpty() ? "" : " — check: " + hint);
    }

    /**
     * Plain-English warning for endpoint shapes that are almost
     * certainly a paste mistake, or "" when nothing looks off.
     * These configurations "save" fine and then fail every upload
     * with a bare HTTP code; naming the likely mistake where the
     * settings are shown (describe/test) is the next action.
     */
    String endpointHint() {
        if (endpoint.isEmpty()) return "";
        String lower = endpoint.toLowerCase(java.util.Locale.US);
        String path = "";
        int schemeAt = lower.indexOf("://");
        if (schemeAt >= 0) {
            int slash = lower.indexOf('/', schemeAt + 3);
            if (slash >= 0) path = lower.substring(slash);
        }
        if (TYPE_WEBDAV.equals(type)) {
            if (!path.contains("/dav/")
                    && (path.contains("/s/")
                            || path.endsWith("/login")
                            || path.contains("/index.php/apps/")
                            || path.contains("/apps/files"))) {
                return "this looks like a Nextcloud web/share "
                        + "address, not WebDAV. Use "
                        + "https://your-server/remote.php/dav/files/"
                        + "YOUR-USERNAME instead.";
            }
            if (path.isEmpty() && (lower.contains("nextcloud")
                    || lower.contains("owncloud"))) {
                return "Nextcloud needs the WebDAV path: add "
                        + "/remote.php/dav/files/YOUR-USERNAME "
                        + "to the address.";
            }
        }
        if (TYPE_S3.equals(type)) {
            if (lower.contains(":9001")) {
                return "port 9001 is usually the MinIO web "
                        + "console; the S3 API is normally port "
                        + "9000.";
            }
            if (!bucket.isEmpty() && !s3VirtualHost()
                    && path.endsWith("/" + bucket.toLowerCase(
                            java.util.Locale.US))) {
                return "the address already ends with the bucket "
                        + "name, so uploads would go to "
                        + bucket + "/" + bucket + "/… — remove "
                        + "it from the address or the bucket field.";
            }
            // Backblaze B2 region is in the host name and must
            // match the region field or signing fails.
            java.util.regex.Matcher b2 = java.util.regex.Pattern
                    .compile("s3\\.([a-z0-9-]+)\\.backblazeb2\\.com")
                    .matcher(lower);
            if (b2.find() && !b2.group(1).equals(
                    region.toLowerCase(java.util.Locale.US))) {
                return "the Backblaze address says region "
                        + b2.group(1) + " but the region field "
                        + "says " + region + " — make them match.";
            }
        }
        return "";
    }

    /**
     * Read one boolean preference without decrypting the secret.
     * load() goes through AndroidKeyStore; callers that only need
     * a toggle (auto-sync check on every project open, auto-upload
     * check at startup) should not pay that on the UI thread.
     */
    static boolean prefFlag(Context context, String key,
                            boolean fallback) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(key, fallback);
    }

    static ServerSettings load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        ServerSettings s = new ServerSettings();
        s.type = normaliseType(prefs.getString("type", TYPE_WEBDAV));
        s.endpoint = normaliseEndpoint(prefs.getString("endpoint", ""));
        s.username = prefs.getString("username", "").trim();
        s.bucket = prefs.getString("bucket", "").trim();
        String region = prefs.getString("region", "us-east-1").trim();
        s.region = region.isEmpty() ? "us-east-1" : region;
        s.autoUpload = prefs.getBoolean("auto_upload", false);
        s.wifiOnly = prefs.getBoolean("wifi_only", true);
        s.autoSync = prefs.getBoolean("auto_sync", false);
        s.shareIncludeGps = prefs.getBoolean("share_include_gps", true);
        s.storedSecretEnc = prefs.getString("secret_enc", "");
        s.secret = decrypt(s.storedSecretEnc);
        s.secretUnreadable = !s.storedSecretEnc.isEmpty()
                && s.secret.isEmpty();
        return s;
    }

    /**
     * Persist. Returns false when the secret could not be
     * encrypted or the preferences write failed — in that case the
     * previously stored secret is left untouched instead of being
     * silently wiped. Callers that ignore the result still get the
     * safe behaviour.
     */
    boolean save(Context context) {
        type = normaliseType(type);
        endpoint = normaliseEndpoint(endpoint);
        username = username == null ? "" : username.trim();
        bucket = bucket == null ? "" : bucket.trim();
        region = region == null || region.trim().isEmpty()
                ? "us-east-1" : region.trim();
        // A pasted token often carries a trailing newline, which
        // can never be sent in a header. Only the ends are
        // stripped: spaces inside a password are the user's.
        if (secret != null) {
            secret = secret.replaceAll("^[\\r\\n]+", "")
                    .replaceAll("[\\r\\n]+$", "");
        }
        String secretEnc;
        if (secret == null || secret.isEmpty()) {
            // Empty field after a decrypt failure means "unchanged",
            // not "clear it": keep the stored ciphertext.
            secretEnc = secretUnreadable ? storedSecretEnc : "";
        } else {
            secretEnc = encrypt(secret);
            if (secretEnc.isEmpty()) return false;
        }
        // Preserve the GPS-share choice when the caller did not
        // touch it (fresh settings object from the UI form).
        boolean gps = shareIncludeGps != null ? shareIncludeGps
                : context.getSharedPreferences(PREFS,
                        Context.MODE_PRIVATE)
                        .getBoolean("share_include_gps", true);
        boolean ok = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("type", type)
                .putString("endpoint", endpoint)
                .putString("username", username)
                .putString("bucket", bucket)
                .putString("region", region)
                .putBoolean("auto_upload", autoUpload)
                .putBoolean("wifi_only", wifiOnly)
                .putBoolean("auto_sync", autoSync)
                .putBoolean("share_include_gps", gps)
                .putString("secret_enc", secretEnc)
                .commit();
        if (ok) {
            storedSecretEnc = secretEnc;
            secretUnreadable = false;
            // Saving settings is the user fixing the server or
            // credentials: parked failures (401/403/full disk)
            // get one fresh attempt instead of sitting out a
            // multi-hour backoff with the fix already in place.
            try {
                UploadQueue.makeFailedDue(context);
            } catch (Exception ignored) {
            }
        }
        return ok;
    }

    // ---------- AndroidKeyStore AES-GCM ----------

    private static synchronized SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(KEY_ALIAS)) {
            KeyStore.Entry entry = store.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            store.deleteEntry(KEY_ALIAS);
        }
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    /**
     * Returns base64(iv):base64(ciphertext), or "" for an empty
     * secret. Package-visible so the webhook signing secret
     * (Integrations) gets the same AndroidKeyStore protection
     * instead of a second, divergent implementation.
     */
    static String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = cipher.getIV();
            byte[] cipherText = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return Base64.encodeToString(iv, Base64.NO_WRAP) + ":"
                    + Base64.encodeToString(cipherText, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    static String decrypt(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        try {
            String[] parts = stored.split(":", 2);
            if (parts.length != 2) return "";
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            if (iv.length < 12 || iv.length > 16) return "";
            byte[] cipherText = Base64.decode(parts[1], Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(cipherText), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
