package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Crew profiles (0.5.0): local names, roles and colours, current
 * user selection. No accounts — profiles live on this phone and
 * travel as a snapshot inside project.json on the user's server.
 */
public class CrewActivity extends Activity {
    private LinearLayout root;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppLock.install(getApplication());
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);
        scroll.addView(root);
        setContentView(scroll);
        show();
    }

    private void show() {
        root.removeAllViews();
        root.addView(Ui.text(this, "Crew", 26, Ui.TEXT));
        root.addView(Ui.text(this,
                "Profiles are local to this phone — there are no "
                        + "SiteCam accounts. Your name stamps captures, "
                        + "comments, forms and invoices, and the crew "
                        + "list travels inside each project on your "
                        + "server so teammates sharing the folder see "
                        + "the same people. Roles gate this phone's "
                        + "screens (viewer = read-only); they are not "
                        + "server access control — anyone who can write "
                        + "to your server folder can write files there.",
                14, Ui.MUTED));
        root.addView(Ui.text(this,
                "You are: " + CrewStore.describeCurrent(this), 16, Ui.ACCENT));
        boolean admin = CrewStore.isAdmin(this);
        String currentId = CrewStore.currentId(this);
        for (JSONObject member : CrewStore.members(this)) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView chip = Ui.text(this,
                    "  " + Native.initials(member.optString("name")) + "  ",
                    16, Color.WHITE);
            chip.setBackgroundColor(CrewStore.colourOf(member));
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
                            v -> setCurrent(member.optString("id"))));
                }
            }
            if (admin) {
                root.addView(Ui.button(this,
                        "Edit " + member.optString("name"),
                        v -> editDialog(member)));
            }
        }
        if (admin) {
            root.addView(Ui.button(this, "+ Add crew member",
                    v -> editDialog(null)));
        } else {
            root.addView(Ui.text(this,
                    "Only an admin profile can add or edit crew. "
                            + "Profiles cannot switch to a higher role than the current one.",
                    14, Ui.MUTED));
        }
        root.addView(Ui.button(this, "← Back", v -> finish()));
    }

    private void setCurrent(String id) {
        JSONObject store = CrewStore.load(this);
        JSONObject target = CrewStore.find(
                store.optJSONArray("members"), id);
        if (target == null || CrewStore.roleRank(
                target.optString("role"))
                > CrewStore.roleRank(CrewStore.currentRole(this))) {
            Toast.makeText(this,
                    "Profiles cannot switch to a higher role.",
                    Toast.LENGTH_LONG).show();
            show();
            return;
        }
        try {
            store.put("current_id", id);
            if (!CrewStore.save(this, store)) {
                Toast.makeText(this, "Could not save the switch.",
                        Toast.LENGTH_LONG).show();
                return;
            }
        } catch (Exception ignored) {
            return;
        }
        Toast.makeText(this, "You are now "
                + CrewStore.describeCurrent(this), Toast.LENGTH_LONG).show();
        show();
    }

    private void editDialog(JSONObject existing) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(Ui.dp(this, 8), Ui.dp(this, 8),
                Ui.dp(this, 8), Ui.dp(this, 8));
        EditText name = Ui.field(this, form, "Name (e.g. Jo Smith)",
                existing == null ? "" : existing.optString("name"));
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
            colourLabels[i] = "Colour " + CrewStore.COLOURS[i];
        }
        colourSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, colourLabels));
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
                    String memberName = name.getText().toString().trim();
                    if (memberName.isEmpty()) {
                        Toast.makeText(this, "Give them a name first.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    saveMember(existing, memberName,
                            roles[roleSpinner.getSelectedItemPosition()],
                            CrewStore.COLOURS[
                                    colourSpinner.getSelectedItemPosition()]);
                })
                .setNegativeButton("Cancel", null);
        if (existing != null) {
            builder.setNeutralButton("Delete", (d, w) ->
                    confirmDelete(existing));
        }
        builder.show();
    }

    private void saveMember(JSONObject existing, String name, String role,
                            String colour) {
        if (!CrewStore.isAdmin(this)) {
            Toast.makeText(this, "Only an admin can edit crew.",
                    Toast.LENGTH_LONG).show();
            show();
            return;
        }
        JSONObject store = CrewStore.load(this);
        JSONArray members = store.optJSONArray("members");
        if (members == null) members = new JSONArray();
        try {
            if (existing == null) {
                members.put(CrewStore.newMember(name, role, colour));
                store.put("members", members);
            } else {
                // Guard: never demote the last admin.
                if (CrewStore.ROLE_ADMIN.equals(CrewStore.normaliseRole(
                        existing.optString("role")))
                        && !CrewStore.ROLE_ADMIN.equals(role)
                        && countAdmins(members) <= 1) {
                    Toast.makeText(this,
                            "That is the only admin — promote someone "
                                    + "else first.", Toast.LENGTH_LONG).show();
                    return;
                }
                JSONObject stored = CrewStore.find(members,
                        existing.optString("id"));
                if (stored == null) return;
                stored.put("name", name);
                stored.put("role", role);
                stored.put("colour", colour);
            }
            if (!CrewStore.save(this, store)) {
                Toast.makeText(this, "Could not save crew profile.",
                        Toast.LENGTH_LONG).show();
                return;
            }
        } catch (Exception e) {
            Toast.makeText(this, "Could not save: " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
            return;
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
        new AlertDialog.Builder(this)
                .setTitle("Delete " + member.optString("name") + "?")
                .setMessage("Their past captures and comments keep "
                        + "their name; only the profile goes.")
                .setPositiveButton("Delete", (d, w) -> {
                    if (!CrewStore.isAdmin(this)) {
                        Toast.makeText(this,
                                "Only an admin can delete crew.",
                                Toast.LENGTH_LONG).show();
                        show();
                        return;
                    }
                    JSONObject store = CrewStore.load(this);
                    JSONArray members = store.optJSONArray("members");
                    if (members == null) return;
                    if (CrewStore.ROLE_ADMIN.equals(
                            CrewStore.normaliseRole(
                                    member.optString("role")))
                            && countAdmins(members) <= 1) {
                        Toast.makeText(this,
                                "That is the only admin — promote "
                                        + "someone else first.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    for (int i = members.length() - 1; i >= 0; i--) {
                        JSONObject m = members.optJSONObject(i);
                        if (m != null && member.optString("id")
                                .equals(m.optString("id"))) {
                            members.remove(i);
                        }
                    }
                    if (member.optString("id").equals(
                            store.optString("current_id"))
                            && members.length() > 0) {
                        try {
                            store.put("current_id",
                                    members.getJSONObject(0)
                                            .optString("id"));
                        } catch (Exception ignored) {
                        }
                    }
                    if (!CrewStore.save(this, store)) {
                        Toast.makeText(this,
                                "Could not delete that profile.",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    CrewStore.tombstone(this, member.optString("id"));
                    show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
