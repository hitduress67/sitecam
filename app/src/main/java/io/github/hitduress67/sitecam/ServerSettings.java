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

    boolean isConfigured() {
        if (endpoint.isEmpty() || secret.isEmpty()) return false;
        if (TYPE_S3.equals(type)) return !username.isEmpty() && !bucket.isEmpty();
        if (TYPE_WEBDAV.equals(type)) return !username.isEmpty();
        return true; // https: endpoint + token is enough
    }

    String describe() {
        if (!isConfigured()) return "No server configured — captures stay on this phone.";
        String kind = TYPE_S3.equals(type) ? "S3-compatible"
                : TYPE_HTTPS.equals(type) ? "HTTPS PUT" : "WebDAV";
        return kind + " · " + endpoint + (TYPE_S3.equals(type) ? "/" + bucket : "")
                + (autoUpload ? " · auto-upload on" + (wifiOnly ? " (Wi-Fi only)" : "")
                              : " · auto-upload off")
                + (autoSync ? " · auto-sync on" : "");
    }

    static ServerSettings load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        ServerSettings s = new ServerSettings();
        s.type = prefs.getString("type", TYPE_WEBDAV);
        s.endpoint = prefs.getString("endpoint", "");
        s.username = prefs.getString("username", "");
        s.bucket = prefs.getString("bucket", "");
        s.region = prefs.getString("region", "us-east-1");
        s.autoUpload = prefs.getBoolean("auto_upload", false);
        s.wifiOnly = prefs.getBoolean("wifi_only", true);
        s.autoSync = prefs.getBoolean("auto_sync", false);
        s.secret = decrypt(prefs.getString("secret_enc", ""));
        return s;
    }

    void save(Context context) {
        endpoint = endpoint.trim();
        while (endpoint.endsWith("/")) {
            endpoint = endpoint.substring(0, endpoint.length() - 1);
        }
        username = username.trim();
        bucket = bucket.trim();
        region = region.trim().isEmpty() ? "us-east-1" : region.trim();
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("type", type)
                .putString("endpoint", endpoint)
                .putString("username", username)
                .putString("bucket", bucket)
                .putString("region", region)
                .putBoolean("auto_upload", autoUpload)
                .putBoolean("wifi_only", wifiOnly)
                .putBoolean("auto_sync", autoSync)
                .putString("secret_enc", encrypt(secret))
                .apply();
    }

    // ---------- AndroidKeyStore AES-GCM ----------

    private static SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) store.getEntry(KEY_ALIAS, null)).getSecretKey();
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

    /** Returns base64(iv):base64(ciphertext), or "" for an empty secret. */
    private static String encrypt(String plain) {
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

    private static String decrypt(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        try {
            String[] parts = stored.split(":", 2);
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] cipherText = Base64.decode(parts[1], Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(cipherText), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
