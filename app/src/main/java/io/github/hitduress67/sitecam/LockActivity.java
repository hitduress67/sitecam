package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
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
        AppLock.install(getApplication());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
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
        root.addView(status);

        unlockButton = Ui.primaryButton(this, "Unlock", v -> tryPin());
        root.addView(unlockButton);
        if (AppLock.biometricEnabled(this) && biometricsAvailable(this)) {
            root.addView(Ui.button(this, "Use fingerprint / face",
                    v -> promptBiometric()));
        }
        if (AppLock.hashUnreadable(this)) {
            // The keystore key is gone, so the PIN can never verify.
            // Offer the documented recovery instead of a dead end.
            status.setText("This phone's lock key was invalidated "
                    + "(for example by a lock-screen change), so the "
                    + "PIN can no longer be checked.");
            root.addView(Ui.destructiveButton(this,
                    "Reset app lock…", v -> confirmResetAfterKeyLoss()));
        }
        setContentView(scroll);
        pinField.requestFocus();
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        refreshLockout();

        if (AppLock.biometricEnabled(this) && biometricsAvailable(this)
                && AppLock.lockoutRemainingMs(this) == 0) {
            promptBiometric();
        }
    }

    private void confirmResetAfterKeyLoss() {
        new AlertDialog.Builder(this)
                .setTitle("Reset app lock?")
                .setMessage("The stored PIN check can no longer be "
                        + "decrypted on this phone, so it can never "
                        + "pass. Resetting removes the app lock only — "
                        + "your projects, captures and server settings "
                        + "are untouched. You can set a new PIN in "
                        + "Settings afterwards.")
                .setPositiveButton("Reset app lock", (d, w) -> {
                    if (AppLock.resetAfterKeyLoss(this)) {
                        Toast.makeText(this, "App lock reset.",
                                Toast.LENGTH_LONG).show();
                        unlock();
                    } else {
                        status.setText("Reset failed — the PIN check "
                                + "is readable again; enter your PIN.");
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Show/enforce the attempt-limiting lockout, ticking down. */
    private void refreshLockout() {
        if (lockoutTicker != null) handler.removeCallbacks(lockoutTicker);
        long remaining = AppLock.lockoutRemainingMs(this);
        boolean lockedOut = remaining > 0;
        Ui.setButtonEnabled(this, unlockButton, !lockedOut && !verifying,
                false);
        pinField.setEnabled(!lockedOut);
        if (lockedOut) {
            long seconds = (remaining + 999) / 1000;
            status.setText("Too many wrong PINs. Try again in "
                    + seconds + " second(s).");
            lockoutTicker = this::refreshLockout;
            handler.postDelayed(lockoutTicker, 1000);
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
                    pinField.setText("");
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
        if (Build.VERSION.SDK_INT < 28) return;
        try {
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
                            if (!isFinishing() && !isDestroyed()) unlock();
                        }

                        @Override
                        public void onAuthenticationError(int errorCode,
                                                          CharSequence message) {
                            if (isFinishing() || isDestroyed()) return;
                            status.setText("Biometrics unavailable: "
                                    + message + " — enter your PIN.");
                        }

                        @Override
                        public void onAuthenticationFailed() {
                            if (isFinishing() || isDestroyed()) return;
                            status.setText("Not recognised. Try again, "
                                    + "or enter your PIN.");
                        }
                    });
        } catch (Exception e) {
            status.setText("Biometrics unavailable — enter your PIN.");
        }
    }

    private void unlock() {
        if (cancellation != null) cancellation.cancel();
        AppLock.markUnlocked();
        Toast.makeText(this, "Unlocked.", Toast.LENGTH_SHORT).show();
        finish();
    }

    @Override
    protected void onPause() {
        super.onPause();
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
