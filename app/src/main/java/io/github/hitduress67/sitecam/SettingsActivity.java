package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.AdapterView;
import android.widget.TextView;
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
    private static final int REQ_PERMISSION = 41;

    private LinearLayout root;
    private boolean built;
    private boolean dialogShowing;
    /** Spinner listeners fire for the initial selection too. */
    private boolean initialising;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scroll.addView(root);
        setContentView(scroll);
        AppLock.install(getApplication());
        show();
        built = true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Refresh values changed elsewhere, but never rebuild under
        // an open dialog. Capture/lock controls save immediately
        // (see below), so there are no unsaved edits to lose.
        if (built && root != null && !dialogShowing) show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        if (requestCode == REQ_PERMISSION && root != null) show();
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    /** Immediate-save spinner: one save semantics for every control. */
    private void onSpinnerChosen(Spinner spinner,
                                 java.util.function.IntConsumer apply) {
        spinner.setOnItemSelectedListener(
                new AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(AdapterView<?> parent,
                            View view, int position, long id) {
                        if (!initialising) apply.accept(position);
                    }

                    @Override
                    public void onNothingSelected(AdapterView<?> parent) {}
                });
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
        initialising = true;
        root.removeAllViews();
        Ui.screenHeader(this, root, "Settings", v -> finish());
        root.addView(Ui.text(this,
                "You are " + CrewStore.describeCurrent(this),
                14, Ui.ACCENT));

        // Capture
        root.addView(Ui.sectionTitle(this, "Capture"));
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
        onSpinnerChosen(stampSpinner, position -> {
            if (!AppSettings.setStampFormat(this,
                    AppSettings.STAMP_FORMATS[position])) {
                toast("Could not save the stamp format.");
            }
        });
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
        // The grid only exists in the in-app camera; grey it out
        // (visibly disabled) when the system camera is chosen.
        grid.setEnabled(AppSettings.inAppCamera(this));
        grid.setAlpha(grid.isEnabled() ? 1f : 0.5f);
        grid.setOnCheckedChangeListener((button, checked) -> {
            if (!initialising
                    && !AppSettings.setCameraGrid(this, checked)) {
                toast("Could not save the grid setting.");
            }
        });
        root.addView(grid);
        onSpinnerChosen(cameraSpinner, position -> {
            boolean inApp = position == 0;
            if (!AppSettings.setInAppCamera(this, inApp)) {
                toast("Could not save the camera choice.");
            }
            grid.setEnabled(inApp);
            grid.setAlpha(inApp ? 1f : 0.5f);
        });
        root.addView(Ui.text(this, "Distance units (map)", 14, Ui.MUTED));
        Spinner unitsSpinner = spinner(new String[]{
                "Metric (m / km)", "Imperial (ft / mi)"},
                AppSettings.imperial(this) ? 1 : 0);
        unitsSpinner.setContentDescription("Distance units");
        onSpinnerChosen(unitsSpinner, position -> {
            if (!AppSettings.setImperial(this, position == 1)) {
                toast("Could not save the distance units.");
            }
        });
        root.addView(unitsSpinner);
        root.addView(Ui.text(this,
                "Capture settings save as soon as you change them.",
                13, Ui.MUTED));

        // Permissions: status, grant, and the system settings route.
        root.addView(Ui.sectionTitle(this, "Permissions"));
        permissionRow("Location (GPS stamp)",
                Manifest.permission.ACCESS_FINE_LOCATION);
        permissionRow("Camera", Manifest.permission.CAMERA);
        permissionRow("Microphone (video sound, voice notes)",
                Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33) {
            permissionRow("Notifications (upload progress)",
                    Manifest.permission.POST_NOTIFICATIONS);
        }
        root.addView(Ui.button(this, "Open Android app settings", v -> {
            try {
                startActivity(new Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                toast("Could not open Android settings.");
            }
        }));

        // Own server / branding / crew / data
        root.addView(Ui.sectionTitle(this, "Your server & company"));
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

        // Integrations: webhook to the user's own server. Export
        // formats (CSV/JSON/.ics) live on each project's Info tab
        // and in Data & storage; there is no marketplace/account.
        root.addView(Ui.text(this, "Integrations", 19, Ui.TEXT));
        root.addView(Ui.text(this,
                "SiteCam can POST a small JSON notification to a "
                        + "webhook URL on your own server when an "
                        + "upload completes or a report is generated "
                        + "— for your own scripts, home automation or "
                        + "job system. Nothing is sent anywhere else, "
                        + "and leaving the URL empty turns it off.",
                14, Ui.MUTED));
        if (CrewStore.isAdmin(this)) {
            EditText webhookUrl = Ui.field(this, root,
                    "Webhook URL (https://… on your server)",
                    Integrations.webhookUrl(this));
            webhookUrl.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_URI);
            EditText webhookSecret = Ui.field(this, root,
                    Integrations.webhookSecretSet(this)
                            ? "Signing secret (stored — leave blank "
                                    + "to keep it)"
                            : "Signing secret (optional)",
                    "");
            webhookSecret.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            root.addView(Ui.text(this,
                    "With a secret, each POST carries an "
                            + "X-SiteCam-Signature HMAC header your "
                            + "server can verify. The secret itself "
                            + "is encrypted on this phone and never "
                            + "sent. Plain http:// is allowed for a "
                            + "LAN server but is unencrypted.",
                    13, Ui.MUTED));
            root.addView(Ui.button(this, "Save webhook", v -> {
                String secret = webhookSecret.getText().toString();
                String error = Integrations.saveWebhook(this,
                        webhookUrl.getText().toString(),
                        // Blank means "keep the stored secret"
                        // unless the URL was cleared (turning off
                        // clears both, handled in Integrations).
                        secret.isEmpty() ? null : secret);
                toast(error == null
                        ? (Integrations.webhookConfigured(this)
                                ? "Webhook saved."
                                : "Webhook off.")
                        : error);
                if (error == null) show();
            }));
            if (Integrations.webhookSecretSet(this)) {
                root.addView(Ui.button(this, "Clear signing secret", v -> {
                    String error = Integrations.saveWebhook(this,
                            Integrations.webhookUrl(this), "");
                    toast(error == null
                            ? "Signing secret cleared." : error);
                    if (error == null) show();
                }));
            }
            root.addView(Ui.button(this, "Send test webhook", v -> {
                toast("Sending test webhook…");
                new Thread(() -> {
                    String error = Integrations.sendTestWebhook(this);
                    runOnUiThread(() -> toast(error == null
                            ? "Test webhook delivered (HTTP 2xx)."
                            : "Test webhook failed: " + error));
                }).start();
            }));
        } else {
            root.addView(Ui.text(this,
                    Integrations.webhookConfigured(this)
                            ? "A webhook is configured. Only an admin "
                                    + "profile can change it."
                            : "No webhook configured. Only an admin "
                                    + "profile can set one up.",
                    13, Ui.MUTED));
        }

        // App lock
        root.addView(Ui.sectionTitle(this, "App lock"));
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
        if (lockOn || CrewStore.isAdmin(this)) {
            root.addView(Ui.button(this,
                    lockOn ? "Change PIN" : "Set a PIN",
                    v -> pinDialog(lockOn)));
        } else {
            // A viewer/crew profile must not set the first PIN and
            // lock the admin out of their own phone.
            root.addView(Ui.text(this,
                    "Setting the app-lock PIN is admin-only for "
                            + "your current crew profile.",
                    13, Ui.MUTED));
        }
        if (lockOn) {
            if (LockActivity.biometricsAvailable(this)) {
                CheckBox biometric = new CheckBox(this);
                biometric.setText("Unlock with fingerprint / face");
                biometric.setTextColor(Ui.TEXT);
                biometric.setMinHeight(Ui.dp(this, 48));
                biometric.setChecked(AppLock.biometricEnabled(this));
                biometric.setOnCheckedChangeListener((button, checked) -> {
                    if (initialising) return;
                    // Changing how the lock opens needs the PIN,
                    // same as changing the PIN itself.
                    confirmPin("Confirm your PIN to turn biometric "
                            + "unlock " + (checked ? "on" : "off"),
                            () -> {
                                if (AppLock.setBiometricEnabled(
                                        this, checked)) {
                                    toast(checked
                                            ? "Biometric unlock on. "
                                                    + "Your PIN still works."
                                            : "Biometric unlock off.");
                                } else {
                                    toast("Could not save that.");
                                }
                                show();
                            },
                            () -> show());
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
            onSpinnerChosen(timeoutSpinner, position -> {
                int minutes = AppLock.TIMEOUT_MINUTES[position];
                if (minutes == AppLock.timeoutMinutes(this)) return;
                confirmPin("Confirm your PIN to change when SiteCam "
                        + "re-locks",
                        () -> {
                            if (AppLock.setTimeoutMinutes(this, minutes)) {
                                toast("Lock timeout saved.");
                            } else {
                                toast("Could not save that timeout.");
                            }
                            show();
                        },
                        () -> show());
            });
            root.addView(timeoutSpinner);
            root.addView(Ui.button(this, "Turn app lock off",
                    v -> disableLockDialog()));
        }

        // Help / about / onboarding
        root.addView(Ui.sectionTitle(this, "Help & about"));
        root.addView(Ui.button(this, "▶ Replay the welcome tour",
                v -> Onboarding.showReplay(this, () -> {
                    if (CrewStore.isAdmin(this)) {
                        openMain(MainActivity.EXTRA_OPEN_SERVER);
                    } else {
                        toast("Server setup is admin-only for your "
                                + "current crew profile. Captures stay "
                                + "on this phone until an admin connects "
                                + "a server.");
                    }
                })));
        root.addView(Ui.button(this, "❓ Help", v -> helpDialog()));
        root.addView(Ui.text(this,
                Native.version() + "\nYour site, your server. No "
                        + "account, no default cloud, no trackers: "
                        + "captures stay on this phone until you point "
                        + "SiteCam at a WebDAV, S3-compatible or HTTPS "
                        + "server you control.",
                14, Ui.MUTED));
        root.addView(Ui.button(this, "← Back", v -> finish()));
        initialising = false;
    }

    private void permissionRow(String label, String permission) {
        boolean granted = checkSelfPermission(permission)
                == PackageManager.PERMISSION_GRANTED;
        root.addView(Ui.listRow(this, granted ? "✓" : "○", label,
                granted ? "Allowed" : "Not allowed — tap to allow",
                granted ? null : v -> requestPermissions(
                        new String[]{permission}, REQ_PERMISSION)));
    }

    /**
     * PIN confirmation for lock-setting changes. The dialog stays
     * open with an error on a wrong PIN; attempts count towards
     * the same lockout as the lock screen.
     */
    private void confirmPin(String title, Runnable onConfirmed,
                            Runnable onCancelled) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText pin = pinField("Current PIN");
        TextView error = Ui.text(this, "", 14, Ui.DESTRUCTIVE);
        form.addView(pin);
        form.addView(error);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(form)
                .setPositiveButton("Confirm", null)
                .setNegativeButton("Cancel", (d, w) -> onCancelled.run())
                .setOnCancelListener(d -> onCancelled.run())
                .create();
        dialogShowing = true;
        dialog.setOnDismissListener(d -> dialogShowing = false);
        dialog.setOnShowListener(d -> dialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (AppLock.lockoutRemainingMs(this) > 0) {
                error.setText("Too many wrong PINs. Wait "
                        + (AppLock.lockoutRemainingMs(this) / 1000 + 1)
                        + " second(s) and try again.");
                return;
            }
            String entered = pin.getText().toString().trim();
            error.setText("Checking…");
            new Thread(() -> {
                boolean ok = AppLock.verify(this, entered);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (ok) {
                        dialog.dismiss();
                        onConfirmed.run();
                    } else {
                        pin.setText("");
                        error.setText("Wrong PIN. Try again.");
                    }
                });
            }).start();
        }));
        dialog.show();
    }

    private void openMain(String extra) {
        // No CLEAR_TOP and no finish(): Settings stays in the back
        // stack, so Back from the server/branding dialog returns
        // here instead of stranding the user on the project list.
        Intent intent = new Intent(this, MainActivity.class);
        intent.putExtra(extra, true);
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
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
        if (!changing && !CrewStore.isAdmin(this)) {
            toast("Setting the app-lock PIN is admin-only.");
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText current = changing ? pinField("Current PIN") : null;
        if (current != null) form.addView(current);
        EditText pin = pinField("New PIN (4-8 digits)");
        EditText confirm = pinField("Repeat new PIN");
        TextView error = Ui.text(this, "", 14, Ui.DESTRUCTIVE);
        form.addView(pin);
        form.addView(confirm);
        form.addView(error);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(changing ? "Change PIN" : "Set a PIN")
                .setMessage("The PIN is never stored — only a salted "
                        + "scrambled copy, kept encrypted on this phone. "
                        + "If you forget it, the lock cannot be opened "
                        + "from inside SiteCam.")
                .setView(form)
                .setPositiveButton("Save PIN", null)
                .setNegativeButton("Cancel", null)
                .create();
        dialogShowing = true;
        dialog.setOnDismissListener(d -> dialogShowing = false);
        // Override the positive button so validation errors keep
        // the dialog (and everything typed) instead of dismissing.
        dialog.setOnShowListener(d -> dialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String wanted = pin.getText().toString().trim();
            if (wanted.length() < 4 || wanted.length() > 8
                    || !wanted.chars().allMatch(c -> c >= '0' && c <= '9')) {
                error.setText("PIN must be 4-8 digits.");
                return;
            }
            if (!wanted.equals(confirm.getText().toString().trim())) {
                error.setText("PINs do not match. Type the same PIN "
                        + "twice.");
                return;
            }
            if (changing && AppLock.lockoutRemainingMs(this) > 0) {
                error.setText("Too many wrong PINs. Wait "
                        + (AppLock.lockoutRemainingMs(this) / 1000 + 1)
                        + " second(s) and try again.");
                return;
            }
            String currentPin = current == null ? ""
                    : current.getText().toString().trim();
            error.setText("Checking…");
            new Thread(() -> {
                boolean currentOk = !changing
                        || AppLock.verify(this, currentPin);
                boolean saved = currentOk && AppLock.setPin(this, wanted);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (!currentOk) {
                        if (current != null) current.setText("");
                        error.setText("Current PIN is wrong.");
                    } else if (!saved) {
                        error.setText("Could not save the PIN. "
                                + "Try again.");
                    } else {
                        dialog.dismiss();
                        toast("App lock PIN saved.");
                        show();
                    }
                });
            }).start();
        }));
        dialog.show();
    }

    private void disableLockDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText current = pinField("Current PIN");
        TextView error = Ui.text(this, "", 14, Ui.DESTRUCTIVE);
        form.addView(current);
        form.addView(error);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Turn app lock off?")
                .setView(form)
                .setPositiveButton("Turn off", null)
                .setNegativeButton("Cancel", null)
                .create();
        dialogShowing = true;
        dialog.setOnDismissListener(d -> dialogShowing = false);
        dialog.setOnShowListener(d -> dialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (AppLock.lockoutRemainingMs(this) > 0) {
                error.setText("Too many wrong PINs. Wait "
                        + (AppLock.lockoutRemainingMs(this) / 1000 + 1)
                        + " second(s) and try again.");
                return;
            }
            String entered = current.getText().toString().trim();
            error.setText("Checking…");
            new Thread(() -> {
                boolean ok = AppLock.verify(this, entered);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (!ok) {
                        current.setText("");
                        error.setText("Wrong PIN. Try again.");
                    } else if (!AppLock.disable(this)) {
                        error.setText("Could not turn the lock off. "
                                + "Try again.");
                    } else {
                        dialog.dismiss();
                        toast("App lock off.");
                        show();
                    }
                });
            }).start();
        }));
        dialog.show();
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
