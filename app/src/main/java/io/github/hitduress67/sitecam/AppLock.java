package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * App lock (0.6.0): optional PIN, optionally unlocked by biometrics.
 *
 * The PIN itself is never stored. What is stored is a random salt and
 * the salted, iterated SHA-256 of the PIN (Rust core), with that hash
 * additionally encrypted under an AndroidKeyStore AES-GCM key — so
 * reading the preferences file gives neither the PIN nor a hash that
 * can be brute-forced offline without the phone's keystore.
 *
 * Locking is driven by activity lifecycle callbacks: when the last
 * SiteCam activity stops, the time is noted; when one starts again
 * after the chosen timeout (or on a cold start), the lock screen is
 * shown first. The lock is a privacy screen for the app UI — it is
 * not device encryption, and the settings screen says so.
 */
final class AppLock {
    private static final String PREFS = "app_lock";
    private static final String KEY_ALIAS = "sitecam_lock_hash";

    /** Timeout choices in minutes; -1 = never re-lock after first unlock. */
    static final int[] TIMEOUT_MINUTES = {0, 1, 5, 15, -1};
    static final String[] TIMEOUT_LABELS = {
            "Immediately", "After 1 minute", "After 5 minutes",
            "After 15 minutes", "Only on app start"};

    private static boolean installed;
    private static int startedActivities;
    private static long backgroundedAtElapsed = -1;
    private static boolean unlockedThisProcess;

    private AppLock() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context context) {
        return prefs(context).getBoolean("enabled", false)
                && !prefs(context).getString("hash_enc", "").isEmpty();
    }

    static boolean biometricEnabled(Context context) {
        return prefs(context).getBoolean("biometric", false);
    }

    static void setBiometricEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean("biometric", enabled).apply();
    }

    static int timeoutMinutes(Context context) {
        return prefs(context).getInt("timeout_minutes", 5);
    }

    static void setTimeoutMinutes(Context context, int minutes) {
        prefs(context).edit().putInt("timeout_minutes", minutes).apply();
    }

    /** Set or replace the PIN. False if the PIN is not 4-8 digits. */
    static boolean setPin(Context context, String pin) {
        if (pin == null || pin.length() < 4 || pin.length() > 8) return false;
        for (int i = 0; i < pin.length(); i++) {
            if (!Character.isDigit(pin.charAt(i))) return false;
        }
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        String saltHex = toHex(salt);
        String hash = Native.hashPin(pin, saltHex);
        String encrypted = encrypt(hash);
        if (encrypted.isEmpty()) return false;
        prefs(context).edit()
                .putBoolean("enabled", true)
                .putString("salt", saltHex)
                .putString("hash_enc", encrypted)
                .apply();
        markUnlocked();
        return true;
    }

    static boolean verify(Context context, String pin) {
        if (!isEnabled(context) || pin == null) return false;
        String salt = prefs(context).getString("salt", "");
        String hash = decrypt(prefs(context).getString("hash_enc", ""));
        if (salt.isEmpty() || hash.isEmpty()) return false;
        return Native.verifyPin(pin, salt, hash);
    }

    static void disable(Context context) {
        prefs(context).edit()
                .putBoolean("enabled", false)
                .putBoolean("biometric", false)
                .remove("salt")
                .remove("hash_enc")
                .apply();
        unlockedThisProcess = true;
    }

    static void markUnlocked() {
        unlockedThisProcess = true;
        backgroundedAtElapsed = -1;
    }

    /** Should the lock screen be shown before this activity is used? */
    static boolean shouldLock(Context context) {
        if (!isEnabled(context)) return false;
        if (!unlockedThisProcess) return true;
        int timeout = timeoutMinutes(context);
        if (timeout < 0 || backgroundedAtElapsed < 0) return false;
        long awayMs = SystemClock.elapsedRealtime() - backgroundedAtElapsed;
        return awayMs >= timeout * 60_000L;
    }

    /**
     * Register lifecycle callbacks once. When the app comes back to
     * the foreground past the timeout, the lock screen is launched
     * over whatever activity resumed.
     */
    static void install(Application application) {
        if (installed) return;
        installed = true;
        application.registerActivityLifecycleCallbacks(
                new Application.ActivityLifecycleCallbacks() {
                    @Override
                    public void onActivityStarted(Activity activity) {
                        startedActivities++;
                        if (activity instanceof LockActivity) return;
                        if (shouldLock(activity)) {
                            unlockedThisProcess = false;
                            activity.startActivity(new Intent(
                                    activity, LockActivity.class));
                        }
                    }

                    @Override
                    public void onActivityStopped(Activity activity) {
                        startedActivities = Math.max(0, startedActivities - 1);
                        if (startedActivities == 0
                                && !(activity instanceof LockActivity)) {
                            backgroundedAtElapsed =
                                    SystemClock.elapsedRealtime();
                        }
                    }

                    @Override public void onActivityCreated(
                            Activity a, Bundle b) {}
                    @Override public void onActivityResumed(Activity a) {}
                    @Override public void onActivityPaused(Activity a) {}
                    @Override public void onActivitySaveInstanceState(
                            Activity a, Bundle b) {}
                    @Override public void onActivityDestroyed(Activity a) {}
                });
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    // ---------- AndroidKeyStore AES-GCM (same pattern as server secret) ----------

    private static SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) store.getEntry(KEY_ALIAS, null))
                    .getSecretKey();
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

    private static String encrypt(String plain) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            return Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":"
                    + Base64.encodeToString(
                            cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)),
                            Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    private static String decrypt(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        try {
            String[] parts = stored.split(":", 2);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128,
                    Base64.decode(parts[0], Base64.NO_WRAP)));
            return new String(cipher.doFinal(
                    Base64.decode(parts[1], Base64.NO_WRAP)),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
