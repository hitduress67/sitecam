package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.Executor;

/**
 * App-lock screen (0.6.0): PIN entry, with framework
 * {@link BiometricPrompt} when the user has enabled it and the
 * device reports biometrics available. BiometricPrompt exists from
 * API 28; availability is checked with FingerprintManager on API 28,
 * {@code BiometricManager.canAuthenticate()} on API 29, and the
 * authenticator-flags overload from API 30. The PIN always remains
 * as the fallback, with attempt limiting/backoff in {@link AppLock}.
 * Back sends the app to the background rather than revealing what
 * is underneath. FLAG_SECURE keeps the screen (and the app behind
 * it in recents) out of screenshots while locked.
 */
public class LockActivity extends Activity {
    private EditText pinField;
    private TextView status;
    private Button unlockButton;
    private CancellationSignal cancellation;
    private boolean verifying;
    private boolean biometricPrompting;
    private boolean lockoutStatusShown;
    private static final int REQ_DEVICE_CREDENTIAL = 4101;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable lockoutTicker;

    /** True when framework biometrics can be offered on this device. */
    static boolean biometricsAvailable(Activity activity) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                BiometricManager manager =
                        activity.getSystemService(BiometricManager.class);
                return manager != null
                        && manager.canAuthenticate(
                                BiometricManager.Authenticators
                                        .BIOMETRIC_WEAK)
                                == BiometricManager.BIOMETRIC_SUCCESS;
            }
            if (Build.VERSION.SDK_INT == 29) {
                BiometricManager manager =
                        activity.getSystemService(BiometricManager.class);
                return manager != null
                        && manager.canAuthenticate()
                                == BiometricManager.BIOMETRIC_SUCCESS;
            }
            if (Build.VERSION.SDK_INT == 28) {
                // BiometricManager arrived in API 29; on 28 the
                // (deprecated) FingerprintManager is the check. It was
                // removed from newer SDKs, so reach it reflectively —
                // a direct reference no longer compiles.
                Object manager = activity.getSystemService("fingerprint");
                if (manager == null) return false;
                Class<?> cls = manager.getClass();
                boolean hardware = (Boolean) cls
                        .getMethod("isHardwareDetected").invoke(manager);
                boolean enrolled = (Boolean) cls
                        .getMethod("hasEnrolledFingerprints")
                        .invoke(manager);
                return hardware && enrolled;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Secure from the first frame, before any content exists.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        AppLock.install(getApplication());
        if (!AppLock.isEnabled(this)) {
            AppLock.markUnlocked();
            finish();
            return;
        }
        AppLock.setLockShowing(true);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(Ui.dp(this, 24), Ui.dp(this, 48),
                Ui.dp(this, 24), Ui.dp(this, 32));
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(root);

        TextView title = Ui.text(this, "🔒 SiteCam is locked", 26, Ui.TEXT);
        title.setGravity(Gravity.CENTER);
        root.addView(title);
        root.addView(Ui.text(this,
                "Enter your PIN to continue. Your projects stay on this "
                        + "phone and your own server either way.",
                15, Ui.MUTED));

        pinField = new EditText(this);
        pinField.setHint("PIN (4-8 digits)");
        pinField.setContentDescription("App lock PIN");
        pinField.setTextColor(Ui.TEXT);
        pinField.setHintTextColor(Ui.MUTED);
        pinField.setMinHeight(Ui.dp(this, 56));
        pinField.setGravity(Gravity.CENTER);
        pinField.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        // PINs are 4-8 digits; cap entry so a pasted string can
        // never reach the iterated hash at full length.
        pinField.setFilters(new InputFilter[]{
                new InputFilter.LengthFilter(8)});
        pinField.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence t,
                    int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence t,
                    int start, int before, int count) {
                // Stale "wrong PIN" text must not sit under a
                // fresh attempt.
                if (t.length() > 0 && !verifying
                        && AppLock.lockoutRemainingMs(
                                LockActivity.this) == 0) {
                    status.setText("");
                }
            }
            @Override public void afterTextChanged(Editable t) {}
        });
        pinField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        pinField.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                tryPin();
                return true;
            }
            return false;
        });
        root.addView(pinField);

        status = Ui.text(this, "", 14, Ui.ACCENT);
        status.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(status);

        unlockButton = Ui.primaryButton(this, "Unlock", v -> tryPin());
        root.addView(unlockButton);
        if (AppLock.biometricEnabled(this) && biometricsAvailable(this)) {
            root.addView(Ui.button(this, "Use fingerprint / face",
                    v -> promptBiometric()));
        }
        if (AppLock.hashUnreadable(this)) {
            // The PIN can never verify again. Say which failure it
            // is, disable PIN entry (attempts would only feed the
            // lockout), and offer recovery that requires proving
            // control of the phone — never an unauthenticated
            // reset anyone holding the phone could tap.
            int state = AppLock.hashState(this);
            status.setText(state == AppLock.HASH_CORRUPT
                    ? "The stored PIN check is damaged, so the PIN "
                            + "can no longer be verified."
                    : "This phone's lock key was invalidated (for "
                            + "example by a lock-screen change), so "
                            + "the PIN can no longer be checked.");
            pinField.setEnabled(false);
            Ui.setButtonEnabled(this, unlockButton, false, false);
            root.addView(Ui.text(this,
                    "Resetting needs your phone's own lock "
                            + "(fingerprint, face, PIN, pattern or "
                            + "password) so nobody else holding this "
                            + "phone can remove the app lock. Your "
                            + "projects are not touched.",
                    14, Ui.MUTED));
            root.addView(Ui.destructiveButton(this,
                    "Reset app lock…", v -> confirmResetAfterKeyLoss()));
        }
        setContentView(scroll);
        pinField.requestFocus();
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        refreshLockout();

        if (AppLock.biometricEnabled(this) && biometricsAvailable(this)
                && !AppLock.hashUnreadable(this)
                && AppLock.lockoutRemainingMs(this) == 0) {
            promptBiometric();
        }
    }

    private void confirmResetAfterKeyLoss() {
        if (!AppLock.isDeviceSecure(this)
                && !biometricsAvailable(this)) {
            // Nothing on this phone can prove who is holding it,
            // so there is no safe in-app reset. Setting a phone
            // lock first creates that proof; then this reset can
            // authenticate against it.
            new AlertDialog.Builder(this)
                    .setTitle("Set a phone lock first")
                    .setMessage("This phone has no lock screen, so "
                            + "SiteCam cannot tell you from anyone "
                            + "else holding the phone, and will not "
                            + "remove the app lock without that "
                            + "proof. Set a phone PIN, pattern or "
                            + "password in Android Settings, come "
                            + "back, and reset will ask for it. "
                            + "Your projects are untouched either way.")
                    .setPositiveButton("Open phone lock settings",
                            (d, w) -> {
                                AppLock.beginExternalActivity();
                                try {
                                    startActivity(new Intent(
                                            Settings
                                                    .ACTION_SECURITY_SETTINGS));
                                } catch (Exception e) {
                                    status.setText("Open Android "
                                            + "Settings, then Security, "
                                            + "to set a phone lock.");
                                }
                            })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Reset app lock?")
                .setMessage("The stored PIN check can no longer be "
                        + "verified on this phone, so it can never "
                        + "pass. You will be asked for your phone's "
                        + "own lock to prove this is your phone. "
                        + "Resetting removes the app lock only — "
                        + "your projects, captures and server settings "
                        + "are untouched. You can set a new PIN in "
                        + "Settings afterwards.")
                .setPositiveButton("Continue",
                        (d, w) -> authenticateForReset())
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * Prove control of the phone before resetting the app lock:
     * biometrics-or-device-credential prompt on API 30+, the
     * system confirm-credential screen before that (and as the
     * fallback whenever the prompt cannot run).
     */
    private void authenticateForReset() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Executor executor = runnable -> runOnUiThread(runnable);
                cancellation = new CancellationSignal();
                biometricPrompting = true;
                new BiometricPrompt.Builder(this)
                        .setTitle("Reset SiteCam app lock")
                        .setSubtitle("Confirm it's your phone")
                        .setAllowedAuthenticators(
                                BiometricManager.Authenticators
                                        .BIOMETRIC_WEAK
                                        | BiometricManager.Authenticators
                                                .DEVICE_CREDENTIAL)
                        .build()
                        .authenticate(cancellation, executor,
                                new BiometricPrompt
                                        .AuthenticationCallback() {
                                    @Override
                                    public void onAuthenticationSucceeded(
                                            BiometricPrompt
                                                    .AuthenticationResult r) {
                                        biometricPrompting = false;
                                        if (!isFinishing()
                                                && !isDestroyed()) {
                                            finishResetAfterKeyLoss();
                                        }
                                    }

                                    @Override
                                    public void onAuthenticationError(
                                            int code, CharSequence msg) {
                                        biometricPrompting = false;
                                        if (isFinishing()
                                                || isDestroyed()) return;
                                        status.setText("Reset not "
                                                + "confirmed — the app "
                                                + "lock is unchanged.");
                                    }

                                    @Override
                                    public void onAuthenticationFailed() {
                                        if (isFinishing()
                                                || isDestroyed()) return;
                                        status.setText("Not recognised. "
                                                + "Try again.");
                                    }
                                });
                return;
            } catch (Exception ignored) {
                biometricPrompting = false;
                // Fall through to the credential screen.
            }
        }
        Intent intent = AppLock.deviceCredentialIntent(this,
                "Reset SiteCam app lock",
                "Confirm your phone lock to remove the app lock");
        if (intent == null) {
            status.setText("No phone lock is set, so the reset "
                    + "cannot be confirmed on this phone yet.");
            return;
        }
        AppLock.beginExternalActivity();
        startActivityForResult(intent, REQ_DEVICE_CREDENTIAL);
    }

    private void finishResetAfterKeyLoss() {
        if (AppLock.resetAfterKeyLoss(this, true)) {
            Toast.makeText(this, "App lock reset.",
                    Toast.LENGTH_LONG).show();
            unlock();
        } else {
            status.setText("Reset failed — the PIN check is "
                    + "readable again; enter your PIN.");
            pinField.setEnabled(true);
            Ui.setButtonEnabled(this, unlockButton, true, false);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_DEVICE_CREDENTIAL) return;
        if (resultCode == RESULT_OK) {
            finishResetAfterKeyLoss();
        } else {
            status.setText("Reset not confirmed — the app lock "
                    + "is unchanged.");
        }
    }

    /** Show/enforce the attempt-limiting lockout, ticking down. */
    private void refreshLockout() {
        if (lockoutTicker != null) handler.removeCallbacks(lockoutTicker);
        long remaining = AppLock.lockoutRemainingMs(this);
        boolean lockedOut = remaining > 0;
        boolean unreadable = AppLock.hashUnreadable(this);
        Ui.setButtonEnabled(this, unlockButton,
                !lockedOut && !verifying && !unreadable, false);
        pinField.setEnabled(!lockedOut && !unreadable);
        if (lockedOut) {
            lockoutStatusShown = true;
            long seconds = (remaining + 999) / 1000;
            status.setText("Too many wrong PINs. Try again in "
                    + seconds + " second(s).");
            lockoutTicker = this::refreshLockout;
            handler.postDelayed(lockoutTicker, 1000);
        } else if (lockoutStatusShown) {
            // Lockout over: clear the stale countdown text.
            lockoutStatusShown = false;
            if (!unreadable) status.setText("");
            pinField.requestFocus();
        }
    }

    private void tryPin() {
        if (verifying) return;
        if (AppLock.lockoutRemainingMs(this) > 0) {
            refreshLockout();
            return;
        }
        String pin = pinField.getText().toString().trim();
        if (pin.isEmpty()) {
            status.setText("Enter your PIN first.");
            return;
        }
        if (!AppLock.isValidPinFormat(pin)) {
            status.setText("PINs are 4-8 digits.");
            return;
        }
        pinField.setText("");
        // Hashing is iterated in the core; keep it off the UI thread.
        // One attempt at a time: parallel taps must not race the
        // attempt counter.
        verifying = true;
        Ui.setButtonEnabled(this, unlockButton, false, false);
        status.setText("Checking…");
        new Thread(() -> {
            boolean ok = AppLock.verify(this, pin);
            runOnUiThread(() -> {
                verifying = false;
                if (isFinishing() || isDestroyed()) return;
                if (ok) {
                    unlock();
                } else {
                    pinField.requestFocus();
                    if (AppLock.lockoutRemainingMs(this) > 0) {
                        refreshLockout();
                    } else {
                        int left = Math.max(0, 5
                                - AppLock.failedAttempts(this));
                        status.setText("Wrong PIN. Try again."
                                + (left > 0 && left <= 2
                                        ? " " + left + " attempt(s) "
                                                + "before a wait."
                                        : ""));
                        Ui.setButtonEnabled(this, unlockButton, true,
                                false);
                    }
                }
            });
        }).start();
    }

    private void promptBiometric() {
        if (Build.VERSION.SDK_INT < 28 || biometricPrompting
                || verifying) {
            return;
        }
        if (AppLock.lockoutRemainingMs(this) > 0) {
            // Same lockout as PIN entry: biometrics are not a
            // way around a PIN lockout, or vice versa.
            refreshLockout();
            return;
        }
        try {
            biometricPrompting = true;
            Executor executor = runnable -> runOnUiThread(runnable);
            cancellation = new CancellationSignal();
            BiometricPrompt.Builder builder =
                    new BiometricPrompt.Builder(this)
                            .setTitle("Unlock SiteCam")
                            .setSubtitle("Use your fingerprint or face, "
                                    + "or your PIN")
                            .setNegativeButton("Use PIN", executor,
                                    (dialog, which) -> status.setText(
                                            "Enter your PIN instead."));
            if (Build.VERSION.SDK_INT >= 30) {
                builder.setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK);
            }
            builder.build().authenticate(cancellation, executor,
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(
                                BiometricPrompt.AuthenticationResult result) {
                            biometricPrompting = false;
                            if (isFinishing() || isDestroyed()) return;
                            AppLock.recordBiometricSuccess(
                                    LockActivity.this);
                            if (AppLock.hashUnreadable(
                                    LockActivity.this)) {
                                // Authenticated, and the PIN can
                                // never verify: reset the broken
                                // lock instead of returning to it
                                // at the next lock.
                                finishResetAfterKeyLoss();
                            } else {
                                unlock();
                            }
                        }

                        @Override
                        public void onAuthenticationError(int errorCode,
                                                          CharSequence message) {
                            biometricPrompting = false;
                            if (isFinishing() || isDestroyed()) return;
                            if (errorCode == BiometricPrompt
                                            .BIOMETRIC_ERROR_USER_CANCELED
                                    || errorCode == 13
                                            // BIOMETRIC_ERROR_NEGATIVE_BUTTON
                                            // (no framework constant)
                                    || errorCode == BiometricPrompt
                                            .BIOMETRIC_ERROR_CANCELED) {
                                status.setText("Enter your PIN instead.");
                                return;
                            }
                            if (errorCode == BiometricPrompt
                                            .BIOMETRIC_ERROR_LOCKOUT
                                    || errorCode == BiometricPrompt
                                            .BIOMETRIC_ERROR_LOCKOUT_PERMANENT) {
                                AppLock.noteBiometricLockout(
                                        LockActivity.this);
                                refreshLockout();
                                return;
                            }
                            status.setText("Biometrics unavailable — "
                                    + "enter your PIN.");
                        }

                        @Override
                        public void onAuthenticationFailed() {
                            if (isFinishing() || isDestroyed()) return;
                            // Failed scans feed the same counter
                            // as wrong PINs.
                            AppLock.recordBiometricFailure(
                                    LockActivity.this);
                            if (AppLock.lockoutRemainingMs(
                                    LockActivity.this) > 0) {
                                if (cancellation != null) {
                                    cancellation.cancel();
                                }
                                biometricPrompting = false;
                                refreshLockout();
                            } else {
                                status.setText("Not recognised. "
                                        + "Try again, or enter your PIN.");
                            }
                        }
                    });
        } catch (Exception e) {
            biometricPrompting = false;
            status.setText("Biometrics unavailable — enter your PIN.");
        }
    }

    private void unlock() {
        biometricPrompting = false;
        if (cancellation != null) cancellation.cancel();
        AppLock.markUnlocked();
        Toast.makeText(this, "Unlocked.", Toast.LENGTH_SHORT).show();
        finish();
    }

    @Override
    protected void onPause() {
        super.onPause();
        biometricPrompting = false;
        if (cancellation != null) cancellation.cancel();
    }

    @Override
    protected void onDestroy() {
        if (lockoutTicker != null) handler.removeCallbacks(lockoutTicker);
        AppLock.setLockShowing(false);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        // Do not reveal the app underneath; background the whole task.
        moveTaskToBack(true);
    }
}
