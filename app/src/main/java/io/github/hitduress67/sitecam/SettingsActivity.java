package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Toast;

/**
 * Settings hub (0.6.0): stamp format, units, camera choice, app
 * lock, and one place linking to server, branding, crew and
 * data/storage — plus help/about and onboarding replay.
 */
public class SettingsActivity extends Activity {
    private LinearLayout root;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);
        setContentView(scroll);
        show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (root != null) show();
    }

    private Spinner spinner(String[] labels, int selected) {
        Spinner spinner = new Spinner(this);
        spinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, labels));
        spinner.setSelection(selected);
        spinner.setMinimumHeight(Ui.dp(this, 48));
        return spinner;
    }

    private void show() {
        root.removeAllViews();
        root.addView(Ui.text(this, "Settings", 26, Ui.TEXT));
        root.addView(Ui.text(this,
                "You are " + CrewStore.describeCurrent(this),
                14, Ui.ACCENT));

        // Capture
        root.addView(Ui.text(this, "Capture", 19, Ui.TEXT));
        root.addView(Ui.text(this, "Stamp format on new captures",
                14, Ui.MUTED));
        int stampIndex = 0;
        for (int i = 0; i < AppSettings.STAMP_FORMATS.length; i++) {
            if (AppSettings.STAMP_FORMATS[i]
                    .equals(AppSettings.stampFormat(this))) {
                stampIndex = i;
            }
        }
        Spinner stampSpinner = spinner(AppSettings.STAMP_LABELS, stampIndex);
        stampSpinner.setContentDescription("Stamp format");
        root.addView(stampSpinner);
        root.addView(Ui.text(this, "Camera", 14, Ui.MUTED));
        Spinner cameraSpinner = spinner(new String[]{
                "SiteCam camera (torch, zoom, grid)",
                "System camera app"},
                AppSettings.inAppCamera(this) ? 0 : 1);
        cameraSpinner.setContentDescription("Camera choice");
        root.addView(cameraSpinner);
        root.addView(Ui.text(this,
                "If the SiteCam camera ever fails, it falls back to "
                        + "the system camera automatically.",
                13, Ui.MUTED));
        CheckBox grid = new CheckBox(this);
        grid.setText("Rule-of-thirds grid in the SiteCam camera");
        grid.setTextColor(Ui.TEXT);
        grid.setMinHeight(Ui.dp(this, 48));
        grid.setChecked(AppSettings.cameraGrid(this));
        root.addView(grid);
        root.addView(Ui.text(this, "Distance units (map)", 14, Ui.MUTED));
        Spinner unitsSpinner = spinner(new String[]{
                "Metric (m / km)", "Imperial (ft / mi)"},
                AppSettings.imperial(this) ? 1 : 0);
        unitsSpinner.setContentDescription("Distance units");
        root.addView(unitsSpinner);
        root.addView(Ui.button(this, "Save capture settings", v -> {
            AppSettings.setStampFormat(this,
                    AppSettings.STAMP_FORMATS[
                            stampSpinner.getSelectedItemPosition()]);
            AppSettings.setInAppCamera(this,
                    cameraSpinner.getSelectedItemPosition() == 0);
            AppSettings.setCameraGrid(this, grid.isChecked());
            AppSettings.setImperial(this,
                    unitsSpinner.getSelectedItemPosition() == 1);
            Toast.makeText(this, "Settings saved.", Toast.LENGTH_SHORT).show();
        }));

        // Own server / branding / crew / data
        root.addView(Ui.text(this, "Your server & company", 19, Ui.TEXT));
        root.addView(Ui.text(this, ServerSettings.load(this).describe(),
                13, Ui.MUTED));
        if (CrewStore.isAdmin(this)) {
            root.addView(Ui.button(this, "⚙ Server settings (upload & sync)",
                    v -> openMain(MainActivity.EXTRA_OPEN_SERVER)));
            root.addView(Ui.button(this, "🏢 Company branding",
                    v -> openMain(MainActivity.EXTRA_OPEN_BRANDING)));
        } else {
            root.addView(Ui.text(this,
                    "Server and branding are admin-only for your "
                            + "current crew profile.",
                    13, Ui.MUTED));
        }
        root.addView(Ui.text(this, BrandingSettings.load(this).describe(this),
                13, Ui.MUTED));
        root.addView(Ui.button(this, "👥 Crew & roles", v ->
                startActivity(new Intent(this, CrewActivity.class))));
        root.addView(Ui.button(this, "💾 Data, backup & storage", v ->
                startActivity(new Intent(this, DataActivity.class))));

        // App lock
        root.addView(Ui.text(this, "App lock", 19, Ui.TEXT));
        boolean lockOn = AppLock.isEnabled(this);
        root.addView(Ui.text(this, lockOn
                ? "On — a PIN is required"
                        + (AppLock.biometricEnabled(this)
                                ? ", biometrics can unlock" : "")
                        + "."
                : "Off. A PIN (and optionally biometrics) can lock "
                        + "SiteCam when you leave it. It is a privacy "
                        + "screen for the app, not device encryption.",
                14, Ui.MUTED));
        root.addView(Ui.button(this,
                lockOn ? "Change PIN" : "Set a PIN",
                v -> pinDialog(lockOn)));
        if (lockOn) {
            if (LockActivity.biometricsAvailable(this)) {
                CheckBox biometric = new CheckBox(this);
                biometric.setText("Unlock with fingerprint / face");
                biometric.setTextColor(Ui.TEXT);
                biometric.setMinHeight(Ui.dp(this, 48));
                biometric.setChecked(AppLock.biometricEnabled(this));
                biometric.setOnCheckedChangeListener((button, checked) -> {
                    AppLock.setBiometricEnabled(this, checked);
                    Toast.makeText(this, checked
                            ? "Biometric unlock on. Your PIN still works."
                            : "Biometric unlock off.",
                            Toast.LENGTH_SHORT).show();
                });
                root.addView(biometric);
            } else {
                root.addView(Ui.text(this,
                        "Biometrics are not available or not set up on "
                                + "this device; the PIN is the unlock.",
                        13, Ui.MUTED));
            }
            root.addView(Ui.text(this, "Re-lock", 14, Ui.MUTED));
            int timeoutIndex = 2;
            for (int i = 0; i < AppLock.TIMEOUT_MINUTES.length; i++) {
                if (AppLock.TIMEOUT_MINUTES[i]
                        == AppLock.timeoutMinutes(this)) {
                    timeoutIndex = i;
                }
            }
            Spinner timeoutSpinner =
                    spinner(AppLock.TIMEOUT_LABELS, timeoutIndex);
            timeoutSpinner.setContentDescription("App lock timeout");
            root.addView(timeoutSpinner);
            root.addView(Ui.button(this, "Save lock timeout", v -> {
                AppLock.setTimeoutMinutes(this, AppLock.TIMEOUT_MINUTES[
                        timeoutSpinner.getSelectedItemPosition()]);
                Toast.makeText(this, "Lock timeout saved.",
                        Toast.LENGTH_SHORT).show();
            }));
            root.addView(Ui.button(this, "Turn app lock off",
                    v -> disableLockDialog()));
        }

        // Help / about / onboarding
        root.addView(Ui.text(this, "Help & about", 19, Ui.TEXT));
        root.addView(Ui.button(this, "▶ Replay the welcome tour",
                v -> Onboarding.show(this, null)));
        root.addView(Ui.button(this, "❓ Help", v -> helpDialog()));
        root.addView(Ui.text(this,
                Native.version() + "\nYour site, your server. No "
                        + "account, no default cloud, no trackers: "
                        + "captures stay on this phone until you point "
                        + "SiteCam at a WebDAV, S3-compatible or HTTPS "
                        + "server you control.",
                14, Ui.MUTED));
        root.addView(Ui.button(this, "← Back", v -> finish()));
    }

    private void openMain(String extra) {
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra(extra, true);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }

    private EditText pinField(String hint) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setContentDescription(hint);
        field.setTextColor(Ui.TEXT);
        field.setHintTextColor(Ui.MUTED);
        field.setMinHeight(Ui.dp(this, 48));
        field.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        return field;
    }

    private void pinDialog(boolean changing) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText current = changing ? pinField("Current PIN") : null;
        if (current != null) form.addView(current);
        EditText pin = pinField("New PIN (4-8 digits)");
        EditText confirm = pinField("Repeat new PIN");
        form.addView(pin);
        form.addView(confirm);
        new AlertDialog.Builder(this)
                .setTitle(changing ? "Change PIN" : "Set a PIN")
                .setMessage("The PIN is never stored — only a salted "
                        + "hash, encrypted with this phone's keystore. "
                        + "If you forget it, the lock cannot be opened "
                        + "from inside SiteCam.")
                .setView(form)
                .setPositiveButton("Save PIN", (dialog, which) -> {
                    String wanted = pin.getText().toString().trim();
                    if (!wanted.equals(confirm.getText().toString().trim())) {
                        Toast.makeText(this, "PINs do not match.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    new Thread(() -> {
                        boolean currentOk = !changing || AppLock.verify(
                                this, current.getText().toString().trim());
                        boolean saved = currentOk
                                && AppLock.setPin(this, wanted);
                        runOnUiThread(() -> {
                            Toast.makeText(this, !currentOk
                                    ? "Current PIN is wrong."
                                    : saved ? "App lock PIN saved."
                                            : "PIN must be 4-8 digits.",
                                    Toast.LENGTH_LONG).show();
                            show();
                        });
                    }).start();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void disableLockDialog() {
        EditText current = pinField("Current PIN");
        new AlertDialog.Builder(this)
                .setTitle("Turn app lock off?")
                .setView(current)
                .setPositiveButton("Turn off", (dialog, which) -> {
                    String pin = current.getText().toString().trim();
                    new Thread(() -> {
                        boolean ok = AppLock.verify(this, pin);
                        runOnUiThread(() -> {
                            if (ok) {
                                AppLock.disable(this);
                                Toast.makeText(this, "App lock off.",
                                        Toast.LENGTH_SHORT).show();
                            } else {
                                Toast.makeText(this, "Wrong PIN.",
                                        Toast.LENGTH_LONG).show();
                            }
                            show();
                        });
                    }).start();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void helpDialog() {
        new AlertDialog.Builder(this)
                .setTitle("SiteCam help")
                .setMessage(
                        "1. Create a project for the job.\n"
                        + "2. Capture photos, video and documents — each "
                        + "is stamped with time and GPS, hashed, and "
                        + "kept on this phone.\n"
                        + "3. Optionally point SiteCam at your own "
                        + "server (WebDAV, S3-compatible or HTTPS PUT) "
                        + "for auto-upload, two-way sync and share "
                        + "links. Without a server everything still "
                        + "works offline.\n"
                        + "4. Mark up, comment, fill forms, raise "
                        + "invoices, get sign-off, and send PDF/HTML "
                        + "reports.\n"
                        + "5. Find anything later with Search, Map, "
                        + "Timeline, filters, favourites and archive.\n\n"
                        + "Long-press a capture for comments, share "
                        + "link, favourite, cover photo, edit, markup "
                        + "and delete. Roles (admin/crew/client viewer) "
                        + "gate this phone's UI; your server's own "
                        + "permissions decide who can reach its files.")
                .setPositiveButton("Done", null)
                .show();
    }
}
