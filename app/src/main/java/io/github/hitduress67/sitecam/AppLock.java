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
    private static boolean lockShowing;
    private static boolean externalActivityExpected;
    private static boolean externalReturnPending;
    private static long externalLaunchedAtElapsed;

    /** Wrong PINs allowed before the first lockout kicks in. */
    private static final int FREE_ATTEMPTS = 5;
    private static final long MAX_LOCKOUT_MS = 5 * 60_000L;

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

    static boolean setBiometricEnabled(Context context, boolean enabled) {
        return prefs(context).edit()
                .putBoolean("biometric", enabled).commit();
    }

    static int timeoutMinutes(Context context) {
        int stored = prefs(context).getInt("timeout_minutes", 5);
        for (int allowed : TIMEOUT_MINUTES) {
            if (allowed == stored) return stored;
        }
        return 5;
    }

    /** False (and nothing stored) for a value not on the menu. */
    static boolean setTimeoutMinutes(Context context, int minutes) {
        boolean allowed = false;
        for (int candidate : TIMEOUT_MINUTES) {
            if (candidate == minutes) allowed = true;
        }
        if (!allowed) return false;
        return prefs(context).edit()
                .putInt("timeout_minutes", minutes).commit();
    }

    // ---------- attempt limiting ----------

    private static int bootCount(Context context) {
        try {
            return android.provider.Settings.Global.getInt(
                    context.getContentResolver(),
                    android.provider.Settings.Global.BOOT_COUNT);
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Milliseconds until another PIN attempt is allowed (0 = now).
     * Within one boot this uses elapsed realtime, so moving the
     * wall clock forward cannot bypass the lockout; the wall
     * deadline is only the across-reboot fallback.
     */
    static long lockoutRemainingMs(Context context) {
        SharedPreferences prefs = prefs(context);
        long elapsedUntil = prefs.getLong("locked_until_elapsed", 0);
        int boot = bootCount(context);
        if (elapsedUntil > 0 && boot >= 0
                && prefs.getInt("locked_boot", -1) == boot) {
            return Math.min(MAX_LOCKOUT_MS, Math.max(0,
                    elapsedUntil - SystemClock.elapsedRealtime()));
        }
        long until = prefs.getLong("locked_until_wall", 0);
        return Math.min(MAX_LOCKOUT_MS,
                Math.max(0, until - System.currentTimeMillis()));
    }

    static int failedAttempts(Context context) {
        return prefs(context).getInt("failed_attempts", 0);
    }

    private static void recordFailure(Context context) {
        int failures = failedAttempts(context) + 1;
        long lockout = 0;
        if (failures >= FREE_ATTEMPTS) {
            // 30s, doubling per further failure, capped at 5 minutes.
            int over = Math.min(failures - FREE_ATTEMPTS, 4);
            lockout = Math.min(MAX_LOCKOUT_MS, 30_000L << over);
        }
        prefs(context).edit()
                .putInt("failed_attempts", failures)
                .putLong("locked_until_wall",
                        lockout == 0 ? 0
                                : System.currentTimeMillis() + lockout)
                .putLong("locked_until_elapsed",
                        lockout == 0 ? 0
                                : SystemClock.elapsedRealtime() + lockout)
                .putInt("locked_boot", bootCount(context))
                .commit();
    }

    private static void recordSuccess(Context context) {
        prefs(context).edit()
                .putInt("failed_attempts", 0)
                .putLong("locked_until_wall", 0)
                .putLong("locked_until_elapsed", 0)
                .remove("locked_boot")
                .commit();
    }

    /**
     * True when a PIN is set but its stored hash can no longer be
     * decrypted (AndroidKeyStore key invalidated, e.g. after a
     * lock-screen change). The PIN can then never verify; the lock
     * screen offers a reset instead of locking the user out forever.
     */
    static boolean hashUnreadable(Context context) {
        if (!prefs(context).getBoolean("enabled", false)) return false;
        String stored = prefs(context).getString("hash_enc", "");
        return !stored.isEmpty() && decrypt(stored).isEmpty();
    }

    /** Clear a lock whose key is gone. Projects/data are untouched. */
    static boolean resetAfterKeyLoss(Context context) {
        if (!hashUnreadable(context)) return false;
        disable(context);
        recordSuccess(context);
        return true;
    }

    /** Set or replace the PIN. False if the PIN is not 4-8 digits. */
    static boolean setPin(Context context, String pin) {
        if (pin == null || pin.length() < 4 || pin.length() > 8) return false;
        for (int i = 0; i < pin.length(); i++) {
            char c = pin.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        String saltHex = toHex(salt);
        String hash = Native.hashPin(pin, saltHex);
        String encrypted = encrypt(hash);
        if (encrypted.isEmpty()) return false;
        boolean saved = prefs(context).edit()
                .putBoolean("enabled", true)
                .putString("salt", saltHex)
                .putString("hash_enc", encrypted)
                .commit();
        if (!saved) return false;
        recordSuccess(context);
        markUnlocked();
        return true;
    }

    /**
     * Verify a PIN. Serialised so parallel taps/threads cannot race
     * the attempt counter, and refused outright during a lockout.
     * Every failure (lock screen and settings alike) counts.
     */
    static synchronized boolean verify(Context context, String pin) {
        if (!isEnabled(context) || pin == null) return false;
        if (lockoutRemainingMs(context) > 0) return false;
        String salt = prefs(context).getString("salt", "");
        String hash = decrypt(prefs(context).getString("hash_enc", ""));
        if (salt.isEmpty() || hash.isEmpty()) return false;
        boolean ok = Native.verifyPin(pin, salt, hash);
        if (ok) recordSuccess(context);
        else recordFailure(context);
        return ok;
    }

    static boolean disable(Context context) {
        boolean saved = prefs(context).edit()
                .putBoolean("enabled", false)
                .putBoolean("biometric", false)
                .remove("salt")
                .remove("hash_enc")
                .commit();
        if (saved) unlockedThisProcess = true;
        return saved;
    }

    /**
     * Call before launching an external activity (system camera,
     * share chooser, file picker): returning from it must not
     * re-lock over the capture/share flow it belongs to, however
     * long the user spent there. The grace is spent on return;
     * backgrounding the app normally afterwards locks as usual.
     */
    static void beginExternalActivity() {
        externalActivityExpected = true;
        externalLaunchedAtElapsed = SystemClock.elapsedRealtime();
    }

    static void setLockShowing(boolean showing) {
        lockShowing = showing;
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
                        if (externalReturnPending) {
                            externalReturnPending = false;
                            externalActivityExpected = false;
                            backgroundedAtElapsed = -1;
                            return;
                        }
                        if (!lockShowing && shouldLock(activity)) {
                            unlockedThisProcess = false;
                            lockShowing = true;
                            Intent lock = new Intent(
                                    activity, LockActivity.class);
                            lock.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            activity.startActivity(lock);
                        }
                    }

                    @Override
                    public void onActivityStopped(Activity activity) {
                        startedActivities = Math.max(0, startedActivities - 1);
                        if (startedActivities == 0
                                && !(activity instanceof LockActivity)) {
                            // Grace only when the app actually
                            // backgrounded for the external screen
                            // just launched; a stale flag (chooser
                            // that never stopped us) must not grant
                            // a free pass on a later backgrounding.
                            if (externalActivityExpected
                                    && SystemClock.elapsedRealtime()
                                            - externalLaunchedAtElapsed
                                            < 10_000L) {
                                externalReturnPending = true;
                            } else {
                                externalActivityExpected = false;
                                backgroundedAtElapsed =
                                        SystemClock.elapsedRealtime();
                            }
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
