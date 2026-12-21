package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.Settings;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.Executor;

/**
 * Crew profiles (0.5.0): local names, roles and colours, current
 * user selection. No accounts — profiles live on this phone and
 * travel as a snapshot inside project.json on the user's server.
 */
public class CrewActivity extends Activity {
    private LinearLayout root;
    private static final int REQ_RECOVER_ADMIN = 4102;
    private CancellationSignal recoveryCancellation;

    private static final String[] COLOUR_NAMES = {
            "Orange", "Blue", "Green", "Red",
            "Purple", "Teal", "Amber", "Dark orange"};

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (AppLock.isEnabled(this)) {
            getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_SECURE);
        }
        AppLock.install(getApplication());
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pagePadding(this, root);
        scroll.addView(root);
        setContentView(scroll);
        show();
    }

    private void show() {
        root.removeAllViews();
        Ui.screenHeader(this, root, "Crew & roles", v -> finish());
        root.addView(Ui.text(this,
                "Who is using this phone? There are no SiteCam "
                        + "accounts — pick your name so captures, "
                        + "comments and forms are stamped with it. "
                        + "Admin can change everything, crew can "
                        + "capture and edit, and a client viewer can "
                        + "only look. Roles only control this phone: "
                        + "they do not lock your server folder.",
                14, Ui.MUTED));
        TextView youAre = Ui.text(this,
                "You are: " + CrewStore.describeCurrent(this), 16, Ui.ACCENT);
        youAre.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(youAre);
        boolean admin = CrewStore.isAdmin(this);
        if (CrewStore.recoveredFromCorrupt(this)) {
            root.addView(Ui.text(this,
                    "Your saved crew list was damaged, so SiteCam "
                            + "started with a read-only profile "
                            + "instead of guessing who the admin is. "
                            + "The damaged file was kept aside on "
                            + "this phone. Confirm your phone's own "
                            + "lock to restore admin access.",
                    14, Ui.DESTRUCTIVE));
        }
        if (!admin) {
            // Downgrade/corruption recovery: profiles cannot
            // switch up, but the phone's owner can prove control
            // of the phone itself. Someone handed this phone as a
            // viewer does not know the phone lock, so this is not
            // a profile-escalation path for them.
            root.addView(Ui.button(this, "Recover admin access…",
                    v -> confirmRecoverAdmin()));
        }
        String currentId = CrewStore.currentId(this);
        for (JSONObject member : CrewStore.members(this)) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int chipColour = CrewStore.colourOf(member);
            TextView chip = Ui.text(this,
                    "  " + Native.initials(member.optString("name")) + "  ",
                    16, contrastingText(chipColour));
            chip.setBackgroundColor(chipColour);
            chip.setContentDescription(member.optString("name")
                    + ", " + CrewStore.roleLabel(
                            member.optString("role")));
            row.addView(chip);
            boolean isCurrent = currentId.equals(member.optString("id"));
            TextView label = Ui.text(this,
                    "  " + member.optString("name") + " · "
                            + CrewStore.roleLabel(member.optString("role"))
                            + (isCurrent ? " · current user" : ""),
                    16, Ui.TEXT);
            row.addView(label);
            root.addView(row);
            if (!isCurrent) {
                // Switching profiles must not escalate privilege:
                // a client viewer handed this phone cannot become
                // crew/admin by tapping "Act as". Switching to an
                // equal/lower role is fine (shared crew phone).
                boolean mayAct = CrewStore.roleRank(
                        member.optString("role"))
                        <= CrewStore.roleRank(
                                CrewStore.currentRole(this));
                if (mayAct) {
                    root.addView(Ui.button(this,
                            "Act as " + member.optString("name"),
                            v -> confirmSetCurrent(member)));
                }
            }
            if (admin) {
                root.addView(Ui.button(this,
                        "Edit " + member.optString("name"),
                        v -> editDialog(member)));
            }
        }
        if (admin) {
            root.addView(Ui.primaryButton(this, "+ Add crew member",
                    v -> editDialog(null)));
        } else {
            root.addView(Ui.text(this,
                    "Only an admin profile can add or edit crew. "
                            + "Profiles cannot switch to a higher role than the current one.",
                    14, Ui.MUTED));
        }
        root.addView(Ui.button(this, "← Back", v -> finish()));
    }

    /** Black or white, whichever contrasts with the chip colour. */
    private static int contrastingText(int background) {
        double luminance = (0.299 * Color.red(background)
                + 0.587 * Color.green(background)
                + 0.114 * Color.blue(background)) / 255.0;
        return luminance > 0.6 ? Color.BLACK : Color.WHITE;
    }

    /**
     * Switching down is a one-way door from inside the app:
     * profiles cannot switch back up. Say so before it happens,
     * and name the recovery path.
     */
    private void confirmSetCurrent(JSONObject member) {
        String targetRole = CrewStore.normaliseRole(
                member.optString("role"));
        boolean downgrade = CrewStore.roleRank(targetRole)
                < CrewStore.roleRank(CrewStore.currentRole(this));
        if (!downgrade) {
            setCurrent(member.optString("id"));
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Act as " + member.optString("name") + "?")
                .setMessage(member.optString("name") + " is a "
                        + CrewStore.roleLabel(targetRole)
                        + ". You will not be able to switch back to "
                        + "a higher role from inside SiteCam — "
                        + "profiles cannot switch up. To get admin "
                        + "back you will need this phone's own lock "
                        + "(fingerprint, face, PIN, pattern or "
                        + "password) via \"Recover admin access\" "
                        + "on this screen.")
                .setPositiveButton("Switch anyway",
                        (d, w) -> setCurrent(member.optString("id")))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void setCurrent(String id) {
        // Re-read inside the transaction: the dialog's view of
        // who is current and what role the target has may be stale.
        boolean[] refused = {false};
        boolean ok = CrewStore.mutate(this, store -> {
            JSONArray members = store.optJSONArray("members");
            JSONObject target = CrewStore.find(members, id);
            JSONObject current = CrewStore.find(members,
                    store.optString("current_id"));
            if (target == null || current == null
                    || CrewStore.roleRank(target.optString("role"))
                            > CrewStore.roleRank(
                                    current.optString("role"))) {
                refused[0] = true;
                return false;
            }
            store.put("current_id", id);
            return true;
        });
        if (!ok) {
            Toast.makeText(this, refused[0]
                    ? "Profiles cannot switch to a higher role."
                    : "Could not save the switch.",
                    Toast.LENGTH_LONG).show();
            show();
            return;
        }
        Toast.makeText(this, "You are now "
                + CrewStore.describeCurrent(this), Toast.LENGTH_LONG).show();
        show();
    }

    // ---------- admin recovery (device-authenticated) ----------

    private void confirmRecoverAdmin() {
        if (!AppLock.isDeviceSecure(this)
                && !LockActivity.biometricsAvailable(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("Set a phone lock first")
                    .setMessage("Recovering admin access needs "
                            + "proof this is your phone, and this "
                            + "phone has no lock screen to prove it "
                            + "with. Set a phone PIN, pattern or "
                            + "password in Android Settings, then "
                            + "come back here.")
                    .setPositiveButton("Open phone lock settings",
                            (d, w) -> {
                                AppLock.beginExternalActivity();
                                try {
                                    startActivity(new Intent(Settings
                                            .ACTION_SECURITY_SETTINGS));
                                } catch (Exception e) {
                                    Toast.makeText(this,
                                            "Open Android Settings, "
                                                    + "then Security.",
                                            Toast.LENGTH_LONG).show();
                                }
                            })
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Recover admin access?")
                .setMessage("Confirm your phone's own lock. SiteCam "
                        + "will switch to an existing admin profile, "
                        + "or make your current profile admin if "
                        + "none survives.")
                .setPositiveButton("Continue",
                        (d, w) -> authenticateForRecovery())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void authenticateForRecovery() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Executor executor = runnable -> runOnUiThread(runnable);
                recoveryCancellation = new CancellationSignal();
                new BiometricPrompt.Builder(this)
                        .setTitle("Recover SiteCam admin access")
                        .setSubtitle("Confirm it's your phone")
                        .setAllowedAuthenticators(
                                BiometricManager.Authenticators
                                        .BIOMETRIC_WEAK
                                        | BiometricManager.Authenticators
                                                .DEVICE_CREDENTIAL)
                        .build()
                        .authenticate(recoveryCancellation, executor,
                                new BiometricPrompt
                                        .AuthenticationCallback() {
                                    @Override
                                    public void onAuthenticationSucceeded(
                                            BiometricPrompt
                                                    .AuthenticationResult r) {
                                        if (!isFinishing()
                                                && !isDestroyed()) {
                                            finishRecovery();
                                        }
                                    }

                                    @Override
                                    public void onAuthenticationError(
                                            int code, CharSequence msg) {
                                        if (!isFinishing()
                                                && !isDestroyed()) {
                                            Toast.makeText(
                                                    CrewActivity.this,
                                                    "Not confirmed — "
                                                            + "nothing "
                                                            + "changed.",
                                                    Toast.LENGTH_LONG)
                                                    .show();
                                        }
                                    }
                                });
                return;
            } catch (Exception ignored) {
                // Fall through to the credential screen.
            }
        }
        Intent intent = AppLock.deviceCredentialIntent(this,
                "Recover SiteCam admin access",
                "Confirm your phone lock to restore admin access");
        if (intent == null) {
            Toast.makeText(this,
                    "No phone lock is set, so recovery cannot be "
                            + "confirmed on this phone yet.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        AppLock.beginExternalActivity();
        startActivityForResult(intent, REQ_RECOVER_ADMIN);
    }

    private void finishRecovery() {
        String name = CrewStore.recoverAdmin(this);
        Toast.makeText(this, name.isEmpty()
                ? "Could not restore admin access. Try again."
                : "Admin access restored — you are " + name + ".",
                Toast.LENGTH_LONG).show();
        show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_RECOVER_ADMIN) return;
        if (resultCode == RESULT_OK) {
            finishRecovery();
        } else {
            Toast.makeText(this, "Not confirmed — nothing changed.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (recoveryCancellation != null) {
            recoveryCancellation.cancel();
        }
    }

    private void editDialog(JSONObject existing) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(Ui.dp(this, 8), Ui.dp(this, 8),
                Ui.dp(this, 8), Ui.dp(this, 8));
        EditText name = Ui.field(this, form, "Name (e.g. Jo Smith)",
                existing == null ? "" : existing.optString("name"));
        name.setFilters(new InputFilter[]{
                new InputFilter.LengthFilter(80)});
        String[] roleLabels = {"Admin — everything, including crew "
                + "and server settings",
                "Crew — capture, comment, forms, invoices",
                "Client viewer — read-only"};
        String[] roles = {CrewStore.ROLE_ADMIN, CrewStore.ROLE_CREW,
                CrewStore.ROLE_VIEWER};
        Spinner roleSpinner = new Spinner(this);
        roleSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, roleLabels));
        if (existing != null) {
            for (int i = 0; i < roles.length; i++) {
                if (roles[i].equals(CrewStore.normaliseRole(
                        existing.optString("role")))) {
                    roleSpinner.setSelection(i);
                }
            }
        } else {
            roleSpinner.setSelection(1);
        }
        form.addView(Ui.text(this, "Role", 14, Ui.MUTED));
        form.addView(roleSpinner);
        Spinner colourSpinner = new Spinner(this);
        String[] colourLabels = new String[CrewStore.COLOURS.length];
        for (int i = 0; i < colourLabels.length; i++) {
            colourLabels[i] = COLOUR_NAMES[i] + " " + CrewStore.COLOURS[i];
        }
        // Swatch rows: each option is shown in its own colour
        // with contrasting text, not as a bare hex code.
        ArrayAdapter<String> colourAdapter = new ArrayAdapter<String>(
                this, android.R.layout.simple_spinner_dropdown_item,
                colourLabels) {
            @Override
            public View getView(int position, View convertView,
                                ViewGroup parent) {
                return swatch(super.getView(position, convertView, parent),
                        position);
            }

            @Override
            public View getDropDownView(int position, View convertView,
                                        ViewGroup parent) {
                return swatch(super.getDropDownView(position, convertView,
                        parent), position);
            }

            private View swatch(View view, int position) {
                if (view instanceof TextView && position >= 0
                        && position < CrewStore.COLOURS.length) {
                    int colour = Color.parseColor(
                            CrewStore.COLOURS[position]);
                    view.setBackgroundColor(colour);
                    ((TextView) view).setTextColor(
                            contrastingText(colour));
                }
                return view;
            }
        };
        colourSpinner.setAdapter(colourAdapter);
        colourSpinner.setContentDescription("Avatar colour");
        if (existing != null) {
            for (int i = 0; i < CrewStore.COLOURS.length; i++) {
                if (CrewStore.COLOURS[i].equalsIgnoreCase(
                        existing.optString("colour"))) {
                    colourSpinner.setSelection(i);
                }
            }
        }
        form.addView(Ui.text(this, "Avatar colour", 14, Ui.MUTED));
        form.addView(colourSpinner);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(existing == null ? "Add crew member"
                        : "Edit crew member")
                .setView(form)
                .setPositiveButton("Save", (d, w) -> {
                    String memberName = CrewStore.cleanText(
                            name.getText().toString(), 80);
                    if (memberName.isEmpty()) {
                        Toast.makeText(this, "Give them a name first.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    // A spinner can report -1 (nothing selected);
                    // indexing with it would crash the dialog.
                    int rolePos = roleSpinner.getSelectedItemPosition();
                    int colourPos =
                            colourSpinner.getSelectedItemPosition();
                    String role = rolePos >= 0 && rolePos < roles.length
                            ? roles[rolePos] : CrewStore.ROLE_VIEWER;
                    String colour = colourPos >= 0
                            && colourPos < CrewStore.COLOURS.length
                            ? CrewStore.COLOURS[colourPos]
                            : CrewStore.COLOURS[0];
                    confirmSaveMember(existing, memberName, role, colour);
                })
                .setNegativeButton("Cancel", null);
        if (existing != null) {
            builder.setNeutralButton("Delete", (d, w) ->
                    confirmDelete(existing));
        }
        builder.show();
    }

    /**
     * Duplicate names make mentions and author stamps ambiguous,
     * and demoting yourself is a downgrade trap — warn about
     * both before saving, then let the transactional save
     * re-check everything against stored state.
     */
    private void confirmSaveMember(JSONObject existing, String name,
                                   String role, String colour) {
        boolean duplicate = false;
        for (JSONObject member : CrewStore.members(this)) {
            if (existing != null && existing.optString("id")
                    .equals(member.optString("id"))) {
                continue;
            }
            if (name.equalsIgnoreCase(CrewStore.cleanText(
                    member.optString("name"), 80))) {
                duplicate = true;
            }
        }
        boolean selfDemote = existing != null
                && existing.optString("id")
                        .equals(CrewStore.currentId(this))
                && CrewStore.roleRank(role) < CrewStore.roleRank(
                        CrewStore.currentRole(this));
        if (!duplicate && !selfDemote) {
            saveMember(existing, name, role, colour);
            return;
        }
        StringBuilder message = new StringBuilder();
        if (duplicate) {
            message.append("Another crew member is already called \"")
                    .append(name)
                    .append("\". Mentions and author stamps may "
                            + "be hard to tell apart. ");
        }
        if (selfDemote) {
            message.append("This demotes your own profile to ")
                    .append(CrewStore.roleLabel(role))
                    .append(". You will not be able to switch back "
                            + "up from inside SiteCam; getting admin "
                            + "back needs this phone's own lock via "
                            + "\"Recover admin access\".");
        }
        new AlertDialog.Builder(this)
                .setTitle(duplicate ? "Same name as someone else"
                        : "Demote your own profile?")
                .setMessage(message.toString().trim())
                .setPositiveButton("Save anyway",
                        (d, w) -> saveMember(existing, name, role, colour))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void saveMember(JSONObject existing, String name, String role,
                            String colour) {
        String[] refusal = {""};
        boolean ok = CrewStore.mutate(this, store -> {
            JSONArray members = store.optJSONArray("members");
            if (members == null) members = new JSONArray();
            JSONObject current = CrewStore.find(members,
                    store.optString("current_id"));
            if (current == null || !CrewStore.ROLE_ADMIN.equals(
                    CrewStore.normaliseRole(current.optString("role")))) {
                refusal[0] = "Only an admin can edit crew.";
                return false;
            }
            if (existing == null) {
                members.put(CrewStore.newMember(name, role, colour));
                store.put("members", members);
                return true;
            }
            // Stale-dialog guard: judge demotion by the stored
            // member and the stored admin count, not the snapshot
            // the dialog was opened with.
            JSONObject stored = CrewStore.find(members,
                    existing.optString("id"));
            if (stored == null) {
                refusal[0] = "That profile no longer exists.";
                return false;
            }
            if (CrewStore.ROLE_ADMIN.equals(CrewStore.normaliseRole(
                    stored.optString("role")))
                    && !CrewStore.ROLE_ADMIN.equals(role)
                    && countAdmins(members) <= 1) {
                refusal[0] = "That is the only admin — promote "
                        + "someone else first.";
                return false;
            }
            stored.put("name", CrewStore.cleanText(name, 80));
            stored.put("role", CrewStore.normaliseRole(role));
            stored.put("colour", CrewStore.paletteColour(colour));
            store.put("members", members);
            return true;
        });
        if (!ok) {
            Toast.makeText(this, refusal[0].isEmpty()
                    ? "Could not save crew profile. Try again."
                    : refusal[0], Toast.LENGTH_LONG).show();
        }
        show();
    }
    private int countAdmins(JSONArray members) {
        int count = 0;
        for (int i = 0; i < members.length(); i++) {
            JSONObject m = members.optJSONObject(i);
            if (m != null && CrewStore.ROLE_ADMIN.equals(
                    CrewStore.normaliseRole(m.optString("role")))) {
                count++;
            }
        }
        return count;
    }

    private void confirmDelete(JSONObject member) {
        boolean deletingCurrent = member.optString("id")
                .equals(CrewStore.currentId(this));
        String replacementNote = "";
        if (deletingCurrent) {
            JSONObject replacement = deliberateReplacement(member);
            replacementNote = replacement == null
                    ? " This is the only profile, so it cannot be "
                            + "deleted."
                    : " You will become " + replacement.optString("name")
                            + " (" + CrewStore.roleLabel(
                                    replacement.optString("role"))
                            + ")."
                            + (CrewStore.roleRank(
                                    replacement.optString("role"))
                                    < CrewStore.roleRank(
                                            member.optString("role"))
                                    ? " That is a lower role: you will "
                                            + "not be able to switch "
                                            + "back up from inside "
                                            + "SiteCam, and getting "
                                            + "admin back will need "
                                            + "this phone's own lock "
                                            + "via \"Recover admin "
                                            + "access\"."
                                    : "");
        }
        new AlertDialog.Builder(this)
                .setTitle("Delete " + member.optString("name") + "?")
                .setMessage("Their past captures and comments keep "
                        + "their name; only the profile goes."
                        + replacementNote)
                .setPositiveButton("Delete", (d, w) -> deleteMember(member))
                .setNegativeButton("Cancel", null)
                .show();
    }

    /**
     * Who the phone becomes if the current profile is deleted:
     * the highest-role surviving profile (admin first), never an
     * arbitrary first row that might silently downgrade the user.
     */
    private JSONObject deliberateReplacement(JSONObject deleting) {
        JSONObject best = null;
        for (JSONObject member : CrewStore.members(this)) {
            if (member.optString("id")
                    .equals(deleting.optString("id"))) {
                continue;
            }
            if (best == null || CrewStore.roleRank(
                    member.optString("role"))
                    > CrewStore.roleRank(best.optString("role"))) {
                best = member;
            }
        }
        return best;
    }

    private void deleteMember(JSONObject member) {
        String[] refusal = {""};
        boolean[] deleted = {false};
        boolean ok = CrewStore.mutate(this, store -> {
            JSONArray members = store.optJSONArray("members");
            if (members == null) return false;
            JSONObject current = CrewStore.find(members,
                    store.optString("current_id"));
            if (current == null || !CrewStore.ROLE_ADMIN.equals(
                    CrewStore.normaliseRole(current.optString("role")))) {
                refusal[0] = "Only an admin can delete crew.";
                return false;
            }
            // Stored state decides, not the dialog snapshot.
            JSONObject stored = CrewStore.find(members,
                    member.optString("id"));
            if (stored == null) {
                refusal[0] = "That profile no longer exists.";
                return false;
            }
            if (members.length() <= 1) {
                refusal[0] = "That is the only profile — it cannot "
                        + "be deleted.";
                return false;
            }
            if (CrewStore.ROLE_ADMIN.equals(CrewStore.normaliseRole(
                    stored.optString("role")))
                    && countAdmins(members) <= 1) {
                refusal[0] = "That is the only admin — promote "
                        + "someone else first.";
                return false;
            }
            boolean wasCurrent = stored.optString("id")
                    .equals(store.optString("current_id"));
            JSONArray kept = new JSONArray();
            JSONObject replacement = null;
            for (int i = 0; i < members.length(); i++) {
                JSONObject m = members.optJSONObject(i);
                if (m == null || stored.optString("id")
                        .equals(m.optString("id"))) {
                    continue;
                }
                kept.put(m);
                if (replacement == null || CrewStore.roleRank(
                        m.optString("role"))
                        > CrewStore.roleRank(
                                replacement.optString("role"))) {
                    replacement = m;
                }
            }
            if (kept.length() == 0) return false;
            store.put("members", kept);
            if (wasCurrent && replacement != null) {
                store.put("current_id", replacement.optString("id"));
            }
            deleted[0] = true;
            return true;
        });
        if (!ok) {
            Toast.makeText(this, refusal[0].isEmpty()
                    ? "Could not delete that profile. Try again."
                    : refusal[0], Toast.LENGTH_LONG).show();
            show();
            return;
        }
        if (deleted[0]) {
            CrewStore.tombstone(this, member.optString("id"));
        }
        show();
    }
}
