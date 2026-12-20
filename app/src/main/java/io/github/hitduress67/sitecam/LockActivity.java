package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.Executor;

/**
 * App-lock screen (0.6.0): PIN entry, with framework
 * {@link BiometricPrompt} (API 28+, no AndroidX) when the user has
 * enabled it and the device reports biometrics available. The PIN
 * always remains as the fallback. Back sends the app to the
 * background rather than revealing what is underneath.
 */
public class LockActivity extends Activity {
    private EditText pinField;
    private TextView status;
    private CancellationSignal cancellation;

    /** True when framework biometrics can be offered on this device. */
    static boolean biometricsAvailable(Activity activity) {
        if (Build.VERSION.SDK_INT < 29) return false;
        try {
            BiometricManager manager =
                    activity.getSystemService(BiometricManager.class);
            return manager != null
                    && manager.canAuthenticate()
                            == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!AppLock.isEnabled(this)) {
            AppLock.markUnlocked();
            finish();
            return;
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 96, 48, 48);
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
        root.addView(pinField);

        status = Ui.text(this, "", 14, Ui.ACCENT);
        root.addView(status);

        root.addView(Ui.button(this, "Unlock", v -> tryPin()));
        if (AppLock.biometricEnabled(this) && biometricsAvailable(this)) {
            root.addView(Ui.button(this, "Use fingerprint / face",
                    v -> promptBiometric()));
        }
        setContentView(scroll);

        if (AppLock.biometricEnabled(this) && biometricsAvailable(this)) {
            promptBiometric();
        }
    }

    private void tryPin() {
        String pin = pinField.getText().toString().trim();
        if (pin.isEmpty()) {
            status.setText("Enter your PIN first.");
            return;
        }
        // Hashing is iterated in the core; keep it off the UI thread.
        status.setText("Checking…");
        new Thread(() -> {
            boolean ok = AppLock.verify(this, pin);
            runOnUiThread(() -> {
                if (ok) {
                    unlock();
                } else {
                    pinField.setText("");
                    status.setText("Wrong PIN. Try again.");
                }
            });
        }).start();
    }

    private void promptBiometric() {
        if (Build.VERSION.SDK_INT < 28) return;
        try {
            Executor executor = runnable -> runOnUiThread(runnable);
            cancellation = new CancellationSignal();
            BiometricPrompt prompt = new BiometricPrompt.Builder(this)
                    .setTitle("Unlock SiteCam")
                    .setSubtitle("Use your fingerprint or face, or your PIN")
                    .setNegativeButton("Use PIN", executor,
                            (dialog, which) -> status.setText(
                                    "Enter your PIN instead."))
                    .build();
            prompt.authenticate(cancellation, executor,
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(
                                BiometricPrompt.AuthenticationResult result) {
                            unlock();
                        }

                        @Override
                        public void onAuthenticationError(int errorCode,
                                                          CharSequence message) {
                            status.setText("Biometrics unavailable: "
                                    + message + " — enter your PIN.");
                        }

                        @Override
                        public void onAuthenticationFailed() {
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
    public void onBackPressed() {
        // Do not reveal the app underneath; background the whole task.
        moveTaskToBack(true);
    }
}
