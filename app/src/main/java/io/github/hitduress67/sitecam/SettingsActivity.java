package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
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
    /** Label of the permission last requested, for the denied toast. */
    private String pendingPermissionLabel;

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
        if (requestCode == REQ_PERMISSION && root != null) {
            boolean denied = grantResults.length == 0
                    || grantResults[0]
                            != PackageManager.PERMISSION_GRANTED;
            if (denied && pendingPermissionLabel != null) {
                // Android may not show the prompt again; point at
                // the route that always works instead of silence.
                toast(pendingPermissionLabel + " is still off. "
                        + "Use “Open Android app settings” below "
                        + "to allow it.");
            }
            pendingPermissionLabel = null;
            show();
        }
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
        // Closed view uses the plain item layout (the dropdown
        // layout as closed view looked cramped and off-theme);
        // card background + 56dp height match Ui.field.
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(
                android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(selected);
        spinner.setBackground(Ui.rounded(this, Ui.CARD, 12,
                Ui.DIVIDER, 1));
        // Extra right padding leaves room for the chevron that
        // spinnerRow overlays (the card background replaced the
        // system dropdown arrow).
        spinner.setPadding(Ui.dp(this, 14), Ui.dp(this, 8),
                Ui.dp(this, 40), Ui.dp(this, 8));
        spinner.setMinimumHeight(Ui.dp(this, 56));
        return spinner;
    }

    /** Spinner plus a visible ▾ so it reads as a dropdown. */
    private FrameLayout spinnerRow(Spinner spinner) {
        FrameLayout row = new FrameLayout(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        row.setLayoutParams(lp);
        row.addView(spinner, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        TextView chevron = Ui.text(this, "▾", 20, Ui.MUTED);
        chevron.setPadding(0, 0, Ui.dp(this, 14), 0);
        chevron.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams chevronLp =
                new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT);
        chevronLp.gravity = android.view.Gravity.END
                | android.view.Gravity.CENTER_VERTICAL;
        row.addView(chevron, chevronLp);
        return row;
    }

    /** 48dp+ checkbox in the app's type/colour, blue tick. */
    private CheckBox checkBox(String label, boolean checked) {
        CheckBox box = new CheckBox(this);
        box.setText(label);
        box.setTextSize(16);
        box.setTextColor(Ui.TEXT);
        box.setButtonTintList(ColorStateList.valueOf(Ui.ACCENT));
        box.setMinHeight(Ui.dp(this, 52));
        box.setPadding(Ui.dp(this, 4), Ui.dp(this, 4),
                Ui.dp(this, 4), Ui.dp(this, 4));
        box.setChecked(checked);
        return box;
    }

    private void show() {
        initialising = true;
        root.removeAllViews();
        Ui.screenHeader(this, root, "Settings", v -> finish());
        root.addView(Ui.text(this,
                "You are " + CrewStore.describeCurrent(this),
                14, Ui.MUTED));

        // Capture
        root.addView(Ui.sectionTitle(this, "Capture"));
        root.addView(Ui.hint(this,
                "Changes here save as soon as you make them."));
        root.addView(Ui.formLabel(this, "Stamp on new photos"));
        int stampIndex = 0;
        for (int i = 0; i < AppSettings.STAMP_FORMATS.length; i++) {
            if (AppSettings.STAMP_FORMATS[i]
                    .equals(AppSettings.stampFormat(this))) {
                stampIndex = i;
            }
        }
        Spinner stampSpinner = spinner(AppSettings.STAMP_LABELS, stampIndex);
        stampSpinner.setContentDescription("Stamp on new photos");
        onSpinnerChosen(stampSpinner, position -> {
            if (!AppSettings.setStampFormat(this,
                    AppSettings.STAMP_FORMATS[position])) {
                toast("Could not save the stamp format.");
            }
        });
        root.addView(spinnerRow(stampSpinner));
        root.addView(Ui.formLabel(this, "Camera"));
        Spinner cameraSpinner = spinner(new String[]{
                "SiteCam camera (torch, zoom, grid)",
                "System camera app"},
                AppSettings.inAppCamera(this) ? 0 : 1);
        cameraSpinner.setContentDescription("Camera choice");
        root.addView(spinnerRow(cameraSpinner));
        root.addView(Ui.text(this,
                "If the SiteCam camera ever fails, it falls back to "
                        + "the system camera automatically.",
                13, Ui.MUTED));
        CheckBox grid = checkBox(
                "Show a grid in the SiteCam camera",
                AppSettings.cameraGrid(this));
        // The grid only exists in the in-app camera; grey it out
        // (visibly disabled) when the system camera is chosen.
        grid.setEnabled(AppSettings.inAppCamera(this));
        grid.setAlpha(grid.isEnabled() ? 1f : 0.7f);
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
            grid.setAlpha(inApp ? 1f : 0.7f);
        });
        root.addView(Ui.formLabel(this, "Distance units on the map"));
        Spinner unitsSpinner = spinner(new String[]{
                "Metric (m / km)", "Imperial (ft / mi)"},
                AppSettings.imperial(this) ? 1 : 0);
        unitsSpinner.setContentDescription("Distance units");
        onSpinnerChosen(unitsSpinner, position -> {
            if (!AppSettings.setImperial(this, position == 1)) {
                toast("Could not save the distance units.");
            }
        });
        root.addView(spinnerRow(unitsSpinner));

        // Permissions: status, grant, and the system settings route.
        root.addView(Ui.sectionTitle(this, "Permissions"));
        root.addView(Ui.hint(this,
                "Tap one that is off to allow it. These are only "
                        + "used on this phone."));
        permissionRow("Location (place stamp on photos)",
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
        boolean admin = CrewStore.isAdmin(this);
        // Rows, not emoji buttons with the status text floating
        // between them: each row carries its own current state.
        // Non-admins see the same rows without a chevron (admin
        // only), rather than the settings vanishing.
        root.addView(Ui.listRow(this, "⚙", "Server settings",
                ServerSettings.load(this).describe()
                        + (admin ? "" : " · Admin only"),
                admin ? v -> openMain(MainActivity.EXTRA_OPEN_SERVER)
                        : null));
        root.addView(Ui.listRow(this, "🏢", "Company branding",
                BrandingSettings.load(this).describe(this)
                        + (admin ? "" : " · Admin only"),
                admin ? v -> openMain(MainActivity.EXTRA_OPEN_BRANDING)
                        : null));
        root.addView(Ui.listRow(this, "👥", "Crew & roles",
                "Who can use SiteCam on this phone, and what they "
                        + "can do",
                v -> startActivity(new Intent(this, CrewActivity.class))));
        root.addView(Ui.listRow(this, "💾", "Data, backup & storage",
                "Back up, restore, and see how much space projects "
                        + "use",
                v -> startActivity(new Intent(this, DataActivity.class))));

        // Integrations: webhook to the user's own server. Export
        // formats (CSV/JSON/.ics) live on each project's Info tab
        // and in Data & storage; there is no marketplace/account.
        root.addView(Ui.sectionTitle(this, "Notify your server"));
        root.addView(Ui.text(this,
                "Advanced, and optional. SiteCam can send a short "
                        + "message to an address on your own server "
                        + "(a “webhook”) when an upload finishes or "
                        + "a report is made — handy for your own "
                        + "scripts or job system. Nothing is sent "
                        + "anywhere else, and leaving the address "
                        + "empty turns it off.",
                14, Ui.MUTED));
        if (CrewStore.isAdmin(this)) {
            EditText webhookUrl = Ui.field(this, root,
                    "Server address to notify (webhook URL)",
                    Integrations.webhookUrl(this));
            webhookUrl.setHint("https://… on your server");
            webhookUrl.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_URI);
            EditText webhookSecret = Ui.field(this, root,
                    Integrations.webhookSecretSet(this)
                            ? "Secret code (saved — leave blank to "
                                    + "keep it)"
                            : "Secret code (optional)",
                    "");
            webhookSecret.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            root.addView(Ui.text(this,
                    "A secret code lets your server check each "
                            + "message really came from SiteCam. It "
                            + "is stored encrypted on this phone and "
                            + "never sent. An http:// address works "
                            + "for a server at home or in the office, "
                            + "but is not encrypted.",
                    13, Ui.MUTED));
            root.addView(Ui.button(this, "Save", v -> {
                String secret = webhookSecret.getText().toString();
                String error = Integrations.saveWebhook(this,
                        webhookUrl.getText().toString(),
                        // Blank means "keep the stored secret"
                        // unless the URL was cleared (turning off
                        // clears both, handled in Integrations).
                        secret.isEmpty() ? null : secret);
                webhookUrl.setError(error);
                toast(error == null
                        ? (Integrations.webhookConfigured(this)
                                ? "Saved. Your server will be "
                                        + "notified from now on."
                                : "Notifications off.")
                        : error);
                if (error == null) show();
            }));
            if (Integrations.webhookSecretSet(this)) {
                root.addView(Ui.button(this, "Remove secret code", v -> {
                    String error = Integrations.saveWebhook(this,
                            Integrations.webhookUrl(this), "");
                    toast(error == null
                            ? "Secret code removed." : error);
                    if (error == null) show();
                }));
            }
            Button testButton = Ui.button(this,
                    "Send a test message", null);
            // Ui.button with no listener is disabled by design;
            // wire it here so it can disable itself while sending
            // (a second tap used to send a second test).
            Ui.setButtonEnabled(this, testButton, true, false);
            testButton.setOnClickListener(v -> {
                Ui.setButtonEnabled(this, testButton, false, false);
                testButton.setText("Sending test message…");
                testButton.setContentDescription(
                        "Sending test message");
                new Thread(() -> {
                    String error = Integrations.sendTestWebhook(this);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        Ui.setButtonEnabled(this, testButton,
                                true, false);
                        testButton.setText("Send a test message");
                        testButton.setContentDescription(
                                "Send a test message");
                        toast(error == null
                                ? "Test message delivered. Your "
                                        + "server answered."
                                : "Test message failed: " + error);
                    });
                }).start();
            });
            root.addView(testButton);
        } else {
            root.addView(Ui.text(this,
                    Integrations.webhookConfigured(this)
                            ? "Your server is being notified. Only "
                                    + "an admin profile can change "
                                    + "this."
                            : "Not set up. Only an admin profile "
                                    + "can set this up.",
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
                CheckBox biometric = checkBox(
                        "Unlock with fingerprint / face",
                        AppLock.biometricEnabled(this));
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
            root.addView(Ui.formLabel(this,
                    "Lock again after leaving SiteCam for"));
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
            root.addView(spinnerRow(timeoutSpinner));
            root.addView(Ui.destructiveButton(this, "Turn app lock off",
                    v -> disableLockDialog()));
        }

        // Help / about / onboarding
        root.addView(Ui.sectionTitle(this, "Help & about"));
        root.addView(Ui.listRow(this, "▶", "Welcome tour",
                "See the three intro screens again",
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
        root.addView(Ui.listRow(this, "?", "Help",
                "How SiteCam works, step by step",
                v -> helpDialog()));
        root.addView(Ui.text(this,
                Native.version() + "\nYour site, your server. No "
                        + "SiteCam account and no trackers: photos "
                        + "stay on this phone until you connect a "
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
                granted ? null : v -> {
                    pendingPermissionLabel = label;
                    requestPermissions(new String[]{permission},
                            REQ_PERMISSION);
                }));
    }

    /**
     * PIN confirmation for lock-setting changes. The dialog stays
     * open with an error on a wrong PIN; attempts count towards
     * the same lockout as the lock screen.
     */
    private void confirmPin(String title, Runnable onConfirmed,
                            Runnable onCancelled) {
        LinearLayout form = dialogForm();
        EditText pin = pinField("Current PIN");
        TextView error = errorLabel();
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
        field.setTextSize(16);
        field.setTextColor(Ui.TEXT);
        field.setHintTextColor(Ui.MUTED);
        // Same box as Ui.field; the bare underline field looked
        // like a different app inside these dialogs.
        field.setBackground(Ui.rounded(this, Ui.CARD, 12, Ui.DIVIDER, 1));
        field.setMinHeight(Ui.dp(this, 56));
        field.setPadding(Ui.dp(this, 14), Ui.dp(this, 10),
                Ui.dp(this, 14), Ui.dp(this, 10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        field.setLayoutParams(lp);
        field.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        return field;
    }

    /** Dialog form with the padding AlertDialog does not add. */
    private LinearLayout dialogForm() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(Ui.dp(this, 24), Ui.dp(this, 8),
                Ui.dp(this, 24), 0);
        return form;
    }

    /** Error line that takes no space until it has something to say. */
    private TextView errorLabel() {
        TextView error = Ui.text(this, "", 14, Ui.DESTRUCTIVE);
        error.setVisibility(View.GONE);
        error.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence t,
                    int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence t,
                    int start, int before, int count) {
                error.setVisibility(t.length() == 0
                        ? View.GONE : View.VISIBLE);
            }
            @Override public void afterTextChanged(Editable t) {}
        });
        return error;
    }

    private void pinDialog(boolean changing) {
        if (!changing && !CrewStore.isAdmin(this)) {
            toast("Setting the app-lock PIN is admin-only.");
            return;
        }
        LinearLayout form = dialogForm();
        EditText current = changing ? pinField("Current PIN") : null;
        if (current != null) form.addView(current);
        EditText pin = pinField("New PIN (4-8 digits)");
        EditText confirm = pinField("Repeat new PIN");
        TextView error = errorLabel();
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
            if (AppLock.isWeakPin(wanted)) {
                error.setText("That PIN is too guessable — avoid "
                        + "repeated or sequential digits.");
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
        LinearLayout form = dialogForm();
        EditText current = pinField("Current PIN");
        TextView error = errorLabel();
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
                        "1. Make a project for the job (Projects, "
                        + "bottom left).\n"
                        + "2. Tap the amber camera button in the "
                        + "middle to take photos and video. Each one "
                        + "is stamped with the time and place and "
                        + "kept on this phone — no signal needed.\n"
                        + "3. If you want, connect a server you own "
                        + "(More, then Server settings) and photos "
                        + "back up there by themselves. Without one, "
                        + "everything still works.\n"
                        + "4. In a project you can tick off "
                        + "checklists, fill in forms, draw on photos, "
                        + "comment, and make a report to send your "
                        + "client.\n"
                        + "5. Activity shows what happened lately; "
                        + "Reports gathers your reports; Search and "
                        + "the map find old photos fast.\n\n"
                        + "Press and hold a photo for comments, "
                        + "sharing, marking it a favourite, drawing "
                        + "on it and deleting it. Crew roles (admin, "
                        + "crew, client viewer) control what each "
                        + "person can do on this phone.")
                .setPositiveButton("Done", null)
                .show();
    }
}
