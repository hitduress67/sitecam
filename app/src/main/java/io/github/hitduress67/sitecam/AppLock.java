package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.view.WindowManager;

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

    /** Guards every static state field below. Lifecycle callbacks,
     *  PIN verification (background thread) and settings changes
     *  can race; all mutations go through this lock. */
    private static final Object STATE_LOCK = new Object();

    private static boolean installed;
    private static int startedActivities;
    private static long backgroundedAtElapsed = -1;
    private static boolean unlockedThisProcess;
    private static boolean lockShowing;
    private static boolean externalActivityExpected;
    private static boolean externalReturnPending;
    private static long externalLaunchedAtElapsed;
    private static long externalReturnPendingSinceElapsed = -1;

    /**
     * How long a return from an external activity (camera, share
     * chooser, picker) may skip re-locking. Bounded: without an
     * expiry, a return that never happens (external app killed,
     * user wandered off and came back via recents hours later)
     * would grant a free pass indefinitely. Five minutes covers
     * a capture/share flow; past it the normal timeout applies,
     * measured from when the app backgrounded.
     */
    static final long EXTERNAL_RETURN_WINDOW_MS = 5 * 60_000L;

    /** Stored-hash states, so "key gone" is not confused with
     *  "stored value corrupt" — they need different recovery text
     *  and only the former is a keystore problem. */
    static final int HASH_OK = 0;
    static final int HASH_MISSING = 1;
    static final int HASH_KEY_MISSING = 2;
    static final int HASH_CORRUPT = 3;
    static final int HASH_DECRYPT_FAILED = 4;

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
        synchronized (STATE_LOCK) {
            return prefs(context).edit()
                    .putBoolean("biometric", enabled).commit();
        }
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
        synchronized (STATE_LOCK) {
            return prefs(context).edit()
                    .putInt("timeout_minutes", minutes).commit();
        }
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
        synchronized (STATE_LOCK) {
            recordFailureLocked(context);
        }
    }

    private static void recordFailureLocked(Context context) {
        int failures = Math.min(failedAttempts(context) + 1, 10_000);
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

    /** Biometric success clears the PIN failure counter too:
     *  the two unlock paths share one lockout, so a success on
     *  either resets it and failures on either feed it. */
    static void recordBiometricSuccess(Context context) {
        recordSuccess(context);
    }

    static void recordBiometricFailure(Context context) {
        recordFailure(context);
    }

    /** The platform biometric lockout (too many scans) also
     *  starts the PIN lockout clock, so switching to PIN entry
     *  is not an instant way around a biometric lockout. */
    static void noteBiometricLockout(Context context) {
        synchronized (STATE_LOCK) {
            if (lockoutRemainingMs(context) >= 30_000L) return;
            prefs(context).edit()
                    .putInt("failed_attempts",
                            Math.max(failedAttempts(context),
                                    FREE_ATTEMPTS))
                    .putLong("locked_until_wall",
                            System.currentTimeMillis() + 30_000L)
                    .putLong("locked_until_elapsed",
                            SystemClock.elapsedRealtime() + 30_000L)
                    .putInt("locked_boot", bootCount(context))
                    .commit();
        }
    }

    private static void recordSuccess(Context context) {
        synchronized (STATE_LOCK) {
            recordSuccessLocked(context);
        }
    }

    private static void recordSuccessLocked(Context context) {
        prefs(context).edit()
                .putInt("failed_attempts", 0)
                .putLong("locked_until_wall", 0)
                .putLong("locked_until_elapsed", 0)
                .remove("locked_boot")
                .commit();
    }

    /**
     * Why the stored PIN hash can/cannot be checked. Decryption
     * never creates a replacement key: minting a fresh key here
     * would make a lost key look like corrupt data forever and
     * silently mask the real problem.
     */
    static int hashState(Context context) {
        if (!prefs(context).getBoolean("enabled", false)) {
            return HASH_MISSING;
        }
        String stored = prefs(context).getString("hash_enc", "");
        if (stored == null || stored.isEmpty()) return HASH_MISSING;
        String[] parts = stored.split(":", -1);
        if (parts.length != 2) return HASH_CORRUPT;
        try {
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] body = Base64.decode(parts[1], Base64.NO_WRAP);
            // GCM IV is 12 bytes; body must hold at least the tag.
            if (iv.length < 8 || iv.length > 32 || body.length < 17) {
                return HASH_CORRUPT;
            }
        } catch (Exception e) {
            return HASH_CORRUPT;
        }
        if (!keyExists()) return HASH_KEY_MISSING;
        return decrypt(stored).isEmpty()
                ? HASH_DECRYPT_FAILED : HASH_OK;
    }

    /**
     * True when a PIN is set but its stored hash can no longer be
     * decrypted (AndroidKeyStore key invalidated, e.g. after a
     * lock-screen change, or the stored value is corrupt). The
     * PIN can then never verify.
     */
    static boolean hashUnreadable(Context context) {
        int state = hashState(context);
        return state == HASH_KEY_MISSING || state == HASH_CORRUPT
                || state == HASH_DECRYPT_FAILED;
    }

    /**
     * Clear a lock whose PIN can never verify again. Projects and
     * data are untouched. This is only ever called after the user
     * has proved control of the phone itself (device credential
     * or biometrics) — an unauthenticated reset on decrypt
     * failure would let anyone holding the phone remove the lock
     * by corrupting one preference value.
     */
    static boolean resetAfterKeyLoss(Context context,
                                     boolean deviceAuthenticated) {
        if (!deviceAuthenticated) return false;
        synchronized (STATE_LOCK) {
            if (!hashUnreadable(context)) return false;
            if (!disableLocked(context)) return false;
            recordSuccessLocked(context);
            return true;
        }
    }

    /** True when the phone itself has a lock screen credential. */
    static boolean isDeviceSecure(Context context) {
        try {
            KeyguardManager keyguard = (KeyguardManager)
                    context.getSystemService(Context.KEYGUARD_SERVICE);
            return keyguard != null && keyguard.isDeviceSecure();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * System confirm-device-credential screen, or null when the
     * phone has no lock screen to confirm against.
     */
    static Intent deviceCredentialIntent(Context context,
                                         String title,
                                         String description) {
        try {
            KeyguardManager keyguard = (KeyguardManager)
                    context.getSystemService(Context.KEYGUARD_SERVICE);
            if (keyguard == null || !keyguard.isDeviceSecure()) {
                return null;
            }
            return keyguard.createConfirmDeviceCredentialIntent(
                    title, description);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * PINs too guessable to accept: one repeated digit, a straight
     * run up or down, a repeated half (1212, 123123), and the
     * handful everyone tries first.
     */
    static boolean isWeakPin(String pin) {
        if (pin == null || pin.length() < 4) return true;
        boolean same = true;
        boolean ascending = true;
        boolean descending = true;
        for (int i = 1; i < pin.length(); i++) {
            int diff = pin.charAt(i) - pin.charAt(i - 1);
            if (diff != 0) same = false;
            if (diff != 1) ascending = false;
            if (diff != -1) descending = false;
        }
        if (same || ascending || descending) return true;
        if (pin.length() % 2 == 0) {
            int half = pin.length() / 2;
            if (pin.substring(0, half).equals(pin.substring(half))) {
                return true;
            }
        }
        switch (pin) {
            case "2580": case "0852": case "1122": case "2211":
            case "1004": case "2000": case "1999": case "2020":
            case "2024": case "2025": case "2026": case "6969":
            case "112233": case "123321": case "654321":
                return true;
            default:
                return false;
        }
    }

    static boolean isValidPinFormat(String pin) {
        if (pin == null || pin.length() < 4 || pin.length() > 8) {
            return false;
        }
        for (int i = 0; i < pin.length(); i++) {
            char c = pin.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    /**
     * Set or replace the PIN. False if the PIN is not 4-8 digits
     * or is too guessable (see {@link #isWeakPin}).
     */
    static boolean setPin(Context context, String pin) {
        synchronized (STATE_LOCK) {
            return setPinLocked(context, pin);
        }
    }

    private static boolean setPinLocked(Context context, String pin) {
        if (!isValidPinFormat(pin) || isWeakPin(pin)) return false;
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
        recordSuccessLocked(context);
        markUnlockedLocked();
        return true;
    }

    /**
     * Verify a PIN. Serialised so parallel taps/threads cannot race
     * the attempt counter, and refused outright during a lockout.
     * Every failure (lock screen and settings alike) counts.
     */
    static boolean verify(Context context, String pin) {
        synchronized (STATE_LOCK) {
            return verifyLocked(context, pin);
        }
    }

    private static boolean verifyLocked(Context context, String pin) {
        if (!isEnabled(context)) return false;
        // Malformed input is not a guess at a 4-8 digit PIN; it
        // neither verifies nor feeds the lockout counter (and a
        // huge pasted string never reaches the iterated hash).
        if (!isValidPinFormat(pin)) return false;
        if (lockoutRemainingMs(context) > 0) return false;
        String salt = prefs(context).getString("salt", "");
        String hash = decrypt(prefs(context).getString("hash_enc", ""));
        if (salt.isEmpty() || hash.isEmpty()) return false;
        boolean ok = Native.verifyPin(pin, salt, hash);
        if (ok) recordSuccessLocked(context);
        else recordFailureLocked(context);
        return ok;
    }

    static boolean disable(Context context) {
        synchronized (STATE_LOCK) {
            return disableLocked(context);
        }
    }

    private static boolean disableLocked(Context context) {
        boolean saved = prefs(context).edit()
                .putBoolean("enabled", false)
                .putBoolean("biometric", false)
                .remove("salt")
                .remove("hash_enc")
                .commit();
        if (saved) {
            unlockedThisProcess = true;
            backgroundedAtElapsed = -1;
            externalActivityExpected = false;
            externalReturnPending = false;
            externalReturnPendingSinceElapsed = -1;
            recordSuccessLocked(context);
        }
        return saved;
    }

    /**
     * Call before launching an external activity (system camera,
     * share chooser, file picker): returning from it within
     * {@link #EXTERNAL_RETURN_WINDOW_MS} must not re-lock over
     * the capture/share flow it belongs to. The grace is spent
     * on return and expires if the return never happens;
     * backgrounding the app normally afterwards locks as usual.
     */
    static void beginExternalActivity() {
        synchronized (STATE_LOCK) {
            externalActivityExpected = true;
            externalLaunchedAtElapsed = SystemClock.elapsedRealtime();
        }
    }

    static void setLockShowing(boolean showing) {
        synchronized (STATE_LOCK) {
            lockShowing = showing;
        }
    }

    static void markUnlocked() {
        synchronized (STATE_LOCK) {
            markUnlockedLocked();
        }
    }

    private static void markUnlockedLocked() {
        unlockedThisProcess = true;
        backgroundedAtElapsed = -1;
        externalActivityExpected = false;
        externalReturnPending = false;
        externalReturnPendingSinceElapsed = -1;
    }

    /** Should the lock screen be shown before this activity is used? */
    static boolean shouldLock(Context context) {
        synchronized (STATE_LOCK) {
            return shouldLockLocked(context);
        }
    }

    private static boolean shouldLockLocked(Context context) {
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
        synchronized (STATE_LOCK) {
            if (installed) return;
            installed = true;
        }
        application.registerActivityLifecycleCallbacks(
                new Application.ActivityLifecycleCallbacks() {
                    @Override
                    public void onActivityStarted(Activity activity) {
                        synchronized (STATE_LOCK) {
                            startedActivities++;
                            if (activity instanceof LockActivity) return;
                            if (externalReturnPending) {
                                long pendingFor =
                                        SystemClock.elapsedRealtime()
                                                - externalReturnPendingSinceElapsed;
                                externalReturnPending = false;
                                externalActivityExpected = false;
                                long since = externalReturnPendingSinceElapsed;
                                externalReturnPendingSinceElapsed = -1;
                                if (pendingFor
                                        <= EXTERNAL_RETURN_WINDOW_MS) {
                                    backgroundedAtElapsed = -1;
                                    return;
                                }
                                // Grace expired while away: fall
                                // through to the normal timeout,
                                // measured from backgrounding.
                                backgroundedAtElapsed = since;
                            }
                            if (!lockShowing
                                    && shouldLockLocked(activity)) {
                                unlockedThisProcess = false;
                                lockShowing = true;
                                Intent lock = new Intent(
                                        activity, LockActivity.class);
                                lock.addFlags(
                                        Intent.FLAG_ACTIVITY_SINGLE_TOP);
                                activity.startActivity(lock);
                            }
                        }
                    }

                    @Override
                    public void onActivityStopped(Activity activity) {
                        synchronized (STATE_LOCK) {
                            startedActivities = Math.max(
                                    0, startedActivities - 1);
                            if (startedActivities == 0
                                    && !(activity
                                            instanceof LockActivity)) {
                                // Grace only when the app actually
                                // backgrounded for the external
                                // screen just launched; a stale flag
                                // (chooser that never stopped us)
                                // must not grant a free pass on a
                                // later backgrounding. The grace
                                // itself expires — see
                                // EXTERNAL_RETURN_WINDOW_MS.
                                if (externalActivityExpected
                                        && SystemClock.elapsedRealtime()
                                                - externalLaunchedAtElapsed
                                                < 10_000L) {
                                    externalReturnPending = true;
                                    externalReturnPendingSinceElapsed =
                                            SystemClock.elapsedRealtime();
                                } else {
                                    externalActivityExpected = false;
                                    externalReturnPending = false;
                                    externalReturnPendingSinceElapsed = -1;
                                    backgroundedAtElapsed =
                                            SystemClock.elapsedRealtime();
                                }
                            }
                        }
                    }

                    @Override public void onActivityCreated(
                            Activity a, Bundle b) {
                        // Keep the app out of screenshots/recents
                        // thumbnails from the first frame whenever
                        // the lock is on, not only once the lock
                        // screen itself appears.
                        if (isEnabled(a)) {
                            a.getWindow().addFlags(
                                    WindowManager.LayoutParams
                                            .FLAG_SECURE);
                        }
                    }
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

    private static boolean keyExists() {
        try {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            return store.containsAlias(KEY_ALIAS);
        } catch (Exception e) {
            return false;
        }
    }

    /** Existing key only; null when absent. Decryption uses this —
     *  it must never mint a replacement key. */
    private static SecretKey existingKey() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(KEY_ALIAS)) return null;
        KeyStore.Entry entry = store.getEntry(KEY_ALIAS, null);
        return entry instanceof KeyStore.SecretKeyEntry
                ? ((KeyStore.SecretKeyEntry) entry).getSecretKey()
                : null;
    }

    private static SecretKey key() throws Exception {
        SecretKey existing = existingKey();
        if (existing != null) return existing;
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
        // Encryption happens only when setting a PIN (an
        // authenticated settings action), so creating/replacing
        // the key here is correct — including replacing a key the
        // platform invalidated, which would otherwise make it
        // impossible to ever set a PIN again.
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key());
                return Base64.encodeToString(
                        cipher.getIV(), Base64.NO_WRAP) + ":"
                        + Base64.encodeToString(cipher.doFinal(
                                plain.getBytes(StandardCharsets.UTF_8)),
                                Base64.NO_WRAP);
            } catch (Exception e) {
                if (attempt == 0) {
                    try {
                        KeyStore store = KeyStore.getInstance(
                                "AndroidKeyStore");
                        store.load(null);
                        if (store.containsAlias(KEY_ALIAS)) {
                            store.deleteEntry(KEY_ALIAS);
                        }
                    } catch (Exception ignored) {
                        return "";
                    }
                }
            }
        }
        return "";
    }

    private static String decrypt(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        try {
            String[] parts = stored.split(":", -1);
            if (parts.length != 2) return "";
            SecretKey key = existingKey();
            if (key == null) return "";
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128,
                    Base64.decode(parts[0], Base64.NO_WRAP)));
            return new String(cipher.doFinal(
                    Base64.decode(parts[1], Base64.NO_WRAP)),
                    StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }
}
