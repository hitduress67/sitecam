package io.github.hitduress67.sitecam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ArrayAdapter;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * SiteCam — your site, your server.
 * Job-site photo/video documentation that saves straight to the
 * user's own server (WebDAV, S3-compatible or HTTPS PUT) when they
 * configure one. No account, no default cloud, no trackers: the only
 * network traffic is to the endpoint the user sets. Stamp formatting,
 * hashing, SigV4 signing and report generation run in the Rust core
 * via {@link Native}.
 *
 * 0.2.0 "Capture": the stamp is burned into a copy of each photo (the
 * original is untouched), a live GPS fix is requested while the camera
 * runs, captures show as a photo grid with a full-screen pinch-zoom
 * viewer, and note/tags can be edited or a capture deleted afterwards.
 *
 * 0.3.0 "Markup": annotation/measurement (MarkupActivity), voice notes
 * and speech-to-text, before/after pairing + compare, document
 * scanning (rectangular crop + enhance, manual document text — no
 * bundled OCR), barcode/QR codes, and walkthrough sequences.
 *
 * 0.4.0 "Reports": PDF + HTML reports with templates/filters and
 * company branding, form templates with required photos/fields,
 * estimates/invoices with core-computed totals, and signature
 * sign-off.
 *
 * 0.5.0 "Crew": local crew profiles/roles (viewer read-only),
 * comments with @mentions, project feed/activity log, two-way sync
 * with the user's WebDAV/S3 server (last-write-wins, conflict
 * copies preserved), client-update pages and share links on the
 * user's server, local notifications, foreground-service uploads,
 * export/import/backup/restore, integrity check and storage
 * cleanup.
 *
 * 0.6.0 "Find": in-app Camera2 camera (system camera fallback),
 * search, project status/cover/archive, favourites, capture
 * filters/sort, duplicate detection, map + timeline, settings hub,
 * onboarding and app lock (PIN/biometric).
 *
 * 1.0.0 "Site Ready": hardening — pending captures survive process
 * death (persisted + orphan recovery), atomic JSON writes with
 * backup/quarantine, streaming hashes and S3 uploads, markup and
 * invoice drafts, permission-denial paths.
 */
public class MainActivity extends Activity {
    static final String EXTRA_OPEN_PROJECT = "open_project_id";
    static final String EXTRA_OPEN_INVOICES = "open_invoices";
    static final String EXTRA_OPEN_SERVER = "open_server";
    static final String EXTRA_OPEN_BRANDING = "open_branding";

    private static final int REQ_CAMERA = 1;
    private static final int REQ_INAPP_CAMERA = 6;
    private static final int REQ_LOCATION = 2;
    private static final int REQ_VIEWER = 3;
    private static final int REQ_LOGO = 4;
    private static final int REQ_NOTIFICATIONS = 5;
    private static final int REQ_DOCUMENT = 7;
    private static final long GPS_WAIT_MS = 8000;
    /** Last-known fixes older than this are not stamped. */
    private static final long GPS_MAX_AGE_MS = 10 * 60 * 1000L;

    // Light theme (redesign): same values as Ui.BG/CARD/TEXT/MUTED/
    // ACCENT so this shell matches the other activities.
    private static final int BG = Color.rgb(0xF7, 0xF8, 0xFA);
    private static final int CARD = Color.WHITE;
    private static final int TEXT = Color.rgb(0x1D, 0x26, 0x2B);
    private static final int MUTED = Color.rgb(0x66, 0x70, 0x7A);
    private static final int ACCENT = Color.rgb(0x09, 0x67, 0xD2);
    private static final int AMBER = Color.rgb(0xF5, 0x9E, 0x0B);
    private static final int DIVIDER = Color.rgb(0xE6, 0xE8, 0xEB);
    private static final int NAVY = Color.rgb(0x0F, 0x2A, 0x43);

    private LinearLayout root;
    private ScrollView scrollView;
    private final TextView[] navIcons = new TextView[5];
    private final TextView[] navLabels = new TextView[5];
    private int screen;                // 0 projects, 1 project, 2 more
    private int projectTab;            // 0 photos, 1 checklists, 2 reports, 3 info
    private int navSelected;           // bottom-bar highlight (0,1,3,4)
    private int restoredScrollY;
    private boolean onboardingShowing;
    private boolean recoveryShowing;
    private boolean recoveryDeferred;
    private String deferredOpenProjectId;
    private boolean deferredOpenInvoices;
    private boolean deferredOpenServer;
    private boolean deferredOpenBranding;
    // Every showing tracked dialog, oldest first. A single slot
    // broke nested dialogs: dismissing the plain-http confirm
    // (shown over the server form) cleared the tracker while the
    // form was still up, so refreshes/permissions stacked over it.
    private final List<AlertDialog> dialogStack = new ArrayList<>();
    private boolean refreshDeferred;
    private boolean permissionRequestInFlight;
    private boolean destroying;
    private boolean duplicatesInFlight;
    private boolean uploadEnqueueInFlight;
    private long lastCaptureLaunchAt;
    private View lastClickedView;
    private long lastClickAt;
    private int projectListLimit = 60;
    private Runnable projectSearchRender;
    private String projectQuery = "";
    private boolean keepScroll;        // refresh without losing place
    // Photo grid pagination: every cell is a live view holding a
    // decoded thumb, so rendering a 1,000-capture project at once
    // retained ~390 MB of bitmaps and queued 1,000 decodes. Render
    // a page at a time; "Show more" extends it. Keyed by project +
    // filter so a refresh keeps the user's place but switching
    // project/filter starts again at the first page.
    private static final int GRID_PAGE = 120;
    private int photoGridLimit = GRID_PAGE;
    private String photoGridKey = "";
    // Project list cache for search-as-you-type: re-parsing every
    // project.json per keystroke janked with large projects. The
    // signature is each project.json's mtime+size; any save (this
    // screen, sync, another activity) changes it. Cached objects
    // are only read by the list renderer, never mutated.
    private List<JSONObject> cachedProjectList;
    private String cachedProjectListSig;
    private boolean uploadRefreshPending;
    private String openProjectId;      // null = project list
    private String pendingProjectId;   // capture in flight
    private String pendingPhotoName;
    private boolean pendingIsVideo;
    private boolean pendingIsDocument;
    private long pendingTakenAt;
    private long pendingStartedAt;

    // 0.6.0 list/filter state. Capture filters are per project:
    // a filter set in one project must not hide another's captures.
    private String projectFilter = "all";
    private final java.util.Map<String, JSONObject> captureFilters =
            new java.util.HashMap<>();
    private final java.util.Map<String, String> captureFilterLabels =
            new java.util.HashMap<>();

    private JSONObject captureFilterFor(String projectId) {
        return projectId == null ? null : captureFilters.get(projectId);
    }

    private String captureFilterLabelFor(String projectId) {
        String label = projectId == null ? null
                : captureFilterLabels.get(projectId);
        return label == null ? "" : label;
    }

    // Live GPS fix state.
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private Location pendingLiveLocation;
    private boolean liveFixActive;
    private boolean waitingForFix;
    private AlertDialog gpsDialog;
    private Runnable fixTimeout;
    private String waitProjectId;
    private String waitPhotoName;
    private String waitNote;
    private String waitTags;
    private long waitTakenAt;
    private boolean waitIsVideo;

    private final LocationListener liveListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (location.getTime()
                    > System.currentTimeMillis() + 60_000) {
                return; // future-dated fix: not trustworthy
            }
            if (pendingLiveLocation == null
                    || location.getTime() >= pendingLiveLocation.getTime()) {
                pendingLiveLocation = location;
            }
            // A coarse network fix does not end the wait early;
            // the timeout falls back to the best available.
            if (waitingForFix && accurateEnough(location)) {
                completeWaitingFix(location);
            }
        }

        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}

        @SuppressWarnings("deprecation")
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    };

    // ---------- storage (delegates to ProjectStore) ----------

    private JSONObject loadProject(String id) {
        // Guard here so a null/empty id never reaches the store
        // (which would create a hashed "invalid" folder).
        if (id == null || id.isEmpty()) return null;
        return ProjectStore.load(this, id);
    }

    /** False on failure; callers must not navigate on as if saved. */
    private boolean saveProject(JSONObject project) {
        try {
            ProjectStore.save(this, project);
            return true;
        } catch (Exception e) {
            toast("Could not save: " + e.getMessage());
            return false;
        }
    }

    /** Viewer gate for every write path. True when allowed. */
    private boolean requireWrite(String action) {
        if (CrewStore.canWrite(this)) return true;
        toast("Read-only: viewers can't " + action
                + ". Ask an admin to change your role in Crew & roles.");
        return false;
    }

    private boolean requireAdmin(String action) {
        if (CrewStore.isAdmin(this)) return true;
        toast("Only an admin can " + action + ".");
        return false;
    }

    /**
     * Track a showing dialog so a return from Search/Settings/etc.
     * does not rebuild the screen underneath it; the refresh is
     * deferred until the dialog closes.
     */
    private AlertDialog trackDialog(AlertDialog dialog) {
        if (!dialogStack.contains(dialog)) dialogStack.add(dialog);
        dialog.setOnDismissListener(d -> {
            dialogStack.remove(dialog);
            if (destroying || dialogShowing() || isFinishing()
                    || isDestroyed()) {
                return;
            }
            if (refreshDeferred) {
                refreshDeferred = false;
                refreshCurrent();
            }
            // A dialog shown at first launch (deep link, recovery
            // note prompt) used to strand onboarding/permission
            // asks until the next pause/resume cycle.
            maybeShowOnboarding();
            maybeStartPermissionFlow();
        });
        return dialog;
    }

    private boolean dialogShowing() {
        for (AlertDialog d : dialogStack) {
            if (d.isShowing()) return true;
        }
        return gpsDialog != null && gpsDialog.isShowing();
    }

    /**
     * Same-view double-tap guard: a fast double tap on New
     * Project / a row / a capture button stacked two dialogs or
     * launched two captures (the second overwrote the pending
     * capture). Different views are never debounced.
     */
    private View.OnClickListener debounced(
            View.OnClickListener listener) {
        if (listener == null) return null;
        return v -> {
            long now = android.os.SystemClock.uptimeMillis();
            if (v == lastClickedView && now - lastClickAt < 700) {
                return;
            }
            lastClickedView = v;
            lastClickAt = now;
            listener.onClick(v);
        };
    }

    /** startActivityForResult that cannot crash the capture flow. */
    private boolean launchForResult(Intent intent, int requestCode) {
        try {
            startActivityForResult(intent, requestCode);
            return true;
        } catch (Exception e) {
            toast("Could not open that screen: " + e.getMessage());
            return false;
        }
    }

    private boolean launch(Intent intent) {
        try {
            startActivity(intent);
            return true;
        } catch (Exception e) {
            toast("Could not open that screen: " + e.getMessage());
            return false;
        }
    }

    /** listProjects with an mtime+size signature cache (see fields). */
    private List<JSONObject> listProjectsCached() {
        StringBuilder sig = new StringBuilder();
        File[] dirs = ProjectStore.projectsDir(this).listFiles();
        if (dirs != null) {
            java.util.Arrays.sort(dirs,
                    (a, b) -> a.getName().compareTo(b.getName()));
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                File json = new File(d, "project.json");
                sig.append(d.getName()).append(':')
                        .append(json.lastModified()).append(':')
                        .append(json.length()).append(';');
            }
        }
        String signature = sig.toString();
        if (cachedProjectList != null
                && signature.equals(cachedProjectListSig)) {
            return cachedProjectList;
        }
        cachedProjectList = listProjects();
        cachedProjectListSig = signature;
        return cachedProjectList;
    }

    private List<JSONObject> listProjects() {
        List<JSONObject> out = new ArrayList<>();
        File[] dirs = ProjectStore.projectsDir(this).listFiles();
        java.util.Set<String> seen = new java.util.HashSet<>();
        if (dirs != null) {
            for (File d : dirs) {
                // Skip staging folders; a folder whose embedded id
                // differs would open a different project than the
                // one listed, so it is not listed at all.
                if (!d.isDirectory() || d.getName().startsWith(".")) {
                    continue;
                }
                JSONObject p = loadProject(d.getName());
                if (p != null && d.getName().equals(p.optString("id"))
                        && seen.add(d.getName())) {
                    out.add(p);
                }
            }
        }
        out.sort((a, b) -> Long.compare(b.optLong("created_at"), a.optLong("created_at")));
        return out;
    }

    // ---------- UI helpers ----------

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, dp(2), 0, dp(2));
        return t;
    }

    private TextView boldText(String s, float sp, int color) {
        TextView t = text(s, sp, color);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable rounded(int fill, int radiusDp, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    /** Clip a view (cover photos, thumbs) to rounded corners. */
    private void roundedClip(View view, int radiusDp) {
        final float radius = dp(radiusDp);
        view.setClipToOutline(true);
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(),
                        radius);
            }
        });
    }

    /** White rounded card; children stack vertically. */
    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(CARD, 16, DIVIDER));
        c.setPadding(dp(16), dp(12), dp(16), dp(12));
        c.setElevation(dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(8));
        c.setLayoutParams(lp);
        return c;
    }

    private Button baseButton(String label, View.OnClickListener onClick,
                              int fill, int labelColour, int stroke) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTextColor(labelColour);
        b.setBackground(rounded(fill, 12, stroke));
        b.setMinHeight(dp(52));
        b.setContentDescription(label);
        b.setOnClickListener(debounced(onClick));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        b.setLayoutParams(lp);
        return b;
    }

    /** The one primary (blue) action on a screen. */
    private Button primaryButton(String label,
                                 View.OnClickListener onClick) {
        Button b = baseButton(label, onClick, ACCENT, Color.WHITE, 0);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private Button secondaryButton(String label,
                                   View.OnClickListener onClick) {
        Button b = baseButton(label, onClick, CARD, TEXT, DIVIDER);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    /** Plain action button (dialogs, secondary rows): white, bordered. */
    private Button button(String label, View.OnClickListener onClick) {
        Button b = baseButton(label, onClick, CARD, TEXT, DIVIDER);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(16), dp(8), dp(16), dp(8));
        return b;
    }

    private TextView sectionTitle(String s) {
        TextView t = boldText(s, 17, TEXT);
        t.setPadding(0, dp(16), 0, dp(6));
        return t;
    }

    /** Selectable pill (status filters). */
    private TextView chip(String label, boolean selected,
                          View.OnClickListener onClick) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(14);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(48));
        t.setMinWidth(dp(48));
        t.setPadding(dp(14), dp(6), dp(14), dp(6));
        t.setTextColor(selected ? Color.WHITE : MUTED);
        if (selected) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setBackground(rounded(selected ? ACCENT : CARD, 20,
                selected ? 0 : DIVIDER));
        t.setContentDescription("Filter: " + label
                + (selected ? " (selected)" : ""));
        t.setOnClickListener(debounced(onClick));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), dp(8), dp(4));
        t.setLayoutParams(lp);
        return t;
    }

    /** Small tinted status pill: Active / On hold / Complete / Archived. */
    private TextView statusChip(String status) {
        int fill;
        int colour;
        switch (status) {
            case "on_hold":
                fill = Color.rgb(0xFE, 0xF3, 0xC7);
                colour = Color.rgb(0x92, 0x40, 0x0E);
                break;
            case "complete":
                fill = Color.rgb(0xE8, 0xF0, 0xFE);
                colour = ACCENT;
                break;
            case "archived":
                fill = Color.rgb(0xEE, 0xF0, 0xF2);
                colour = MUTED;
                break;
            default:
                fill = Color.rgb(0xE6, 0xF4, 0xEA);
                colour = Color.rgb(0x13, 0x73, 0x33);
                break;
        }
        TextView t = new TextView(this);
        t.setText(ProjectStore.statusLabel(status));
        t.setTextSize(12);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(colour);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(10), dp(3), dp(10), dp(3));
        t.setBackground(rounded(fill, 12, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(2), dp(8), dp(2));
        t.setLayoutParams(lp);
        return t;
    }

    /**
     * One tappable row in a card: icon, label, optional subtitle,
     * chevron. The building block of More and the project tabs.
     */
    private View listRow(String icon, String label, String subtitle,
                         View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(4), dp(8), dp(4), dp(8));
        // Pressed feedback + the subtitle read out too, matching
        // Ui.listRow on the other screens.
        if (onClick != null) {
            row.setBackground(Ui.ripple(this, Color.TRANSPARENT, 12,
                    Color.TRANSPARENT, 0));
            row.setClickable(true);
            row.setFocusable(true);
        }
        row.setContentDescription(subtitle == null || subtitle.isEmpty()
                ? label : label + ". " + subtitle);
        if (onClick != null) row.setOnClickListener(debounced(onClick));
        TextView iconView = text(icon, 20, TEXT);
        iconView.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        iconView.setGravity(Gravity.CENTER);
        iconView.setLayoutParams(new LinearLayout.LayoutParams(
                dp(44), LinearLayout.LayoutParams.WRAP_CONTENT));
        row.addView(iconView);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        texts.addView(boldText(label, 16, TEXT));
        if (subtitle != null && !subtitle.isEmpty()) {
            texts.addView(text(subtitle, 13, MUTED));
        }
        row.addView(texts);
        if (onClick != null) {
            TextView chevron = text("›", 22, MUTED);
            chevron.setGravity(Gravity.CENTER);
            chevron.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(chevron);
        }
        return row;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        lp.setMargins(dp(44), 0, 0, 0);
        v.setLayoutParams(lp);
        return v;
    }

    /** Add rows to a card with hairline dividers between them. */
    private void addRows(LinearLayout card, View... rows) {
        for (int i = 0; i < rows.length; i++) {
            if (i > 0) card.addView(divider());
            card.addView(rows[i]);
        }
    }

    /** Light-theme styling for text fields in dialogs and search. */
    private EditText styleInput(EditText input) {
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setTextSize(16);
        input.setMinHeight(dp(52));
        input.setBackground(rounded(CARD, 12, DIVIDER));
        input.setPadding(dp(14), dp(8), dp(14), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(4), 0, dp(4));
        input.setLayoutParams(lp);
        if (input.getHint() != null) {
            input.setContentDescription(input.getHint());
        }
        return input;
    }

    /** Rebuild whichever screen is showing (dialogs, returns). */
    private void refreshCurrent() {
        if (dialogShowing() || onboardingShowing || recoveryShowing) {
            refreshDeferred = true;
            return;
        }
        // Returning from Search/Settings/a viewer must not yank
        // the user back to the top of Projects/More/project.
        keepScroll = true;
        if (screen == 2) showMore();
        else if (openProjectId != null) showProject(openProjectId);
        else showProjects();
    }

    private void scrollToTop() {
        if (scrollView != null) {
            scrollView.post(() -> scrollView.scrollTo(0, 0));
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (AppLock.isEnabled(this)) {
            getWindow().setFlags(
                    android.view.WindowManager.LayoutParams.FLAG_SECURE,
                    android.view.WindowManager.LayoutParams.FLAG_SECURE);
        }
        setContentView(buildShell());
        CrewStore.load(this);
        Notifications.ensureChannels(this);
        AppLock.install(getApplication());
        restorePendingCapture();
        // Restore saved state BEFORE handling a deep link, so the
        // link wins and a restored tab never overwrites it.
        boolean restoredProject = false;
        if (savedInstanceState != null) {
            screen = savedInstanceState.getInt("screen", 0);
            projectTab = savedInstanceState.getInt("project_tab", 0);
            projectQuery = savedInstanceState.getString(
                    "project_query", "");
            projectFilter = savedInstanceState.getString(
                    "project_filter", "all");
            navSelected = savedInstanceState.getInt("nav_selected", 0);
            restoredScrollY = savedInstanceState.getInt("scroll_y", 0);
            String filterProject = savedInstanceState.getString(
                    "capture_filter_project");
            String filterJson = savedInstanceState.getString(
                    "capture_filter");
            if (filterProject != null && filterJson != null) {
                try {
                    captureFilters.put(filterProject,
                            new JSONObject(filterJson));
                    captureFilterLabels.put(filterProject,
                            savedInstanceState.getString(
                                    "capture_filter_label", ""));
                } catch (Exception ignored) {
                }
            }
            photoGridLimit = Math.max(GRID_PAGE,
                    savedInstanceState.getInt("photo_grid_limit",
                            GRID_PAGE));
            photoGridKey = savedInstanceState.getString(
                    "photo_grid_key", "");
            deferredOpenProjectId = savedInstanceState.getString(
                    "deferred_project_id");
            deferredOpenInvoices = savedInstanceState.getBoolean(
                    "deferred_invoices", false);
            deferredOpenServer = savedInstanceState.getBoolean(
                    "deferred_server", false);
            deferredOpenBranding = savedInstanceState.getBoolean(
                    "deferred_branding", false);
            String restoredId =
                    savedInstanceState.getString("open_project_id");
            if (restoredId != null && loadProject(restoredId) != null
                    && screen == 1) {
                openProjectId = restoredId;
                restoredProject = true;
            }
        }
        if (restoredProject) {
            keepScroll = false;
            showProject(openProjectId);
            if (restoredScrollY > 0 && scrollView != null) {
                int y = restoredScrollY;
                scrollView.post(() -> scrollView.scrollTo(0, y));
            }
        } else if (screen == 2) {
            showMore();
            if (restoredScrollY > 0 && scrollView != null) {
                int y = restoredScrollY;
                scrollView.post(() -> scrollView.scrollTo(0, y));
            }
        } else {
            showProjects();
            if (restoredScrollY > 0 && scrollView != null) {
                int y = restoredScrollY;
                scrollView.post(() -> scrollView.scrollTo(0, y));
            }
        }
        handleOpenIntent(getIntent());
        // Stay-in-camera captures finalise in the background; any
        // left unfinalised by process death are saved automatically
        // (they were taken intentionally). Also after recreation:
        // entries are dequeued one by one as they finalise, so
        // re-running is idempotent and a recreated activity does
        // not strand the queue until the next cold launch.
        finaliseCameraQueue();
        if (savedInstanceState == null) {
            // Recovery first; onboarding/permissions wait their
            // turn instead of stacking dialogs on first launch.
            offerPendingRecovery();
        }
        maybeShowOnboarding();
        maybeStartPermissionFlow();
        UploadQueue.setChangeListener(() -> runOnUiThread(() -> {
            // Refresh upload badges in place: same project, same tab,
            // same scroll position — never yank the user elsewhere.
            // Coalesced: the queue notifies twice per file, and a
            // full project rebuild per notification made draining a
            // large backlog rebuild the grid thousands of times.
            // At most one rebuild per 1.5 s; the last state still
            // lands because the pending run reads fresh state.
            if (uploadRefreshPending) return;
            uploadRefreshPending = true;
            mainHandler.postDelayed(() -> {
                uploadRefreshPending = false;
                if (screen == 1 && openProjectId != null && !isFinishing()
                        && !isDestroyed() && !dialogShowing()) {
                    keepScroll = true;
                    showProject(openProjectId);
                }
            }, 1500);
        }));
        if (ServerSettings.prefFlag(this, "auto_upload", false)) {
            UploadQueue.process(this, false);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // After unlock / onboarding / recovery, the deferred
        // first-launch steps get their turn.
        if (recoveryDeferred && !AppLock.shouldLock(this)
                && !recoveryShowing) {
            recoveryDeferred = false;
            offerPendingRecovery();
        }
        if (!AppLock.shouldLock(this)
                && (deferredOpenProjectId != null || deferredOpenServer
                        || deferredOpenBranding)) {
            String projectId = deferredOpenProjectId;
            boolean invoices = deferredOpenInvoices;
            boolean server = deferredOpenServer;
            boolean branding = deferredOpenBranding;
            deferredOpenProjectId = null;
            deferredOpenInvoices = false;
            deferredOpenServer = false;
            deferredOpenBranding = false;
            openDeepLink(projectId, invoices, server, branding);
        }
        maybeShowOnboarding();
        maybeStartPermissionFlow();
    }

    private void maybeShowOnboarding() {
        if (onboardingShowing || recoveryShowing || dialogShowing()
                || AppSettings.onboardingDone(this)
                || AppLock.shouldLock(this)
                || isFinishing() || isDestroyed()) {
            return;
        }
        onboardingShowing = true;
        Onboarding.show(this, () -> {
            if (CrewStore.isAdmin(this)) {
                serverSettingsDialog();
            } else {
                toast("Server setup is admin-only for your current "
                        + "crew profile. Captures stay on this phone "
                        + "until an admin connects a server.");
            }
        }, () -> {
            onboardingShowing = false;
            maybeStartPermissionFlow();
        });
    }

    /**
     * Location, then notifications — one at a time, only after
     * onboarding/recovery/lock are out of the way. The asked-flag
     * is set when the result arrives, not before the request, so
     * process death mid-dialog does not burn the one ask.
     */
    private void maybeStartPermissionFlow() {
        if (onboardingShowing || recoveryShowing || dialogShowing()
                || !AppSettings.onboardingDone(this)
                || AppLock.shouldLock(this)
                || isFinishing() || isDestroyed()) {
            return;
        }
        if (permissionRequestInFlight) return;
        android.content.SharedPreferences appPrefs =
                getSharedPreferences("app", MODE_PRIVATE);
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED
                && !appPrefs.getBoolean("asked_location", false)) {
            permissionRequestInFlight = true;
            requestPermissions(
                    new String[]{Manifest.permission.ACCESS_FINE_LOCATION},
                    REQ_LOCATION);
            return;
        }
        maybeAskNotifications();
    }

    private void maybeAskNotifications() {
        if (android.os.Build.VERSION.SDK_INT >= 33
                && !Notifications.permitted(this)
                && !getSharedPreferences("app", MODE_PRIVATE)
                        .getBoolean("asked_notifications", false)
                && !permissionRequestInFlight
                && !isFinishing() && !isDestroyed()) {
            permissionRequestInFlight = true;
            requestPermissions(new String[]{
                    Manifest.permission.POST_NOTIFICATIONS},
                    REQ_NOTIFICATIONS);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        // Rotation is handled via configChanges; this covers process
        // death while the app is backgrounded (1.0.0).
        outState.putString("open_project_id", openProjectId);
        outState.putInt("project_tab", projectTab);
        outState.putInt("screen", screen);
        outState.putString("project_query", projectQuery);
        outState.putString("project_filter", projectFilter);
        outState.putInt("nav_selected", navSelected);
        outState.putInt("scroll_y",
                scrollView == null ? 0 : scrollView.getScrollY());
        // Without the grid page, process death restored the
        // scroll offset into a one-page grid and clamped the
        // user back near the top of a large project.
        outState.putInt("photo_grid_limit", photoGridLimit);
        outState.putString("photo_grid_key", photoGridKey);
        outState.putString("deferred_project_id",
                deferredOpenProjectId);
        outState.putBoolean("deferred_invoices",
                deferredOpenInvoices);
        outState.putBoolean("deferred_server", deferredOpenServer);
        outState.putBoolean("deferred_branding",
                deferredOpenBranding);
        JSONObject filter = captureFilterFor(openProjectId);
        if (openProjectId != null && filter != null) {
            outState.putString("capture_filter_project", openProjectId);
            outState.putString("capture_filter", filter.toString());
            outState.putString("capture_filter_label",
                    captureFilterLabelFor(openProjectId));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        permissionRequestInFlight = false;
        if (requestCode == REQ_LOCATION) {
            getSharedPreferences("app", MODE_PRIVATE).edit()
                    .putBoolean("asked_location", true).commit();
            if (grantResults.length == 0
                    || grantResults[0]
                            != PackageManager.PERMISSION_GRANTED) {
                toast("No location permission — captures will stamp "
                        + "date/time only. You can grant it later in "
                        + "Settings > Permissions.");
            }
            // Sequenced: notifications only after location resolves.
            maybeAskNotifications();
        } else if (requestCode == REQ_NOTIFICATIONS) {
            getSharedPreferences("app", MODE_PRIVATE).edit()
                    .putBoolean("asked_notifications", true).commit();
            // Notification denial needs no message: uploads still
            // run, there are just no notifications.
        }
    }

    // ---------- pending capture persistence (1.0.0) ----------

    /**
     * Persist the in-flight capture so process death while the
     * camera (in-app or system) is open does not orphan the file:
     * on recreation the fields are restored before the result is
     * delivered, and on a fresh launch a completed file is offered
     * for recovery instead of being silently stranded.
     */
    private void persistPendingCapture() {
        getSharedPreferences("pending_capture", MODE_PRIVATE).edit()
                .putString("project_id", pendingProjectId)
                .putString("file_name", pendingPhotoName)
                .putBoolean("is_video", pendingIsVideo)
                .putBoolean("is_document", pendingIsDocument)
                .putLong("taken_at", pendingTakenAt)
                .putLong("started_at", pendingStartedAt > 0
                        ? pendingStartedAt
                        : (pendingStartedAt = System.currentTimeMillis()))
                .commit();
    }

    private void clearPendingCapture() {
        pendingProjectId = null;
        pendingPhotoName = null;
        pendingIsDocument = false;
        pendingTakenAt = 0;
        pendingStartedAt = 0;
        getSharedPreferences("pending_capture", MODE_PRIVATE)
                .edit().clear().commit();
    }

    private void restorePendingCapture() {
        android.content.SharedPreferences prefs =
                getSharedPreferences("pending_capture", MODE_PRIVATE);
        String projectId = prefs.getString("project_id", null);
        String fileName = prefs.getString("file_name", null);
        if (projectId == null || fileName == null) return;
        pendingProjectId = projectId;
        pendingPhotoName = fileName;
        pendingIsVideo = prefs.getBoolean("is_video", false);
        pendingIsDocument = prefs.getBoolean("is_document", false);
        pendingTakenAt = prefs.getLong("taken_at", 0);
        pendingStartedAt = prefs.getLong("started_at", 0);
    }

    /**
     * Auto-finalise stay-in-camera captures left in the persistent
     * queue by process death (1.4.0). No dialog: the shots were
     * taken intentionally, they just never got stamped/appended.
     */
    private void finaliseCameraQueue() {
        try {
            org.json.JSONArray queue = new org.json.JSONArray(
                    getSharedPreferences("camera_queue", MODE_PRIVATE)
                            .getString("queue", "[]"));
            if (queue.length() == 0) return;
            // Entries are dequeued individually AFTER each one
            // finalises. Clearing the whole queue up front meant
            // process death (or one bad entry) mid-loop stranded
            // every capture not yet reached, with no recovery.
            new Thread(() -> {
                int saved = 0;
                for (int i = 0; i < queue.length(); i++) {
                    JSONObject entry = queue.optJSONObject(i);
                    if (entry == null) continue;
                    try {
                    Location loc = null;
                    if (entry.has("latitude")) {
                        loc = new Location("sitecam-queue");
                        loc.setLatitude(entry.optDouble("latitude"));
                        loc.setLongitude(entry.optDouble("longitude"));
                        if (entry.has("accuracy")) {
                            loc.setAccuracy(
                                    (float) entry.optDouble("accuracy"));
                        }
                    }
                    CaptureFinaliser.Result result =
                            CaptureFinaliser.finalise(this,
                                    entry.optString("project_id"),
                                    entry.optString("file_name"),
                                    "", "",
                                    entry.optLong("taken_at",
                                            System.currentTimeMillis()
                                                    / 1000),
                                    loc,
                                    entry.optBoolean("is_video"));
                    if (result.ok && !result.alreadySaved) saved++;
                    // Done, already saved, or the file is gone for
                    // good: dequeue. A transient failure keeps its
                    // entry for the next launch instead of losing
                    // the capture silently.
                    File queued = ProjectStore.childFile(
                            ProjectStore.projectDir(this,
                                    entry.optString("project_id")),
                            entry.optString("file_name"));
                    if (result.ok || !queued.exists()
                            || queued.length() == 0) {
                        dequeueCameraEntry(
                                entry.optString("project_id"),
                                entry.optString("file_name"));
                    }
                    } catch (Exception ignored) {
                        // Keep this entry; later entries still run.
                    }
                }
                if (saved > 0) {
                    int count = saved;
                    runOnUiThread(() -> {
                        toast("Recovered " + count
                                + " capture(s) from the camera.");
                        refreshCurrent();
                    });
                }
            }).start();
        } catch (Exception ignored) {
        }
    }

    private void dequeueCameraEntry(String projectId, String fileName) {
        try {
            org.json.JSONArray queue = new org.json.JSONArray(
                    getSharedPreferences("camera_queue", MODE_PRIVATE)
                            .getString("queue", "[]"));
            org.json.JSONArray kept = new org.json.JSONArray();
            for (int i = 0; i < queue.length(); i++) {
                JSONObject entry = queue.optJSONObject(i);
                if (entry != null
                        && !(projectId.equals(
                                entry.optString("project_id"))
                                && fileName.equals(
                                        entry.optString("file_name")))) {
                    kept.put(entry);
                }
            }
            getSharedPreferences("camera_queue", MODE_PRIVATE).edit()
                    .putString("queue", kept.toString()).commit();
        } catch (Exception ignored) {
        }
    }

    /** Fresh launch with a stranded completed capture: offer it. */
    private void offerPendingRecovery() {
        if (pendingProjectId == null || pendingPhotoName == null) return;
        if (AppLock.shouldLock(this)) {
            // Never stack recovery under/over the lock screen.
            recoveryDeferred = true;
            return;
        }
        String projectId = pendingProjectId;
        String photoName = pendingPhotoName;
        boolean isVideo = pendingIsVideo;
        boolean isDocument = pendingIsDocument;
        File photo = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), photoName);
        JSONObject project = loadProject(projectId);
        boolean alreadySaved = false;
        if (project != null) {
            JSONArray captures = project.optJSONArray("captures");
            if (captures != null) {
                for (int i = 0; i < captures.length(); i++) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c != null && photoName.equals(
                            c.optString("file_name"))) {
                        alreadySaved = true;
                    }
                }
            }
        }
        if (project == null || alreadySaved || !photo.exists()
                || photo.length() == 0) {
            // Nothing to recover: capture never happened, was
            // cancelled, or was already saved before the app died.
            if (photo.exists() && photo.length() == 0) photo.delete();
            clearPendingCapture();
            return;
        }
        recoveryShowing = true;
        AlertDialog recovery = new AlertDialog.Builder(this)
                .setTitle("Recover capture?")
                .setMessage("SiteCam was closed while a "
                        + (isVideo ? "video" : "photo")
                        + " capture was in progress, but the file was "
                        + "saved. Add it to \u201c"
                        + project.optString("name") + "\u201d?")
                .setPositiveButton("Add to project", (d, w) -> {
                    // Pending stays until the note/tags prompt or
                    // the document screen completes, so dying
                    // there still recovers the file next launch.
                    long takenAt = pendingTakenAt > 0 ? pendingTakenAt
                            : photo.lastModified() / 1000;
                    if (takenAt <= 0) {
                        takenAt = System.currentTimeMillis() / 1000;
                    }
                    pendingProjectId = projectId;
                    pendingPhotoName = photoName;
                    pendingIsVideo = isVideo;
                    pendingIsDocument = isDocument;
                    pendingTakenAt = takenAt;
                    persistPendingCapture();
                    if (isDocument) {
                        Intent intent = new Intent(this,
                                DocumentActivity.class);
                        intent.putExtra(DocumentActivity.EXTRA_PROJECT_ID,
                                projectId);
                        intent.putExtra(DocumentActivity.EXTRA_FILE_NAME,
                                photoName);
                        intent.putExtra(DocumentActivity.EXTRA_TAKEN_AT,
                                takenAt);
                        if (!launchForResult(intent, REQ_DOCUMENT)) {
                            toast("Document screen unavailable — the "
                                    + "file is kept for recovery.");
                        }
                    } else {
                        promptNoteTags(projectId, photoName, takenAt,
                                isVideo);
                    }
                })
                .setNegativeButton("Discard file", (d, w) -> {
                    photo.delete();
                    clearPendingCapture();
                })
                .setCancelable(false)
                .create();
        recovery.setOnDismissListener(d -> {
            recoveryShowing = false;
            maybeShowOnboarding();
            maybeStartPermissionFlow();
        });
        recovery.show();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        ThumbCache.trim(level);
    }

    @Override
    protected void onDestroy() {
        destroying = true;
        UploadQueue.setChangeListener(null);
        mainHandler.removeCallbacksAndMessages(null);
        // Recreation (dark mode, font scale, locale — not in
        // configChanges) must not leak dialog windows; background
        // work dismissing them later is then a no-op.
        for (AlertDialog d : new ArrayList<>(dialogStack)) {
            try {
                d.dismiss();
            } catch (Exception ignored) {
            }
        }
        dialogStack.clear();
        uploadRefreshPending = false;
        stopLiveFix();
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleOpenIntent(intent);
    }

    /** Deep links from search/timeline/settings (0.6.0). */
    private void handleOpenIntent(Intent intent) {
        if (intent == null) return;
        String projectId = intent.getStringExtra(EXTRA_OPEN_PROJECT);
        boolean openInvoices =
                intent.getBooleanExtra(EXTRA_OPEN_INVOICES, false);
        boolean openServer =
                intent.getBooleanExtra(EXTRA_OPEN_SERVER, false);
        boolean openBranding =
                intent.getBooleanExtra(EXTRA_OPEN_BRANDING, false);
        // Consume the extras: recreation with the same intent
        // must not reopen dialogs or re-navigate.
        intent.removeExtra(EXTRA_OPEN_PROJECT);
        intent.removeExtra(EXTRA_OPEN_INVOICES);
        intent.removeExtra(EXTRA_OPEN_SERVER);
        intent.removeExtra(EXTRA_OPEN_BRANDING);
        if (AppLock.shouldLock(this)) {
            if (projectId == null && !openInvoices && !openServer
                    && !openBranding) {
                return; // plain relaunch: keep any deferred link
            }
            // Never navigate or stack dialogs under the lock
            // screen; onResume replays this after unlock.
            deferredOpenProjectId = projectId;
            deferredOpenInvoices = openInvoices;
            deferredOpenServer = openServer;
            deferredOpenBranding = openBranding;
            return;
        }
        openDeepLink(projectId, openInvoices, openServer, openBranding);
    }

    private void openDeepLink(String projectId, boolean openInvoices,
                              boolean openServer, boolean openBranding) {
        if (projectId != null && loadProject(projectId) != null) {
            showProject(projectId);
            if (openInvoices) {
                Intent invoices = new Intent(this, InvoicesActivity.class);
                invoices.putExtra(InvoicesActivity.EXTRA_PROJECT_ID, projectId);
                launchForResult(invoices, REQ_VIEWER);
            }
            return;
        }
        if (openServer) {
            if (CrewStore.isAdmin(this)) serverSettingsDialog();
            else requireAdmin("change server settings");
        } else if (openBranding) {
            if (CrewStore.isAdmin(this)) brandingDialog();
            else requireAdmin("change company branding");
        }
    }

    @Override
    public void onBackPressed() {
        if (screen == 2) {
            // More sits on top of wherever it was opened from.
            if (openProjectId != null) showProject(openProjectId);
            else showProjects();
        } else if (openProjectId != null) {
            showProjects();
        } else {
            super.onBackPressed();
        }
    }

    // ---------- shell & bottom navigation ----------

    /**
     * Persistent shell: scrolling content over a white bottom bar —
     * Projects | Activity | (raised camera) | Reports | More.
     * Activity and Reports are actions (they open the feed / report
     * options for the open or a picked project); tapping one moves
     * the selected highlight to it until another tab is chosen.
     */
    private View buildShell() {
        FrameLayout shell = new FrameLayout(this);
        shell.setBackgroundColor(BG);
        scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // 16dp page padding; extra at the bottom so content clears
        // the navigation bar and the raised camera button.
        root.setPadding(dp(16), dp(16), dp(16), dp(112));
        scrollView.addView(root);
        shell.addView(scrollView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout navWrap = new LinearLayout(this);
        navWrap.setOrientation(LinearLayout.VERTICAL);
        navWrap.setBackgroundColor(CARD);
        View topDivider = new View(this);
        topDivider.setBackgroundColor(DIVIDER);
        navWrap.addView(topDivider, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1)));
        LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setGravity(Gravity.CENTER_VERTICAL);
        navBar.addView(navItem(0, "🗂", "Projects", v -> {
            keepScroll = false;
            showProjects();
        }));
        navBar.addView(navItem(1, "🔔", "Activity", v -> activityTab()));
        // Centre slot carries the word "Camera" under the raised
        // button: an unlabelled circle is guesswork for a new user.
        LinearLayout cameraSlot = new LinearLayout(this);
        cameraSlot.setOrientation(LinearLayout.VERTICAL);
        cameraSlot.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        TextView cameraLabel = text("Camera", 12, MUTED);
        cameraLabel.setGravity(Gravity.CENTER);
        cameraLabel.setPadding(0, 0, 0, dp(6));
        cameraLabel.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        cameraSlot.addView(cameraLabel);
        navBar.addView(cameraSlot, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        navBar.addView(navItem(3, "📋", "Reports", v -> reportsTab()));
        navBar.addView(navItem(4, "☰", "More", v -> {
            keepScroll = false;
            showMore();
        }));
        navWrap.addView(navBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(64)));
        FrameLayout.LayoutParams navLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        navLp.gravity = Gravity.BOTTOM;
        shell.addView(navWrap, navLp);

        TextView camera = new TextView(this);
        camera.setText("📷");
        camera.setTextSize(26);
        camera.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(ACCENT);
        camera.setBackground(circle);
        camera.setElevation(dp(6));
        camera.setContentDescription("Camera — take a photo");
        camera.setClickable(true);
        camera.setFocusable(true);
        camera.setOnClickListener(v -> cameraTab());
        FrameLayout.LayoutParams camLp = new FrameLayout.LayoutParams(
                dp(60), dp(60));
        camLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        camLp.bottomMargin = dp(34);
        shell.addView(camera, camLp);
        updateNav();
        return shell;
    }

    private View navItem(int index, String icon, String label,
                         View.OnClickListener onClick) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.CENTER);
        item.setMinimumHeight(dp(56));
        item.setContentDescription(label);
        item.setClickable(true);
        item.setFocusable(true);
        item.setOnClickListener(debounced(onClick));
        TextView iconView = new TextView(this);
        iconView.setText(icon);
        iconView.setTextSize(20);
        iconView.setGravity(Gravity.CENTER);
        iconView.setPadding(dp(14), dp(1), dp(14), dp(1));
        iconView.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        item.addView(iconView);
        TextView labelView = new TextView(this);
        labelView.setText(label);
        labelView.setTextSize(12);
        labelView.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        labelView.setGravity(Gravity.CENTER);
        item.addView(labelView);
        navIcons[index] = iconView;
        navLabels[index] = labelView;
        item.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        return item;
    }

    private void updateNav() {
        int selected = screen == 2 ? 4 : navSelected;
        for (int i = 0; i < navLabels.length; i++) {
            if (navLabels[i] == null) continue;
            boolean isSelected = i == selected;
            navLabels[i].setTextColor(isSelected ? ACCENT : MUTED);
            navLabels[i].setTypeface(isSelected
                    ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            navIcons[i].setBackground(isSelected
                    ? rounded(Color.rgb(0xE8, 0xF0, 0xFE), 14, 0) : null);
            View item = (View) navLabels[i].getParent();
            if (item != null) {
                item.setContentDescription(navLabels[i].getText()
                        + (isSelected ? " (selected)" : ""));
                item.setSelected(isSelected);
            }
        }
    }

    private interface ProjectAction {
        void run(String projectId);
    }

    /**
     * Pick a project for a bottom-bar action when none is open.
     * With no projects at all, offer to create the first one.
     */
    private void pickProject(String title, ProjectAction action) {
        pickProject(title, action, null);
    }

    private void pickProject(String title, ProjectAction action,
                             Runnable onCancel) {
        List<JSONObject> projects = new ArrayList<>();
        for (JSONObject p : listProjects()) {
            if (!"archived".equals(ProjectStore.statusOf(p))) {
                projects.add(p);
            }
        }
        if (projects.isEmpty()) {
            if (CrewStore.canWrite(this)) {
                AlertDialog none = new AlertDialog.Builder(this)
                        .setTitle("No projects yet")
                        .setMessage("Create your first project, then "
                                + "captures, activity and reports live "
                                + "inside it.")
                        .setPositiveButton("New project",
                                (d, w) -> newProjectDialog())
                        .setNegativeButton("Cancel", (d, w) -> {
                            if (onCancel != null) onCancel.run();
                        })
                        .create();
                none.setOnCancelListener(d -> {
                    if (onCancel != null) onCancel.run();
                });
                trackDialog(none).show();
            } else {
                toast("No projects yet. An admin or crew member "
                        + "needs to create one first.");
                if (onCancel != null) onCancel.run();
            }
            return;
        }
        String[] labels = new String[projects.size()];
        for (int i = 0; i < projects.size(); i++) {
            JSONObject p = projects.get(i);
            labels[i] = p.optString("name")
                    + (p.optString("client").isEmpty() ? ""
                            : " · " + p.optString("client"));
        }
        AlertDialog picker = new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(labels, (d, which) ->
                        action.run(projects.get(which).optString("id")))
                .setNegativeButton("Cancel", (d, w) -> {
                    if (onCancel != null) onCancel.run();
                })
                .create();
        picker.setOnCancelListener(d -> {
            if (onCancel != null) onCancel.run();
        });
        trackDialog(picker).show();
    }

    /** Bottom-bar highlight back to the screen actually showing. */
    private void resetNavHighlight() {
        navSelected = screen == 2 ? 4 : 0;
        updateNav();
    }

    /** Centre camera button: capture in the open or a picked project. */
    private void cameraTab() {
        if (!requireWrite("capture")) return;
        if (openProjectId != null) {
            JSONObject open = loadProject(openProjectId);
            if (open != null && "archived".equals(
                    ProjectStore.statusOf(open))) {
                toast("“" + open.optString("name")
                        + "” is archived — change its status or pick "
                        + "another project to capture into.");
                pickProject("Capture photo in…", id -> {
                    showProject(id);
                    capturePhoto(id, false);
                });
                return;
            }
            capturePhoto(openProjectId, false);
        } else {
            pickProject("Capture photo in…", id -> {
                showProject(id);
                capturePhoto(id, false);
            });
        }
    }

    private void openFeed(String projectId) {
        Intent intent = new Intent(this, FeedActivity.class);
        intent.putExtra(FeedActivity.EXTRA_PROJECT_ID, projectId);
        launchForResult(intent, REQ_VIEWER);
    }

    /** Activity tab: the feed needs a project, so pick one if needed. */
    private void activityTab() {
        // Highlight only once the feed actually opens; a cancelled
        // picker used to leave Activity lit over the project list.
        if (openProjectId != null) {
            navSelected = 1;
            updateNav();
            openFeed(openProjectId);
        } else {
            pickProject("Activity for…", id -> {
                navSelected = 1;
                updateNav();
                openFeed(id);
            }, this::resetNavHighlight);
        }
    }

    private void reportsTab() {
        if (!requireWrite("create or share reports")) {
            resetNavHighlight();
            return;
        }
        if (openProjectId != null) {
            navSelected = 3;
            updateNav();
            reportOptionsDialog(openProjectId);
        } else {
            pickProject("Report for…", id -> {
                navSelected = 3;
                updateNav();
                reportOptionsDialog(id);
            }, this::resetNavHighlight);
        }
    }


    // ---------- project list ----------

    private void showProjects() {
        screen = 0;
        navSelected = 0;
        final int restoreScroll = keepScroll && scrollView != null
                ? scrollView.getScrollY() : 0;
        keepScroll = false;
        openProjectId = null;
        updateNav();
        root.removeAllViews();
        if (restoreScroll > 0 && scrollView != null) {
            scrollView.post(
                    () -> scrollView.scrollTo(0, restoreScroll));
        } else {
            scrollToTop();
        }

        // Top bar: logo, app name, global search.
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        int logoRes = getResources().getIdentifier(
                "ic_logo", "drawable", getPackageName());
        logo.setImageResource(logoRes != 0 ? logoRes
                : R.drawable.ic_launcher);
        logo.setContentDescription("SiteCam logo");
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(
                dp(36), dp(36));
        logoLp.setMargins(0, 0, dp(10), 0);
        logo.setLayoutParams(logoLp);
        topBar.addView(logo);
        TextView title = boldText("SiteCam", 24, TEXT);
        title.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        topBar.addView(title);
        TextView searchButton = new TextView(this);
        searchButton.setText("🔍");
        searchButton.setTextSize(20);
        searchButton.setGravity(Gravity.CENTER);
        searchButton.setBackground(rounded(CARD, 22, DIVIDER));
        searchButton.setContentDescription("Search all captures");
        searchButton.setOnClickListener(v -> launchForResult(
                new Intent(this, SearchActivity.class), REQ_VIEWER));
        topBar.addView(searchButton, new LinearLayout.LayoutParams(
                dp(48), dp(48)));
        root.addView(topBar);
        root.addView(text("You are " + CrewStore.describeCurrent(this)
                + (CrewStore.isViewer(this)
                        ? " · read-only" : ""), 13, MUTED));

        // Server setup banner until a server is configured.
        if (!ServerSettings.load(this).isConfigured()) {
            LinearLayout banner = card();
            banner.setBackground(rounded(
                    Color.rgb(0xFF, 0xF7, 0xE6), 16, AMBER));
            banner.setContentDescription(
                    "Connect your server to auto-upload");
            banner.setOnClickListener(v -> {
                if (CrewStore.isAdmin(this)) {
                    serverSettingsDialog();
                } else {
                    toast("No server is set up yet, so captures stay "
                            + "on this phone. Only an admin can connect "
                            + "a server (More > Server settings).");
                }
            });
            LinearLayout bannerRow = new LinearLayout(this);
            bannerRow.setOrientation(LinearLayout.HORIZONTAL);
            bannerRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView cloud = text("☁", 24, Ui.AMBER_TEXT);
            cloud.setGravity(Gravity.CENTER);
            cloud.setLayoutParams(new LinearLayout.LayoutParams(
                    dp(44), LinearLayout.LayoutParams.WRAP_CONTENT));
            bannerRow.addView(cloud);
            LinearLayout bannerTexts = new LinearLayout(this);
            bannerTexts.setOrientation(LinearLayout.VERTICAL);
            bannerTexts.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            bannerTexts.addView(boldText(
                    "Connect your server to auto-upload", 16, TEXT));
            bannerTexts.addView(text(CrewStore.isAdmin(this)
                    ? "Optional: back photos up to a server you own "
                            + "(e.g. Nextcloud). Tap to set up — or "
                            + "ignore this and keep them on the phone."
                    : "Captures stay on this phone until an admin "
                            + "connects your server.", 13, MUTED));
            bannerRow.addView(bannerTexts);
            bannerRow.addView(text("›", 22, MUTED));
            banner.addView(bannerRow);
            root.addView(banner);
        }

        // Inline search + status filter chips.
        final LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        EditText searchField = styleInput(new EditText(this));
        searchField.setHint("Search projects by name, client or address");
        searchField.setSingleLine(true);
        searchField.setText(projectQuery);
        searchField.setSelection(searchField.getText().length());
        searchField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start,
                                          int count, int after) {}
            @Override
            public void onTextChanged(CharSequence s, int start,
                                      int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                projectQuery = s.toString();
                projectListLimit = 60;
                // Debounce: rebuilding every project card (and
                // queueing its cover thumb) per keystroke janked
                // typing with many projects.
                if (projectSearchRender != null) {
                    mainHandler.removeCallbacks(projectSearchRender);
                }
                projectSearchRender = () -> {
                    if (listContainer.getParent() != null) {
                        renderProjectList(listContainer);
                    }
                };
                mainHandler.postDelayed(projectSearchRender, 150);
            }
        });
        root.addView(searchField);

        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipScroll.addView(chipRow);
        root.addView(chipScroll);
        renderStatusChips(chipRow, listContainer);

        // With no projects yet the empty card carries the single
        // New Project button; two identical primaries confuse.
        // Cached: listProjects() here re-parsed every project.json
        // on the UI thread, then renderProjectList parsed again.
        if (CrewStore.canWrite(this)
                && !listProjectsCached().isEmpty()) {
            root.addView(primaryButton("+ New Project",
                    v -> newProjectDialog()));
        }
        root.addView(listContainer);
        renderProjectList(listContainer);
    }

    private void renderStatusChips(LinearLayout chipRow,
                                   LinearLayout listContainer) {
        chipRow.removeAllViews();
        String[] values = {"all", "active", "on_hold", "complete",
                "archived"};
        String[] labels = {"All", "Active", "On hold", "Complete",
                "Archived"};
        for (int i = 0; i < values.length; i++) {
            final String value = values[i];
            chipRow.addView(chip(labels[i], value.equals(projectFilter),
                    v -> {
                        projectFilter = value;
                        projectListLimit = 60;
                        renderStatusChips(chipRow, listContainer);
                        renderProjectList(listContainer);
                    }));
        }
    }

    /** Project cards, filtered by the status chip and search text. */
    private void renderProjectList(LinearLayout listContainer) {
        listContainer.removeAllViews();
        List<JSONObject> projects = listProjectsCached();
        String query = projectQuery.trim().toLowerCase(java.util.Locale.US);
        List<JSONObject> shown = new ArrayList<>();
        for (JSONObject project : projects) {
            String status = ProjectStore.statusOf(project);
            boolean statusOk = "all".equals(projectFilter)
                    ? !"archived".equals(status)
                    : projectFilter.equals(status);
            boolean queryOk = query.isEmpty()
                    || project.optString("name")
                            .toLowerCase(java.util.Locale.US).contains(query)
                    || project.optString("client")
                            .toLowerCase(java.util.Locale.US).contains(query)
                    || project.optString("address")
                            .toLowerCase(java.util.Locale.US).contains(query);
            if (statusOk && queryOk) shown.add(project);
        }
        if (shown.isEmpty()) {
            LinearLayout empty = card();
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setPadding(dp(24), dp(32), dp(24), dp(32));
            TextView glyph = text("🗂", 40, MUTED);
            glyph.setGravity(Gravity.CENTER);
            empty.addView(glyph);
            TextView heading = boldText(projects.isEmpty()
                    ? "No projects yet"
                    : "Nothing matches", 18, TEXT);
            heading.setGravity(Gravity.CENTER);
            empty.addView(heading);
            TextView body = text(projects.isEmpty()
                    ? (CrewStore.canWrite(this)
                            ? "Create a project for the job you're on, "
                                    + "then capture stamped photos as "
                                    + "you work."
                            : "When a project is created for you, "
                                    + "it will show up here.")
                    : "Try a different search, or pick another "
                            + "status filter above.", 14, MUTED);
            body.setGravity(Gravity.CENTER);
            empty.addView(body);
            if (projects.isEmpty() && CrewStore.canWrite(this)) {
                empty.addView(primaryButton("+ New Project",
                        v -> newProjectDialog()));
            } else if (!projects.isEmpty()) {
                empty.addView(secondaryButton("Show all projects",
                        v -> {
                            projectQuery = "";
                            projectFilter = "all";
                            showProjects();
                        }));
            }
            listContainer.addView(empty);
            return;
        }
        // Page the cards like the photo grid: every card is a live
        // view queueing a cover decode, so a few hundred projects
        // built a few hundred views before first paint.
        int limit = Math.min(shown.size(), projectListLimit);
        for (int i = 0; i < limit; i++) {
            listContainer.addView(projectCard(shown.get(i)));
        }
        if (limit < shown.size()) {
            listContainer.addView(secondaryButton(
                    "Show more projects (" + limit + " of "
                            + shown.size() + " shown)", v -> {
                        projectListLimit += 60;
                        renderProjectList(listContainer);
                    }));
        }
    }

    private View projectCard(JSONObject p) {
        final String id = p.optString("id");
        JSONArray captures = p.optJSONArray("captures");
        int captureCount = captures == null ? 0 : captures.length();
        int favourites = 0;
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c != null && c.optBoolean("favourite")) favourites++;
            }
        }
        String sub = p.optString("client");
        if (!p.optString("address").isEmpty()) {
            sub = sub.isEmpty() ? p.optString("address")
                    : sub + " · " + p.optString("address");
        }
        LinearLayout card = card();
        card.setContentDescription("Open project " + p.optString("name"));
        card.setOnClickListener(debounced(v -> showProject(id)));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout coverFrame = new FrameLayout(this);
        LinearLayout.LayoutParams coverLp = new LinearLayout.LayoutParams(
                dp(72), dp(72));
        coverLp.setMargins(0, 0, dp(14), 0);
        coverFrame.setLayoutParams(coverLp);
        JSONObject coverCapture = ProjectStore.coverCapture(p);
        if (coverCapture != null) {
            ImageView cover = new ImageView(this);
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.setBackgroundColor(DIVIDER);
            cover.setContentDescription("Cover photo for "
                    + p.optString("name"));
            roundedClip(cover, 12);
            coverFrame.addView(cover, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            boolean coverVideo = "video".equals(
                    coverCapture.optString("kind"))
                    || coverCapture.optString("file_name")
                            .toLowerCase().endsWith(".mp4");
            ThumbCache.loadInto(cover,
                    ProjectStore.displayFile(this, id, coverCapture),
                    216, coverVideo);
        } else {
            int[] palette = {NAVY, ACCENT, Color.rgb(0x1E, 0x7A, 0x34),
                    Color.rgb(0x5E, 0x35, 0xB1), Color.rgb(0xB3, 0x26, 0x1E),
                    Color.rgb(0xE0, 0x8A, 0x3C)};
            TextView placeholder = new TextView(this);
            String name = p.optString("name").trim();
            placeholder.setText(name.isEmpty() ? "?"
                    : name.substring(0, name.offsetByCodePoints(0, 1))
                            .toUpperCase(java.util.Locale.US));
            placeholder.setTextSize(30);
            placeholder.setTypeface(Typeface.DEFAULT_BOLD);
            placeholder.setTextColor(Color.WHITE);
            placeholder.setGravity(Gravity.CENTER);
            placeholder.setBackground(rounded(palette[(name.hashCode() & 0x7fffffff)
                            % palette.length], 12, 0));
            placeholder.setContentDescription(
                    "No cover photo for " + p.optString("name"));
            coverFrame.addView(placeholder, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
        }
        row.addView(coverFrame);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        texts.addView(boldText(p.optString("name"), 17, TEXT));
        if (!sub.isEmpty()) texts.addView(text(sub, 14, MUTED));
        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.HORIZONTAL);
        meta.setGravity(Gravity.CENTER_VERTICAL);
        meta.addView(statusChip(ProjectStore.statusOf(p)));
        meta.addView(text(captureCount
                + (captureCount == 1 ? " capture" : " captures")
                + (favourites > 0 ? " · ★ " + favourites : ""),
                13, MUTED));
        texts.addView(meta);
        row.addView(texts);
        row.addView(text("›", 22, MUTED));
        card.addView(row);
        return card;
    }

    /**
     * More: everything that used to be the home-screen button wall,
     * grouped. Project-scoped rows act on the open project when
     * there is one, and say so in their subtitle.
     */
    private void showMore() {
        screen = 2;
        navSelected = 4;
        final int restoreScroll = keepScroll && scrollView != null
                ? scrollView.getScrollY() : 0;
        keepScroll = false;
        updateNav();
        root.removeAllViews();
        if (restoreScroll > 0 && scrollView != null) {
            scrollView.post(
                    () -> scrollView.scrollTo(0, restoreScroll));
        } else {
            scrollToTop();
        }
        root.addView(boldText("More", 24, TEXT));
        root.addView(text("You are " + CrewStore.describeCurrent(this)
                + (CrewStore.isViewer(this) ? " · read-only" : ""),
                13, MUTED));
        final String projectId = openProjectId;
        JSONObject open = projectId == null ? null : loadProject(projectId);
        String openName = open == null ? "" : open.optString("name");

        root.addView(sectionTitle("Job tools"));
        LinearLayout tools = card();
        addRows(tools,
                listRow("☑", "Checklists & forms",
                        projectId == null
                                ? "Pick a project, then tick off its "
                                        + "checklist"
                                : "Checklist and forms for \u201c"
                                        + openName + "\u201d",
                        v -> {
                            if (projectId != null) {
                                Intent intent = new Intent(
                                        this, FormsActivity.class);
                                intent.putExtra(
                                        FormsActivity.EXTRA_PROJECT_ID,
                                        projectId);
                                launchForResult(intent, REQ_VIEWER);
                            } else {
                                pickProject("Checklists for…", id -> {
                                    Intent intent = new Intent(
                                            this, FormsActivity.class);
                                    intent.putExtra(
                                            FormsActivity.EXTRA_PROJECT_ID,
                                            id);
                                    launchForResult(intent, REQ_VIEWER);
                                });
                            }
                        }));
        root.addView(tools);

        root.addView(sectionTitle("Server & sync"));
        LinearLayout server = card();
        addRows(server,
                listRow("🖥", "Server settings",
                        ServerSettings.load(this).describe(), v -> {
                            if (CrewStore.isAdmin(this)) {
                                serverSettingsDialog();
                            } else {
                                toast("Only an admin can change server "
                                        + "settings.");
                            }
                        }),
                listRow("⬇", "Download shared projects",
                        "Projects a teammate shared on your server",
                        v -> {
                            if (requireWrite("download shared projects")) {
                                discoverShared();
                            }
                        }),
                listRow("⇅", "Sync now",
                        projectId == null
                                ? "Pick a project to swap changes "
                                        + "with your server"
                                : "Swap changes for \u201c" + openName
                                        + "\u201d with your server",
                        v -> {
                            if (!requireWrite("sync")) return;
                            if (projectId != null) syncNow(projectId);
                            else pickProject("Sync…", this::syncNow);
                        }));
        root.addView(server);

        root.addView(sectionTitle("Crew & company"));
        LinearLayout crew = card();
        addRows(crew,
                listRow("👥", "Crew & roles",
                        CrewStore.describeCurrent(this),
                        v -> launchForResult(
                                new Intent(this, CrewActivity.class),
                                REQ_VIEWER)),
                listRow("🏢", "Company branding",
                        BrandingSettings.load(this).describe(this), v -> {
                            if (CrewStore.isAdmin(this)) {
                                brandingDialog();
                            } else {
                                toast("Only an admin can change company "
                                        + "branding.");
                            }
                        }));
        root.addView(crew);

        root.addView(sectionTitle("Find"));
        LinearLayout find = card();
        addRows(find,
                listRow("🔍", "Search", "Across all projects",
                        v -> launchForResult(
                                new Intent(this, SearchActivity.class),
                                REQ_VIEWER)),
                listRow("📍", "Map",
                        projectId == null ? "Pins for all projects"
                                : "Pins for \u201c" + openName + "\u201d",
                        v -> {
                            Intent intent = new Intent(
                                    this, MapActivity.class);
                            if (projectId != null) {
                                intent.putExtra(
                                        MapActivity.EXTRA_PROJECT_ID,
                                        projectId);
                            }
                            launchForResult(intent, REQ_VIEWER);
                        }),
                listRow("🕘", "Timeline",
                        projectId == null ? "All projects by date"
                                : "\u201c" + openName + "\u201d by date",
                        v -> {
                            Intent intent = new Intent(
                                    this, TimelineActivity.class);
                            if (projectId != null) {
                                intent.putExtra(
                                        TimelineActivity.EXTRA_PROJECT_ID,
                                        projectId);
                            }
                            launchForResult(intent, REQ_VIEWER);
                        }),
                listRow("⧉", "Duplicates",
                        projectId == null
                                ? "Identical captures across all projects"
                                : "Identical captures in \u201c"
                                        + openName + "\u201d",
                        v -> duplicatesDialog(projectId)));
        root.addView(find);

        root.addView(sectionTitle("Data"));
        LinearLayout data = card();
        addRows(data,
                listRow("💾", "Data, backup & storage",
                        projectId == null
                                ? "Export, backup, restore and storage"
                                : "Export & storage for \u201c"
                                        + openName + "\u201d",
                        v -> {
                            Intent intent = new Intent(
                                    this, DataActivity.class);
                            if (projectId != null) {
                                intent.putExtra(
                                        DataActivity.EXTRA_PROJECT_ID,
                                        projectId);
                            }
                            launchForResult(intent, REQ_VIEWER);
                        }));
        root.addView(data);

        root.addView(sectionTitle("App"));
        LinearLayout app = card();
        addRows(app,
                listRow("⚙", "Settings", "Camera, stamps, lock and more",
                        v -> launchForResult(
                                new Intent(this, SettingsActivity.class),
                                REQ_VIEWER)),
                listRow("ℹ", "About SiteCam", Native.version(),
                        v -> aboutDialog()));
        root.addView(app);
    }

    private void aboutDialog() {
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("About SiteCam")
                .setMessage(Native.version() + "\n\n"
                        + "Your site, your server. Job-site photo and "
                        + "video documentation that saves straight to "
                        + "the server you configure — WebDAV, "
                        + "S3-compatible or HTTPS.\n\n"
                        + "No account, no default cloud, no trackers: "
                        + "the only network traffic is to the endpoint "
                        + "you set.")
                .setPositiveButton("Done", null)
                .create()).show();
    }

    /**
     * Generated project summary (on-device equivalent of a cloud
     * AI digest): the Rust core computes counts, completion,
     * deadline state and highlights from project data; nothing
     * leaves the phone unless the user shares the text.
     */
    private void summaryDialog(String projectId) {
        JSONObject project = loadProject(projectId);
        if (project == null) {
            toast("Project not found.");
            return;
        }
        // Serialising a large project + core summary is not UI
        // work; it froze the tap on big projects.
        new Thread(() -> {
            String text = Integrations.summaryText(this, project);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (text.isEmpty()) {
                    toast("Could not generate the summary.");
                    return;
                }
                trackDialog(new AlertDialog.Builder(this)
                        .setTitle("Project summary")
                        .setMessage(text)
                        .setPositiveButton("Share summary", (d, w) ->
                                Integrations.shareSummaryText(
                                        this, projectId))
                        .setNegativeButton("Close", null)
                        .create()).show();
            });
        }).start();
    }

    /**
     * Duplicate captures by SHA-256 (0.6.0), across all projects or
     * one project. Tapping a copy opens it; deleting stays the
     * normal long-press/admin flow so nothing is removed by accident.
     */
    private void duplicatesDialog(String onlyProjectId) {
        if (duplicatesInFlight) return;
        duplicatesInFlight = true;
        AlertDialog progress = trackDialog(Ui.progressDialog(this,
                "Duplicates",
                "Checking for duplicate and similar captures…"));
        progress.setCancelable(false);
        progress.setCanceledOnTouchOutside(false);
        new Thread(() -> {
            String json;
            String nearJson;
            try {
                // Backfill perceptual hashes for captures taken
                // before on-device analysis existed, then group
                // exact (SHA-256) and near (dHash) duplicates.
                ImageAnalysis.ensureAnalysedAll(this);
                String all = ProjectStore.allProjectsJson(this);
                json = Native.duplicatesJson(all);
                nearJson = Native.nearDuplicatesJson(all, 6);
            } catch (Exception e) {
                runOnUiThread(() -> {
                    duplicatesInFlight = false;
                    progress.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        toast("Could not check duplicates: "
                                + e.getMessage());
                    }
                });
                return;
            }
            runOnUiThread(() -> {
                duplicatesInFlight = false;
                progress.dismiss();
                if (isFinishing() || isDestroyed()) return;
                try {
                    JSONArray groups = new JSONArray(json);
                    List<String> labels = new ArrayList<>();
                    List<String[]> targets = new ArrayList<>();
                    for (int i = 0; i < groups.length(); i++) {
                        JSONObject group = groups.optJSONObject(i);
                        if (group == null) continue;
                        JSONArray copies = group.optJSONArray("captures");
                        if (copies == null) continue;
                        boolean relevant = onlyProjectId == null;
                        for (int j = 0; j < copies.length() && !relevant; j++) {
                            JSONObject copy = copies.optJSONObject(j);
                            relevant = copy != null && onlyProjectId.equals(
                                    copy.optString("project_id"));
                        }
                        if (!relevant) continue;
                        labels.add("⧉ " + copies.length()
                                + " identical captures");
                        targets.add(null);
                        for (int j = 0; j < copies.length(); j++) {
                            JSONObject copy = copies.optJSONObject(j);
                            if (copy == null) continue;
                            labels.add("   " + copy.optString("file_name")
                                    + " · " + copy.optString("project_name"));
                            targets.add(new String[]{
                                    copy.optString("project_id"),
                                    copy.optString("capture_id")});
                        }
                    }
                    JSONArray nearGroups = new JSONArray(nearJson);
                    for (int i = 0; i < nearGroups.length(); i++) {
                        JSONObject group = nearGroups.optJSONObject(i);
                        if (group == null) continue;
                        JSONArray copies = group.optJSONArray("captures");
                        if (copies == null) continue;
                        boolean relevant = onlyProjectId == null;
                        for (int j = 0; j < copies.length() && !relevant; j++) {
                            JSONObject copy = copies.optJSONObject(j);
                            relevant = copy != null && onlyProjectId.equals(
                                    copy.optString("project_id"));
                        }
                        if (!relevant) continue;
                        labels.add("≈ " + copies.length()
                                + " similar captures (same scene, "
                                + "different files)");
                        targets.add(null);
                        for (int j = 0; j < copies.length(); j++) {
                            JSONObject copy = copies.optJSONObject(j);
                            if (copy == null) continue;
                            labels.add("   " + copy.optString("file_name")
                                    + " · " + copy.optString("project_name"));
                            targets.add(new String[]{
                                    copy.optString("project_id"),
                                    copy.optString("capture_id")});
                        }
                    }
                    if (labels.isEmpty()) {
                        trackDialog(new AlertDialog.Builder(this)
                                .setTitle("Duplicates")
                                .setMessage("No duplicate or similar "
                                        + "captures found.")
                                .setPositiveButton("Done", null)
                                .create()).show();
                        return;
                    }
                    // Group headers are disabled rows, not dead taps.
                    ArrayAdapter<String> adapter =
                            new ArrayAdapter<String>(this,
                                    android.R.layout
                                            .simple_list_item_1,
                                    labels) {
                                @Override
                                public boolean isEnabled(int position) {
                                    return targets.get(position) != null;
                                }

                                @Override
                                public boolean areAllItemsEnabled() {
                                    return false;
                                }
                            };
                    trackDialog(new AlertDialog.Builder(this)
                            .setTitle("Duplicates & similar photos")
                            .setAdapter(adapter, (dialog, which) -> {
                                String[] target = targets.get(which);
                                if (target == null) return;
                                Intent intent = new Intent(this,
                                        PhotoViewerActivity.class);
                                intent.putExtra(
                                        PhotoViewerActivity.EXTRA_PROJECT_ID,
                                        target[0]);
                                intent.putExtra(
                                        PhotoViewerActivity.EXTRA_CAPTURE_ID,
                                        target[1]);
                                launchForResult(intent, REQ_VIEWER);
                            })
                            .setNegativeButton("Close", null)
                            .create()).show();
                } catch (Exception e) {
                    toast("Could not check duplicates: " + e.getMessage());
                }
            });
        }).start();
    }

    private void newProjectDialog() {
        if (!requireWrite("create projects")) return;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        EditText name = styleInput(new EditText(this));
        name.setHint("Project name (e.g. Kitchen refit)");
        EditText client = styleInput(new EditText(this));
        client.setHint("Client (optional)");
        EditText address = styleInput(new EditText(this));
        address.setHint("Site address (optional)");
        EditText due = styleInput(new EditText(this));
        due.setHint("Due date YYYY-MM-DD (optional)");
        TextView error = text("", 14, Color.rgb(0xB3, 0x26, 0x1E));
        form.addView(name);
        form.addView(client);
        form.addView(address);
        form.addView(due);
        form.addView(error);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("New project")
                .setView(form)
                .setPositiveButton("Create", null)
                .setNegativeButton("Cancel", null)
                .create();
        trackDialog(dialog);
        dialog.setOnShowListener(d -> dialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String projectName = name.getText().toString().trim();
            if (projectName.isEmpty()) {
                error.setText("Give the project a name first.");
                name.requestFocus();
                return;
            }
            String dueDate = due.getText().toString().trim();
            if (!dueDate.isEmpty() && !Integrations.validDueDate(dueDate)) {
                error.setText("Due date must look like YYYY-MM-DD, "
                        + "or be left empty.");
                due.requestFocus();
                return;
            }
            try {
                JSONObject p = new JSONObject();
                p.put("id", UUID.randomUUID().toString());
                p.put("name", projectName);
                p.put("client", client.getText().toString().trim());
                p.put("address", address.getText().toString().trim());
                p.put("created_at", System.currentTimeMillis() / 1000);
                p.put("captures", new JSONArray());
                p.put("checklist", new JSONArray());
                p.put("pairs", new JSONArray());
                p.put("sequences", new JSONArray());
                p.put("forms", new JSONArray());
                p.put("invoices", new JSONArray());
                p.put("signoffs", new JSONArray());
                p.put("updated_at", System.currentTimeMillis() / 1000);
                p.put("crew", new JSONArray());
                p.put("status", "active");
                p.put("cover_capture_id", "");
                p.put("due_date", dueDate);
                p.put("comments", new JSONArray());
                p.put("activity", new JSONArray());
                ActivityLog.append(this, p, "project",
                        "Created the project", "");
                if (!saveProject(p)) {
                    error.setText("Could not save the project. "
                            + "Check storage and try again.");
                    return;
                }
                dialog.dismiss();
                showProject(p.getString("id"));
            } catch (Exception e) {
                error.setText("Could not create project: "
                        + e.getMessage());
            }
        }));
        dialog.show();
    }

    /** Edit name/client/address (admin only). */
    private void editProjectDialog(String projectId) {
        if (!requireAdmin("edit projects")) return;
        JSONObject project = loadProject(projectId);
        if (project == null) {
            toast("Project not found.");
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        EditText name = styleInput(new EditText(this));
        name.setHint("Project name");
        name.setText(project.optString("name"));
        EditText client = styleInput(new EditText(this));
        client.setHint("Client (optional)");
        client.setText(project.optString("client"));
        EditText address = styleInput(new EditText(this));
        address.setHint("Site address (optional)");
        address.setText(project.optString("address"));
        EditText due = styleInput(new EditText(this));
        due.setHint("Due date YYYY-MM-DD (optional)");
        due.setText(project.optString("due_date"));
        TextView error = text("", 14, Color.rgb(0xB3, 0x26, 0x1E));
        form.addView(name);
        form.addView(client);
        form.addView(address);
        form.addView(due);
        form.addView(error);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Edit project")
                .setView(form)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null)
                .create();
        trackDialog(dialog);
        dialog.setOnShowListener(d -> dialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String projectName = name.getText().toString().trim();
            if (projectName.isEmpty()) {
                error.setText("Give the project a name first.");
                name.requestFocus();
                return;
            }
            String dueDate = due.getText().toString().trim();
            if (!dueDate.isEmpty() && !Integrations.validDueDate(dueDate)) {
                error.setText("Due date must look like YYYY-MM-DD, "
                        + "or be left empty.");
                due.requestFocus();
                return;
            }
            JSONObject fresh = loadProject(projectId);
            if (fresh == null) {
                error.setText("Project not found.");
                return;
            }
            try {
                fresh.put("name", projectName);
                fresh.put("client", client.getText().toString().trim());
                fresh.put("address", address.getText().toString().trim());
                fresh.put("due_date", dueDate);
                ActivityLog.append(this, fresh, "project",
                        "Edited project details", "");
            } catch (Exception e) {
                error.setText("Could not edit project: "
                        + e.getMessage());
                return;
            }
            if (!saveProject(fresh)) {
                error.setText("Could not save. Check storage "
                        + "and try again.");
                return;
            }
            dialog.dismiss();
            toast("Project saved.");
            showProject(projectId);
        }));
        dialog.show();
    }

    /** Delete a project and its files (admin only, confirmed). */
    private void deleteProjectDialog(String projectId) {
        if (!requireAdmin("delete projects")) return;
        JSONObject project = loadProject(projectId);
        if (project == null) {
            toast("Project not found.");
            return;
        }
        int captures = project.optJSONArray("captures") == null ? 0
                : project.optJSONArray("captures").length();
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("Delete “" + project.optString("name") + "”?")
                .setMessage("This permanently deletes the project and "
                        + "its " + captures + " capture(s), reports "
                        + "and files on this phone. Copies already "
                        + "uploaded to your server are not touched. "
                        + "This cannot be undone.")
                .setPositiveButton("Delete project", (d, w) -> {
                    File dir = ProjectStore.projectDir(this, projectId);
                    try {
                        File parent = ProjectStore.projectsDir(this)
                                .getCanonicalFile();
                        File canonical = dir.getCanonicalFile();
                        if (!parent.equals(canonical.getParentFile())) {
                            toast("Refusing to delete outside the "
                                    + "projects folder.");
                            return;
                        }
                    } catch (Exception e) {
                        toast("Could not delete project: "
                                + e.getMessage());
                        return;
                    }
                    // Recursive delete of a large project on the UI
                    // thread froze the app (ANR risk).
                    AlertDialog progress = trackDialog(
                            Ui.progressDialog(this, "Deleting project",
                                    "Removing the project and its "
                                            + "files from this phone…"));
                    progress.setCancelable(false);
                    progress.setCanceledOnTouchOutside(false);
                    new Thread(() -> {
                        boolean deleted = deleteRecursively(dir);
                        runOnUiThread(() -> {
                            progress.dismiss();
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            if (!deleted) {
                                toast("Could not delete every "
                                        + "project file. The project "
                                        + "may still be listed.");
                                refreshCurrent();
                                return;
                            }
                            captureFilters.remove(projectId);
                            captureFilterLabels.remove(projectId);
                            if (projectId.equals(pendingProjectId)) {
                                clearPendingCapture();
                            }
                            toast("Project deleted.");
                            keepScroll = false;
                            showProjects();
                        });
                    }).start();
                })
                .setNegativeButton("Cancel", null)
                .create()).show();
    }

    private boolean deleteRecursively(File file) {
        if (file == null || !file.exists()) return true;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!deleteRecursively(child)) return false;
                }
            }
        }
        return file.delete();
    }

    // ---------- one project ----------

    private void showProject(String id) {
        JSONObject p = loadProject(id);
        if (p == null) {
            toast("Project not found.");
            showProjects();
            return;
        }
        if (!id.equals(openProjectId)) projectTab = 0;
        openProjectId = id;
        screen = 1;
        updateNav();
        final int restoreScroll = keepScroll && scrollView != null
                ? scrollView.getScrollY() : 0;
        keepScroll = false;
        root.removeAllViews();

        // Back affordance.
        TextView back = boldText("← Projects", 16, ACCENT);
        back.setMinimumHeight(dp(48));
        back.setGravity(Gravity.CENTER_VERTICAL);
        back.setContentDescription("Back to all projects");
        back.setOnClickListener(v -> showProjects());
        root.addView(back);

        // Cover header: cover photo, or a navy placeholder.
        FrameLayout header = new FrameLayout(this);
        roundedClip(header, 16);
        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(132));
        headerLp.setMargins(0, 0, 0, dp(12));
        header.setLayoutParams(headerLp);
        JSONObject coverCapture = ProjectStore.coverCapture(p);
        if (coverCapture != null) {
            ImageView cover = new ImageView(this);
            cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cover.setBackgroundColor(NAVY);
            cover.setContentDescription(
                    "Cover photo for " + p.optString("name"));
            header.addView(cover, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
            boolean coverVideo = "video".equals(
                    coverCapture.optString("kind"))
                    || coverCapture.optString("file_name")
                            .toLowerCase().endsWith(".mp4");
            ThumbCache.loadInto(cover,
                    ProjectStore.displayFile(this, id, coverCapture),
                    720, coverVideo);
        } else {
            header.setBackgroundColor(NAVY);
            TextView placeholder = boldText(p.optString("name"), 22,
                    Color.WHITE);
            placeholder.setGravity(Gravity.BOTTOM | Gravity.START);
            placeholder.setPadding(dp(16), dp(16), dp(16), dp(16));
            header.addView(placeholder, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT));
        }
        root.addView(header);

        root.addView(boldText(p.optString("name"), 22, TEXT));
        String sub = p.optString("client");
        if (!p.optString("address").isEmpty()) {
            sub = sub.isEmpty() ? p.optString("address")
                    : sub + " · " + p.optString("address");
        }
        if (!p.optString("due_date").trim().isEmpty()) {
            String dueLine = "Due " + p.optString("due_date").trim();
            sub = sub.isEmpty() ? dueLine : sub + " · " + dueLine;
        }
        if (!sub.isEmpty()) root.addView(text(sub, 15, MUTED));
        root.addView(text("You are " + CrewStore.describeCurrent(this)
                + (CrewStore.isViewer(this)
                        ? " · read-only: capture and editing are off" : ""),
                13, MUTED));

        // Status chip + change (writers only, as before).
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.addView(statusChip(ProjectStore.statusOf(p)));
        View statusSpacer = new View(this);
        statusRow.addView(statusSpacer, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (CrewStore.canWrite(this)) {
            Button changeStatus = secondaryButton("Change status…",
                    v -> projectStatusDialog(id, p));
            changeStatus.setMinHeight(dp(48));
            changeStatus.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            statusRow.addView(changeStatus);
        }
        root.addView(statusRow);

        SyncEngine.maybeAutoSync(this, id,
                () -> runOnUiThread(() -> {
                    if (screen == 1 && id.equals(openProjectId)
                            && !isFinishing()) {
                        keepScroll = true;
                        showProject(id);
                    }
                }));

        // Primary capture row: Photo is the one blue action.
        // Archived projects get an explanation instead of buttons
        // that only toast "archived" when tapped.
        if ("archived".equals(ProjectStore.statusOf(p))) {
            LinearLayout archived = card();
            archived.addView(text("🗄 Archived — hidden from the "
                    + "project list and capture is off. Change the "
                    + "status above to work on it again.", 14, MUTED));
            root.addView(archived);
        } else if (CrewStore.canWrite(this)) {
            LinearLayout captureRow = new LinearLayout(this);
            captureRow.setOrientation(LinearLayout.HORIZONTAL);
            Button photo = primaryButton("📷 Photo",
                    v -> capturePhoto(id, false));
            LinearLayout.LayoutParams photoLp =
                    new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f);
            photoLp.setMargins(0, dp(4), 0, dp(4));
            photo.setLayoutParams(photoLp);
            Button video = secondaryButton("🎥 Video",
                    v -> capturePhoto(id, true));
            LinearLayout.LayoutParams videoLp =
                    new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            videoLp.setMargins(dp(8), dp(4), dp(8), dp(4));
            video.setLayoutParams(videoLp);
            Button scan = secondaryButton("📄 Scan",
                    v -> captureDocument(id));
            LinearLayout.LayoutParams scanLp =
                    new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            scanLp.setMargins(0, dp(4), 0, dp(4));
            scan.setLayoutParams(scanLp);
            captureRow.addView(photo);
            captureRow.addView(video);
            captureRow.addView(scan);
            root.addView(captureRow);
        } else {
            LinearLayout readOnly = card();
            readOnly.addView(text("👁 Read-only — you can view "
                    + "everything in this project; capture and editing "
                    + "are off for viewers.", 14, MUTED));
            root.addView(readOnly);
        }

        // Segmented tabs.
        LinearLayout segments = new LinearLayout(this);
        segments.setOrientation(LinearLayout.HORIZONTAL);
        segments.setBackground(rounded(
                Color.rgb(0xEC, 0xEE, 0xF1), 12, 0));
        segments.setPadding(dp(4), dp(4), dp(4), dp(4));
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        segLp.setMargins(0, dp(8), 0, dp(4));
        segments.setLayoutParams(segLp);
        String[] tabLabels = {"Photos", "Checklists", "Reports", "Info"};
        for (int i = 0; i < tabLabels.length; i++) {
            final int tab = i;
            TextView segment = new TextView(this);
            segment.setText(tabLabels[i]);
            segment.setTextSize(15);
            segment.setGravity(Gravity.CENTER);
            segment.setMinimumHeight(dp(48));
            segment.setPadding(dp(4), dp(8), dp(4), dp(8));
            boolean selected = tab == projectTab;
            segment.setTextColor(selected ? ACCENT : MUTED);
            if (selected) {
                segment.setTypeface(Typeface.DEFAULT_BOLD);
                segment.setBackground(rounded(CARD, 9, 0));
                segment.setElevation(dp(1));
            }
            segment.setContentDescription(tabLabels[i] + " tab"
                    + (selected ? " (selected)" : ""));
            segment.setOnClickListener(v -> {
                if (projectTab != tab) {
                    projectTab = tab;
                    showProject(id);
                    scrollToTop();
                }
            });
            segment.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            segments.addView(segment);
        }
        root.addView(segments);

        switch (projectTab) {
            case 1:
                addChecklistsTab(id, p);
                break;
            case 2:
                addReportsTab(id, p);
                break;
            case 3:
                addInfoTab(id, p);
                break;
            default:
                addPhotosTab(id, p);
                break;
        }
        if (scrollView != null) {
            scrollView.post(() -> scrollView.scrollTo(0, restoreScroll));
        }
    }

    /** Photos tab: filter/sort, date-grouped grid, pairs, walkthroughs. */
    private void addPhotosTab(String id, JSONObject p) {
        JSONArray captures = p.optJSONArray("captures");
        if (captures == null || captures.length() == 0) {
            LinearLayout empty = card();
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setPadding(dp(24), dp(32), dp(24), dp(32));
            TextView glyph = text("📷", 40, MUTED);
            glyph.setGravity(Gravity.CENTER);
            empty.addView(glyph);
            TextView heading = boldText("No captures yet", 18, TEXT);
            heading.setGravity(Gravity.CENTER);
            empty.addView(heading);
            TextView body = text(CrewStore.canWrite(this)
                    ? "Tap Photo above — or the camera button below — "
                            + "to take the first stamped photo, video "
                            + "or document scan."
                    : "Captures added by the crew will show up here.",
                    14, MUTED);
            body.setGravity(Gravity.CENTER);
            empty.addView(body);
            if (CrewStore.canWrite(this)) {
                empty.addView(primaryButton("📷 Take first photo",
                        v -> capturePhoto(id, false)));
            }
            root.addView(empty);
        } else {
            LinearLayout filterRow = new LinearLayout(this);
            filterRow.setOrientation(LinearLayout.HORIZONTAL);
            JSONObject activeFilter = captureFilterFor(id);
            Button filterButton = secondaryButton(activeFilter == null
                    ? "⧩ Filter / sort…"
                    : "⧩ Filter: " + captureFilterLabelFor(id),
                    v -> captureFilterDialog(id));
            filterButton.setMinHeight(dp(48));
            LinearLayout.LayoutParams filterLp =
                    new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f);
            filterLp.setMargins(0, dp(4), 0, dp(4));
            filterButton.setLayoutParams(filterLp);
            filterRow.addView(filterButton);
            if (activeFilter != null) {
                Button clear = secondaryButton("Clear", v -> {
                    captureFilters.remove(id);
                    captureFilterLabels.remove(id);
                    showProject(id);
                });
                clear.setMinHeight(dp(48));
                LinearLayout.LayoutParams clearLp =
                        new LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT,
                                1f);
                clearLp.setMargins(dp(8), dp(4), 0, dp(4));
                clear.setLayoutParams(clearLp);
                filterRow.addView(clear);
            }
            root.addView(filterRow);
            List<JSONObject> ordered = new ArrayList<>();
            try {
                JSONArray ids = new JSONArray(Native.filterCaptureIdsJson(
                        p.toString(),
                        activeFilter == null ? "{}"
                                : activeFilter.toString()));
                // Index once: findCapture per id is O(captures^2).
                java.util.Map<String, JSONObject> byId =
                        ProjectStore.captureIndex(p);
                for (int i = 0; i < ids.length(); i++) {
                    JSONObject c = byId.get(ids.optString(i));
                    if (c != null) ordered.add(c);
                }
            } catch (Exception e) {
                for (int i = captures.length() - 1; i >= 0; i--) {
                    JSONObject c = captures.optJSONObject(i);
                    if (c != null) ordered.add(c);
                }
            }
            root.addView(text("Showing " + ordered.size() + " of "
                    + captures.length()
                    + (captures.length() == 1 ? " capture" : " captures")
                    + " · tap one to view it · long-press for more "
                    + "options", 13, MUTED));
            if (ordered.isEmpty()) {
                root.addView(Ui.emptyState(this, "🔍",
                        "Nothing matches this filter",
                        "Try different filter choices, or clear the "
                                + "filter to see every capture.",
                        "Clear filter", v -> {
                            captureFilters.remove(id);
                            captureFilterLabels.remove(id);
                            showProject(id);
                        }));
            }
            java.util.Map<String, String> uploadStates =
                    UploadQueue.stateByCapture(this);
            // Verified-done in one queue pass (see UploadQueue);
            // per-cell checks re-parsed the queue per capture.
            java.util.Set<String> verifiedDone =
                    UploadQueue.verifiedDoneFiles(this, id,
                            ProjectStore.projectDir(this, id));
            String stampFormat = AppSettings.stampFormat(this);
            // One page of cells at a time (see photoGridLimit).
            String gridKey = id + "|"
                    + (activeFilter == null ? "" : activeFilter.toString());
            if (!gridKey.equals(photoGridKey)) {
                photoGridKey = gridKey;
                photoGridLimit = GRID_PAGE;
            }
            int gridShown = Math.min(ordered.size(), photoGridLimit);
            List<JSONObject> grid = ordered.subList(0, gridShown);
            // Day labels once per shown capture: dayLabel builds
            // three Calendars and a formatter per call, and the
            // grouping loop used to call it per comparison.
            List<String> dayLabels = new ArrayList<>(grid.size());
            for (JSONObject c : grid) {
                long takenAt = c.optLong("taken_at");
                dayLabels.add(takenAt > 0
                        ? dayLabel(takenAt) : "Date unknown");
            }
            java.util.Map<String, Integer> commentCounts =
                    new java.util.HashMap<>();
            JSONArray projectComments = p.optJSONArray("comments");
            if (projectComments != null) {
                for (int i = 0; i < projectComments.length(); i++) {
                    JSONObject cm = projectComments.optJSONObject(i);
                    if (cm == null) continue;
                    String cid = cm.optString("capture_id");
                    Integer n = commentCounts.get(cid);
                    commentCounts.put(cid, n == null ? 1 : n + 1);
                }
            }
            // 3-column grid under date section headers (consecutive
            // captures from the same day share a header).
            // Favourites-first is not chronological, so date headers
            // would fragment into repeats; use one header instead.
            boolean favouritesFirst = activeFilter != null
                    && "favourites_first".equals(
                            activeFilter.optString("sort"));
            if (favouritesFirst && !grid.isEmpty()) {
                TextView favHeader = boldText("★ Favourites first", 15, TEXT);
                favHeader.setPadding(0, dp(14), 0, dp(4));
                root.addView(favHeader);
                for (int rowStart = 0; rowStart < grid.size();
                        rowStart += 3) {
                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    for (int col = 0; col < 3; col++) {
                        int pos = rowStart + col;
                        if (pos < grid.size()) {
                            row.addView(gridCell(id, grid.get(pos),
                                    uploadStates, commentCounts,
                                    verifiedDone, stampFormat));
                        } else {
                            View filler = new View(this);
                            filler.setLayoutParams(
                                    new LinearLayout.LayoutParams(
                                            0, LinearLayout.LayoutParams
                                                    .WRAP_CONTENT, 1f));
                            row.addView(filler);
                        }
                    }
                    root.addView(row);
                }
            }
            int i = favouritesFirst ? grid.size() : 0;
            while (i < grid.size()) {
                String day = dayLabels.get(i);
                TextView dayHeader = boldText(day, 15, TEXT);
                dayHeader.setPadding(0, dp(14), 0, dp(4));
                root.addView(dayHeader);
                int dayEnd = i;
                while (dayEnd < grid.size()
                        && day.equals(dayLabels.get(dayEnd))) {
                    dayEnd++;
                }
                for (int rowStart = i; rowStart < dayEnd; rowStart += 3) {
                    LinearLayout row = new LinearLayout(this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    for (int col = 0; col < 3; col++) {
                        int pos = rowStart + col;
                        if (pos < dayEnd) {
                            row.addView(gridCell(id, grid.get(pos),
                                    uploadStates, commentCounts,
                                    verifiedDone, stampFormat));
                        } else {
                            View filler = new View(this);
                            filler.setLayoutParams(
                                    new LinearLayout.LayoutParams(
                                            0, LinearLayout.LayoutParams
                                                    .WRAP_CONTENT, 1f));
                            row.addView(filler);
                        }
                    }
                    root.addView(row);
                }
                i = dayEnd;
            }
            if (gridShown < ordered.size()) {
                Button more = secondaryButton(
                        "Show more captures (" + gridShown + " of "
                                + ordered.size() + " shown)", v -> {
                            photoGridLimit += GRID_PAGE;
                            keepScroll = true;
                            showProject(id);
                        });
                more.setMinHeight(dp(48));
                root.addView(more);
            }
        }
        addPairSection(id, p);
        addWalkthroughSection(id, p);
    }

    private String dayLabel(long takenAtSeconds) {
        java.util.Calendar day = java.util.Calendar.getInstance();
        day.setTimeInMillis(takenAtSeconds * 1000);
        java.util.Calendar today = java.util.Calendar.getInstance();
        java.util.Calendar yesterday = java.util.Calendar.getInstance();
        yesterday.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (sameDay(day, today)) return "Today";
        if (sameDay(day, yesterday)) return "Yesterday";
        return new java.text.SimpleDateFormat("EEE d MMM yyyy",
                java.util.Locale.getDefault()).format(day.getTime());
    }

    private boolean sameDay(java.util.Calendar a, java.util.Calendar b) {
        return a.get(java.util.Calendar.YEAR)
                        == b.get(java.util.Calendar.YEAR)
                && a.get(java.util.Calendar.DAY_OF_YEAR)
                        == b.get(java.util.Calendar.DAY_OF_YEAR);
    }

    /** Checklists tab: the project checklist, forms and sign-off. */
    private void addChecklistsTab(String id, JSONObject p) {
        root.addView(sectionTitle("Checklist"));
        LinearLayout checklistCard = card();
        JSONArray checklist = p.optJSONArray("checklist");
        if (checklist == null) checklist = new JSONArray();
        if (checklist.length() == 0) {
            checklistCard.addView(text("No checklist items yet. "
                    + "Add the steps for this job and tick them off "
                    + "as you go.", 14, MUTED));
        }
        for (int i = 0; i < checklist.length(); i++) {
            JSONObject item = checklist.optJSONObject(i);
            if (item == null) continue;
            // Items are addressed by id, never by index: a sync or
            // another edit reordering the list must not tick the
            // wrong item.
            final String itemId = item.optString("id");
            final String itemLabel = item.optString("label");
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            CheckBox box = new CheckBox(this);
            box.setText(itemLabel);
            box.setTextColor(TEXT);
            box.setTextSize(16);
            box.setMinHeight(dp(48));
            box.setChecked(item.optBoolean("done"));
            box.setEnabled(CrewStore.canWrite(this));
            box.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            final boolean[] reverting = {false};
            box.setOnCheckedChangeListener((btn, checked) -> {
                if (reverting[0]) return;
                if (!setChecklistDone(id, itemId, checked)) {
                    reverting[0] = true;
                    box.setChecked(!checked);
                    reverting[0] = false;
                    return;
                }
                keepScroll = true;
                showProject(id);
            });
            row.addView(box);
            if (CrewStore.canWrite(this)) {
                Button edit = secondaryButton("Edit…",
                        v -> checklistItemDialog(id, itemId, itemLabel));
                edit.setMinHeight(dp(48));
                edit.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
                row.addView(edit);
            }
            checklistCard.addView(row);
        }
        root.addView(checklistCard);
        if (CrewStore.canWrite(this)) {
            root.addView(secondaryButton("+ Add checklist item",
                    v -> checklistItemDialog(id, null, "")));
        }

        root.addView(sectionTitle("Forms & sign-off"));
        LinearLayout formsCard = card();
        View formsRow = listRow("☑", "Forms & checklists",
                "Form templates with required photos and fields", v -> {
                    Intent intent = new Intent(this, FormsActivity.class);
                    intent.putExtra(FormsActivity.EXTRA_PROJECT_ID, id);
                    launchForResult(intent, REQ_VIEWER);
                });
        if (CrewStore.canWrite(this)) {
            addRows(formsCard, formsRow,
                    listRow("✍", "Sign-off",
                            "Capture a signature for this project", v -> {
                                Intent intent = new Intent(
                                        this, SignatureActivity.class);
                                intent.putExtra(
                                        SignatureActivity.EXTRA_PROJECT_ID,
                                        id);
                                intent.putExtra(
                                        SignatureActivity.EXTRA_CONTEXT,
                                        p.optString("name"));
                                launchForResult(intent, REQ_VIEWER);
                            }));
        } else {
            addRows(formsCard, formsRow);
        }
        root.addView(formsCard);
    }

    private JSONObject findChecklistItem(JSONObject project, String itemId) {
        JSONArray list = project == null ? null
                : project.optJSONArray("checklist");
        if (list == null || itemId == null) return null;
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item != null && itemId.equals(item.optString("id"))) {
                return item;
            }
        }
        return null;
    }

    private boolean setChecklistDone(String projectId, String itemId,
                                     boolean checked) {
        if (!requireWrite("edit checklists")) return false;
        JSONObject fresh = loadProject(projectId);
        JSONObject item = findChecklistItem(fresh, itemId);
        if (fresh == null || item == null) {
            toast("That checklist item is no longer there.");
            keepScroll = true;
            showProject(projectId);
            return false;
        }
        try {
            item.put("done", checked);
            item.put("done_at", checked
                    ? System.currentTimeMillis() / 1000 : JSONObject.NULL);
            item.put("done_by", checked ? CrewStore.currentName(this) : "");
            ActivityLog.append(this, fresh, "checklist",
                    (checked ? "Ticked off: " : "Unticked: ")
                            + item.optString("label"), "");
        } catch (Exception e) {
            toast("Could not update checklist.");
            return false;
        }
        return saveProject(fresh);
    }

    /** Add (itemId null) or edit/delete one checklist item. */
    private void checklistItemDialog(String projectId, String itemId,
                                     String currentLabel) {
        if (!requireWrite("edit checklists")) return;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        EditText input = styleInput(new EditText(this));
        input.setHint("e.g. Isolate water supply");
        input.setText(currentLabel == null ? "" : currentLabel);
        TextView error = text("", 14, Color.rgb(0xB3, 0x26, 0x1E));
        form.addView(input);
        form.addView(error);
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(itemId == null ? "Checklist item"
                        : "Edit checklist item")
                .setView(form)
                .setPositiveButton(itemId == null ? "Add" : "Save", null)
                .setNegativeButton("Cancel", null);
        if (itemId != null) {
            builder.setNeutralButton("Delete item", (d, w) ->
                    trackDialog(new AlertDialog.Builder(this)
                            .setTitle("Delete this checklist item?")
                            .setMessage("“" + currentLabel
                                    + "” will be removed from the "
                                    + "checklist. Photos and forms "
                                    + "are not affected.")
                            .setPositiveButton("Delete", (dd, ww) -> {
                JSONObject fresh = loadProject(projectId);
                JSONArray list = fresh == null ? null
                        : fresh.optJSONArray("checklist");
                boolean removed = false;
                if (list != null) {
                    for (int i = list.length() - 1; i >= 0; i--) {
                        JSONObject item = list.optJSONObject(i);
                        if (item != null && itemId.equals(
                                item.optString("id"))) {
                            list.remove(i);
                            removed = true;
                        }
                    }
                }
                if (!removed) {
                    toast("That checklist item is already gone.");
                } else if (saveProject(fresh)) {
                    toast("Checklist item deleted.");
                }
                keepScroll = true;
                showProject(projectId);
                            })
                            .setNegativeButton("Keep it", null)
                            .create()).show());
        }
        AlertDialog dialog = builder.create();
        trackDialog(dialog);
        dialog.setOnShowListener(d -> dialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String label = input.getText().toString().trim();
            if (label.isEmpty()) {
                error.setText("Write the checklist item first.");
                input.requestFocus();
                return;
            }
            JSONObject fresh = loadProject(projectId);
            if (fresh == null) {
                error.setText("Project not found.");
                return;
            }
            try {
                if (itemId == null) {
                    JSONArray list = fresh.optJSONArray("checklist");
                    if (list == null) {
                        list = new JSONArray();
                        fresh.put("checklist", list);
                    }
                    JSONObject item = new JSONObject();
                    item.put("id", UUID.randomUUID().toString());
                    item.put("label", label);
                    item.put("done", false);
                    item.put("done_at", JSONObject.NULL);
                    list.put(item);
                } else {
                    JSONObject item = findChecklistItem(fresh, itemId);
                    if (item == null) {
                        error.setText("That item is no longer there.");
                        return;
                    }
                    item.put("label", label);
                }
            } catch (Exception e) {
                error.setText("Could not save item: " + e.getMessage());
                return;
            }
            if (!saveProject(fresh)) {
                error.setText("Could not save. Check storage "
                        + "and try again.");
                return;
            }
            dialog.dismiss();
            keepScroll = true;
            showProject(projectId);
        }));
        dialog.show();
    }

    /** Reports tab: report creation, sharing, invoices, branding. */
    private void addReportsTab(String id, JSONObject p) {
        root.addView(sectionTitle("Reports"));
        if (CrewStore.canWrite(this)) {
            root.addView(primaryButton("📋 Create a report…",
                    v -> reportOptionsDialog(id)));
        } else {
            root.addView(text("👁 Read-only — report creation, "
                    + "sharing and uploading are off for viewers.",
                    14, MUTED));
        }
        LinearLayout reportsCard = card();
        addRows(reportsCard,
                listRow("✨", "Project summary",
                        "Generated on-device: counts, progress, "
                                + "deadline and highlights",
                        v -> summaryDialog(id)),
                listRow("🔗", "Client update & share links",
                        "Upload a client page or report to your server "
                                + "and share the link",
                        v -> {
                            if (requireWrite("share reports")) {
                                shareDialog(id);
                            }
                        }),
                listRow("🧾", "Estimates & invoices",
                        "Quotes and invoices for this project", v -> {
                            Intent intent = new Intent(
                                    this, InvoicesActivity.class);
                            intent.putExtra(
                                    InvoicesActivity.EXTRA_PROJECT_ID, id);
                            launchForResult(intent, REQ_VIEWER);
                        }),
                listRow("🏢", "Company branding",
                        BrandingSettings.load(this).describe(this), v -> {
                            if (CrewStore.isAdmin(this)) {
                                brandingDialog();
                            } else {
                                toast("Only an admin can change company "
                                        + "branding.");
                            }
                        }));
        root.addView(reportsCard);
    }

    /** Info tab: feed, map, sync, uploads, export, status. */
    private void addInfoTab(String id, JSONObject p) {
        root.addView(sectionTitle("Project"));
        LinearLayout projectCard = card();
        addRows(projectCard,
                listRow("💬", "Feed, comments & activity",
                        "Comments, @mentions and the activity log", v -> {
                            Intent intent = new Intent(
                                    this, FeedActivity.class);
                            intent.putExtra(FeedActivity.EXTRA_PROJECT_ID,
                                    id);
                            launchForResult(intent, REQ_VIEWER);
                        }),
                listRow("📍", "Map", "Capture pins for this project",
                        v -> {
                            Intent intent = new Intent(
                                    this, MapActivity.class);
                            intent.putExtra(MapActivity.EXTRA_PROJECT_ID,
                                    id);
                            launchForResult(intent, REQ_VIEWER);
                        }),
                listRow("🕘", "Timeline", "This project by date", v -> {
                            Intent intent = new Intent(
                                    this, TimelineActivity.class);
                            intent.putExtra(
                                    TimelineActivity.EXTRA_PROJECT_ID, id);
                            launchForResult(intent, REQ_VIEWER);
                        }),
                listRow("⧉", "Duplicates & similar photos",
                        "Identical files and near-duplicate scenes "
                                + "(on-device image hashes)",
                        v -> duplicatesDialog(id)),
                listRow("✨", "Project summary",
                        "Generated digest, shareable as text",
                        v -> summaryDialog(id)),
                listRow("📅", "Deadline in my calendar",
                        p.optString("due_date").trim().isEmpty()
                                ? "Set a due date in Edit project first"
                                : "Due " + p.optString("due_date").trim()
                                        + " — add it to your calendar app",
                        v -> {
                            if (p.optString("due_date").trim()
                                    .isEmpty()) {
                                if (CrewStore.isAdmin(this)) {
                                    editProjectDialog(id);
                                } else {
                                    toast("No due date yet — an "
                                            + "admin can set one in "
                                            + "Edit project.");
                                }
                            } else {
                                Integrations.addDeadlineToCalendar(
                                        this, id);
                            }
                        }),
                listRow("🧮", "Share captures CSV",
                        "Spreadsheet export of every capture",
                        v -> {
                            if (requireWrite("export captures")) {
                                Integrations.shareCapturesCsv(this, id);
                            }
                        }),
                listRow("🗂", "Share project JSON",
                        "Structured export for other tools",
                        v -> {
                            if (requireWrite("export project")) {
                                Integrations.shareProjectJson(this, id);
                            }
                        }));
        root.addView(projectCard);

        root.addView(sectionTitle("Server & uploads"));
        LinearLayout serverCard = card();
        serverCard.addView(text(SyncEngine.statusText(this, id),
                13, MUTED));
        serverCard.addView(text(ServerSettings.load(this).describe(),
                13, MUTED));
        int[] counts = UploadQueue.counts(this, id);
        serverCard.addView(text("Uploads: " + counts[2] + " sent · "
                + counts[0] + " waiting · " + counts[1] + " sending · "
                + counts[3] + " failed"
                + (counts[3] > 0 ? " — retry below" : ""), 13, MUTED));
        if (CrewStore.canWrite(this)) {
            View syncRow = listRow("⇅", "Sync with my server now",
                    "Swap changes with your server and teammates",
                    v -> syncNow(id));
            View uploadRow = listRow("⬆", "Upload now",
                    "Send every capture to your server",
                    v -> uploadNow(id));
            if (counts[3] > 0) {
                addRows(serverCard, syncRow, uploadRow,
                        listRow("↻", "Retry failed uploads",
                                counts[3] + " failed upload(s)", v -> {
                                    if (!requireWrite(
                                            "retry uploads")) return;
                                    UploadQueue.retryFailed(this, id);
                                    UploadQueue.process(this, true);
                                    toast("Retrying failed uploads…");
                                }));
            } else {
                addRows(serverCard, syncRow, uploadRow);
            }
        } else {
            serverCard.addView(text("👁 Read-only — sync and "
                    + "uploads are off for viewers.", 13, MUTED));
        }
        root.addView(serverCard);

        root.addView(sectionTitle("Data & status"));
        LinearLayout dataCard = card();
        View exportRow = listRow("💾", "Export, backup & storage",
                "Save a copy of this project, check its files, "
                        + "free up space", v -> {
                    Intent intent = new Intent(this, DataActivity.class);
                    intent.putExtra(DataActivity.EXTRA_PROJECT_ID, id);
                    launchForResult(intent, REQ_VIEWER);
                });
        String status = ProjectStore.statusOf(p);
        if (CrewStore.isAdmin(this)) {
            addRows(dataCard, exportRow,
                    listRow("✎", "Edit project",
                            "Name, client and site address",
                            v -> editProjectDialog(id)),
                    listRow("◐", "Status: "
                                    + ProjectStore.statusLabel(status),
                            "archived".equals(status)
                                    ? "Archived projects are hidden from "
                                            + "the project list"
                                    : "Tap to change, including archive",
                            v -> projectStatusDialog(id, p)),
                    listRow("🗑", "Delete project",
                            "Permanently delete this project and "
                                    + "its files on this phone",
                            v -> deleteProjectDialog(id)),
                    listRow("←", "All projects", "",
                            v -> showProjects()));
        } else if (CrewStore.canWrite(this)) {
            addRows(dataCard, exportRow,
                    listRow("◐", "Status: "
                                    + ProjectStore.statusLabel(status),
                            "archived".equals(status)
                                    ? "Archived projects are hidden from "
                                            + "the project list"
                                    : "Tap to change, including archive",
                            v -> projectStatusDialog(id, p)),
                    listRow("←", "All projects", "",
                            v -> showProjects()));
        } else {
            addRows(dataCard, exportRow,
                    listRow("◐", "Status: "
                            + ProjectStore.statusLabel(status), "", null),
                    listRow("←", "All projects", "",
                            v -> showProjects()));
        }
        root.addView(dataCard);
    }

    /** Change project status, including archive/unarchive (0.6.0). */
    private void projectStatusDialog(String projectId, JSONObject project) {
        if (!requireWrite("change project status")) return;
        String[] values = {"active", "on_hold", "complete", "archived"};
        String[] labels = {"Active", "On hold", "Complete",
                "Archived (hidden from the project list)"};
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("Project status")
                .setItems(labels, (dialog, which) -> {
                    JSONObject fresh = loadProject(projectId);
                    if (fresh == null) return;
                    try {
                        fresh.put("status", values[which]);
                        ActivityLog.append(this, fresh, "project",
                                "Status set to "
                                        + ProjectStore.statusLabel(values[which]),
                                "");
                        if (!saveProject(fresh)) return;
                        toast("Project is now "
                                + ProjectStore.statusLabel(values[which])
                                + ("archived".equals(values[which])
                                        ? ". Find it under the Archived filter."
                                        : "."));
                        if ("archived".equals(values[which])) {
                            showProjects();
                        } else {
                            showProject(projectId);
                        }
                    } catch (Exception e) {
                        toast("Could not change status: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .create()).show();
    }

    /** Capture filter/sort dialog; the Rust core applies it (0.6.0). */
    private void captureFilterDialog(String projectId) {
        JSONObject current = captureFilterFor(projectId);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));

        form.addView(text("Type", 14, MUTED));
        Spinner typeSpinner = new Spinner(this);
        typeSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"All types", "Photos", "Videos", "Documents"}));
        typeSpinner.setMinimumHeight(dp(48));
        String[] kindValues = {"", "photo", "video", "document"};
        for (int i = 0; i < kindValues.length; i++) {
            if (current != null && kindValues[i].equals(
                    current.optString("kind"))) {
                typeSpinner.setSelection(i);
            }
        }
        form.addView(typeSpinner);

        form.addView(text("Date", 14, MUTED));
        Spinner dateSpinner = new Spinner(this);
        dateSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"All dates", "Today", "Last 7 days",
                        "Last 30 days"}));
        dateSpinner.setMinimumHeight(dp(48));
        if (current != null && current.has("date_choice")) {
            // The chosen window, not one re-derived from an ageing
            // from_at (a 7-day filter reopened after a week used
            // to present itself as 30 days).
            dateSpinner.setSelection(Math.max(0, Math.min(3,
                    current.optInt("date_choice"))));
        } else if (current != null && current.has("from_at")) {
            long ageSeconds = System.currentTimeMillis() / 1000
                    - current.optLong("from_at");
            dateSpinner.setSelection(ageSeconds <= 86_400L ? 1
                    : ageSeconds <= 7L * 86_400L ? 2 : 3);
        }
        form.addView(dateSpinner);

        EditText tag = styleInput(new EditText(this));
        tag.setHint("Tag (exact, e.g. before)");
        if (current != null) tag.setText(current.optString("tag"));
        form.addView(tag);
        EditText author = styleInput(new EditText(this));
        author.setHint("Author name contains…");
        if (current != null) author.setText(current.optString("author"));
        form.addView(author);

        CheckBox favourites = new CheckBox(this);
        favourites.setText("Favourites only ★");
        favourites.setTextColor(TEXT);
        favourites.setMinHeight(dp(48));
        favourites.setChecked(current != null
                && current.optBoolean("favourites_only"));
        form.addView(favourites);

        form.addView(text("Sort", 14, MUTED));
        Spinner sortSpinner = new Spinner(this);
        sortSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item,
                new String[]{"Newest first", "Oldest first",
                        "Favourites first"}));
        sortSpinner.setMinimumHeight(dp(48));
        String[] sortValues = {"newest", "oldest", "favourites_first"};
        for (int i = 0; i < sortValues.length; i++) {
            if (current != null && sortValues[i].equals(
                    current.optString("sort"))) {
                sortSpinner.setSelection(i);
            }
        }
        form.addView(sortSpinner);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("Filter / sort captures")
                .setView(scroll)
                .setPositiveButton("Apply", (dialog, which) -> {
                    try {
                        JSONObject filter = new JSONObject();
                        String[] kinds = {"", "photo", "video", "document"};
                        String kind = kinds[typeSpinner.getSelectedItemPosition()];
                        if (!kind.isEmpty()) filter.put("kind", kind);
                        long now = System.currentTimeMillis() / 1000;
                        int dateChoice = dateSpinner.getSelectedItemPosition();
                        if (dateChoice > 0) {
                            filter.put("date_choice", dateChoice);
                        }
                        if (dateChoice == 1) {
                            java.util.Calendar cal =
                                    java.util.Calendar.getInstance();
                            cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
                            cal.set(java.util.Calendar.MINUTE, 0);
                            cal.set(java.util.Calendar.SECOND, 0);
                            filter.put("from_at", cal.getTimeInMillis() / 1000);
                        } else if (dateChoice == 2) {
                            filter.put("from_at", now - 7L * 86_400L);
                        } else if (dateChoice == 3) {
                            filter.put("from_at", now - 30L * 86_400L);
                        }
                        if (!tag.getText().toString().trim().isEmpty()) {
                            filter.put("tag", tag.getText().toString().trim());
                        }
                        if (!author.getText().toString().trim().isEmpty()) {
                            filter.put("author",
                                    author.getText().toString().trim());
                        }
                        if (favourites.isChecked()) {
                            filter.put("favourites_only", true);
                        }
                        String[] sorts = {"newest", "oldest", "favourites_first"};
                        filter.put("sort",
                                sorts[sortSpinner.getSelectedItemPosition()]);
                        captureFilters.put(projectId, filter);
                        StringBuilder label = new StringBuilder();
                        if (!kind.isEmpty()) label.append(kind).append(" ");
                        if (favourites.isChecked()) label.append("★ ");
                        if (filter.has("tag")) {
                            label.append("#").append(filter.optString("tag"))
                                    .append(" ");
                        }
                        if (filter.has("author")) {
                            label.append("by ").append(filter.optString("author"))
                                    .append(" ");
                        }
                        if (dateChoice > 0) {
                            label.append(new String[]{"", "today", "7 days",
                                    "30 days"}[dateChoice]).append(" ");
                        }
                        label.append(new String[]{"newest", "oldest",
                                "★ first"}[sortSpinner.getSelectedItemPosition()]);
                        captureFilterLabels.put(projectId,
                                label.toString().trim());
                        showProject(projectId);
                    } catch (Exception e) {
                        toast("Could not apply filter: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancel", null)
                .create()).show();
    }

    private View gridCell(String projectId, JSONObject capture,
                          java.util.Map<String, String> uploadStates,
                          java.util.Map<String, Integer> commentCounts,
                          java.util.Set<String> verifiedDone,
                          String stampFormat) {
        String captureId = capture.optString("id");
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setPadding(dp(3), dp(3), dp(3), dp(3));
        cell.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ImageView thumb = new ImageView(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackgroundColor(DIVIDER);
        roundedClip(thumb, 8);
        thumb.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(104)));
        cell.addView(thumb);

        boolean hasGps = !capture.isNull("latitude") && !capture.isNull("longitude");
        String stamp = AppSettings.stampWithFormat(stampFormat,
                capture.optLong("taken_at"),
                hasGps ? capture.optDouble("latitude") : 0,
                hasGps ? capture.optDouble("longitude") : 0,
                hasGps);
        String uploadState = uploadStates.get(captureId);
        // "Done" only counts for this exact file version on the
        // currently configured server (verified in one batch pass
        // for the whole grid — see verifiedDoneFiles).
        if (UploadQueue.DONE.equals(uploadState)
                && !capture.optBoolean("original_removed")
                && !verifiedDone.contains(capture.optString("file_name"))) {
            uploadState = UploadQueue.PENDING;
        }
        String uploadLabel = uploadState == null ? ""
                : UploadQueue.DONE.equals(uploadState) ? "\n✓ uploaded"
                : UploadQueue.UPLOADING.equals(uploadState) ? "\n⬆ uploading"
                : UploadQueue.FAILED.equals(uploadState) ? "\n⚠ upload failed"
                : "\n… upload pending";
        boolean isVideo = "video".equals(capture.optString("kind"))
                || capture.optString("file_name").toLowerCase().endsWith(".mp4");
        Integer countBoxed = commentCounts.get(captureId);
        int commentCount = countBoxed == null ? 0 : countBoxed;
        String badges = (capture.optBoolean("favourite") ? " ★" : "")
                + (isVideo ? " 🎥" : "")
                + (commentCount > 0 ? " 💬" + commentCount : "")
                + (capture.optBoolean("original_removed") ? " ☁" : "")
                + ("document".equals(capture.optString("kind")) ? " 📄" : "")
                + (!capture.optString("markup_file").trim().isEmpty() ? " ✏" : "")
                + (!capture.optString("voice_file").trim().isEmpty() ? " 🎙" : "")
                + (capture.optJSONArray("codes") != null
                        && capture.optJSONArray("codes").length() > 0 ? " ▦" : "");
        // Full stamp, never truncated to a date fragment.
        TextView caption = text(stamp + badges + uploadLabel, 11, MUTED);
        caption.setGravity(android.view.Gravity.CENTER);
        caption.setMaxLines(4);
        cell.addView(caption);

        File file = ProjectStore.displayFile(this, projectId, capture);
        ThumbCache.loadInto(thumb, file, 360, isVideo);
        cell.setContentDescription((isVideo ? "Video"
                : "document".equals(capture.optString("kind"))
                        ? "Document" : "Photo") + " capture "
                + capture.optString("file_name") + ", " + stamp
                + (capture.optString("note").isEmpty() ? ""
                        : ", " + capture.optString("note")));
        cell.setMinimumHeight(dp(48));

        cell.setOnClickListener(debounced(v -> {
            Intent intent = new Intent(this, PhotoViewerActivity.class);
            intent.putExtra(PhotoViewerActivity.EXTRA_PROJECT_ID, projectId);
            intent.putExtra(PhotoViewerActivity.EXTRA_CAPTURE_ID, captureId);
            launchForResult(intent, REQ_VIEWER);
        }));
        cell.setOnLongClickListener(v -> {
            CaptureActions.longPressMenu(this, projectId, capture,
                    () -> {
                        keepScroll = true;
                        showProject(projectId);
                    });
            return true;
        });
        return cell;
    }

    // ---------- location ----------

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean accurateEnough(Location loc) {
        return loc != null && (!loc.hasAccuracy()
                || loc.getAccuracy() <= 100f);
    }

    private static boolean freshEnough(Location loc) {
        long age = System.currentTimeMillis() - loc.getTime();
        return age >= -60_000 && age <= GPS_MAX_AGE_MS;
    }

    private Location lastKnownLocation() {
        if (!hasLocationPermission()) return null;
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                Location loc = lm.getLastKnownLocation(provider);
                if (loc != null && (best == null || loc.getTime() > best.getTime())) {
                    best = loc;
                }
            }
            // A stale fix stamps somewhere the user was ages ago;
            // no GPS beats wrong GPS (same 10-minute limit as
            // DocumentActivity).
            if (best != null && !freshEnough(best)) return null;
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Start listening for a live fix. Called when the camera is launched
     * so the fix can arrive while the user frames the shot. No-op when
     * permission is denied or every provider is off — capture then
     * falls back to last-known, then to no GPS.
     */
    private void startLiveFix() {
        pendingLiveLocation = null;
        liveFixActive = false;
        if (!hasLocationPermission()) return;
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) return;
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider, 1000, 0,
                                liveListener, Looper.getMainLooper());
                        liveFixActive = true;
                    }
                } catch (Exception ignored) {
                    // Provider unavailable; the other one may still work.
                }
            }
        } catch (Exception ignored) {
            liveFixActive = false;
        }
    }

    private void stopLiveFix() {
        if (fixTimeout != null) {
            mainHandler.removeCallbacks(fixTimeout);
            fixTimeout = null;
        }
        waitingForFix = false;
        if (gpsDialog != null) {
            gpsDialog.dismiss();
            gpsDialog = null;
        }
        if (liveFixActive) {
            try {
                LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
                if (lm != null) lm.removeUpdates(liveListener);
            } catch (Exception ignored) {
            }
            liveFixActive = false;
        }
    }

    /**
     * Finish a capture with the best location available: the live fix
     * if one arrived, otherwise wait up to {@link #GPS_WAIT_MS} for one
     * (skippable), then fall back to last-known, then no GPS. Never
     * blocks capture for longer than the timeout.
     */
    private void awaitFixThenFinish(String projectId, String photoName,
                                    String note, String tagsCsv, long takenAt,
                                    boolean isVideo) {
        if (pendingLiveLocation != null
                && freshEnough(pendingLiveLocation)
                && accurateEnough(pendingLiveLocation)) {
            Location loc = pendingLiveLocation;
            stopLiveFix();
            finishCapture(projectId, photoName, note, tagsCsv, takenAt, loc, isVideo);
            return;
        }
        if (!liveFixActive) {
            finishCapture(projectId, photoName, note, tagsCsv, takenAt,
                    lastKnownLocation(), isVideo);
            return;
        }
        waitingForFix = true;
        waitProjectId = projectId;
        waitPhotoName = photoName;
        waitNote = note;
        waitTags = tagsCsv;
        waitTakenAt = takenAt;
        waitIsVideo = isVideo;
        gpsDialog = new AlertDialog.Builder(this)
                .setTitle("Getting GPS fix…")
                .setMessage("Waiting up to 8 seconds for a live fix to stamp "
                        + "this photo. Skip to use the last known location instead.")
                .setNegativeButton("Skip GPS",
                        (d, w) -> completeWaitingFix(bestFallbackLocation()))
                .setCancelable(false)
                .show();
        fixTimeout = () -> completeWaitingFix(bestFallbackLocation());
        mainHandler.postDelayed(fixTimeout, GPS_WAIT_MS);
    }

    private Location bestFallbackLocation() {
        Location last = lastKnownLocation();
        Location live = pendingLiveLocation;
        if (live == null || !freshEnough(live)) return last;
        if (last == null) return live;
        return live.getTime() >= last.getTime() ? live : last;
    }

    private void completeWaitingFix(Location loc) {
        if (!waitingForFix) return;
        String projectId = waitProjectId;
        String photoName = waitPhotoName;
        String note = waitNote;
        String tags = waitTags;
        long takenAt = waitTakenAt;
        boolean isVideo = waitIsVideo;
        stopLiveFix();
        finishCapture(projectId, photoName, note, tags, takenAt, loc, isVideo);
    }

    // ---------- capture ----------

    /** Timestamp name that cannot overwrite an existing capture. */
    private String uniqueCaptureName(JSONObject project,
                                     String projectId, String prefix,
                                     String ext) {
        java.util.Set<String> used = new java.util.HashSet<>();
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c != null) used.add(c.optString("file_name"));
            }
        }
        File dir = ProjectStore.projectDir(this, projectId);
        String stem = prefix + System.currentTimeMillis();
        String name = stem + ext;
        for (int n = 1; used.contains(name)
                || new File(dir, name).exists(); n++) {
            name = stem + "_" + n + ext;
        }
        return name;
    }

    private void captureDocument(String projectId) {
        pendingIsDocument = true;
        capturePhoto(projectId, false);
        if (pendingProjectId == null) pendingIsDocument = false;
    }

    private void capturePhoto(String projectId, boolean video) {
        if (android.os.SystemClock.uptimeMillis()
                - lastCaptureLaunchAt < 1500) {
            // Double tap: one camera, one pending file. Do not
            // clear pendingIsDocument — it belongs to the capture
            // already in flight.
            return;
        }
        if (!requireWrite("capture")) {
            pendingIsDocument = false;
            return;
        }
        JSONObject project = loadProject(projectId);
        if (project == null) {
            toast("Project not found.");
            pendingIsDocument = false;
            return;
        }
        if ("archived".equals(ProjectStore.statusOf(project))) {
            toast("“" + project.optString("name")
                    + "” is archived — change its status before "
                    + "capturing into it.");
            pendingIsDocument = false;
            return;
        }
        lastCaptureLaunchAt =
                android.os.SystemClock.uptimeMillis();
        pendingProjectId = projectId;
        pendingIsVideo = video;
        pendingTakenAt = System.currentTimeMillis() / 1000;
        pendingStartedAt = System.currentTimeMillis();
        String prefix = pendingIsDocument ? "DOC_"
                : video ? "VID_" : "IMG_";
        String ext = video && !pendingIsDocument ? ".mp4" : ".jpg";
        pendingPhotoName = uniqueCaptureName(project, projectId,
                prefix, ext);
        persistPendingCapture();
        startLiveFix();
        if (AppSettings.inAppCamera(this)) {
            Intent intent = new Intent(this, CameraActivity.class);
            intent.putExtra(CameraActivity.EXTRA_PROJECT_ID, projectId);
            intent.putExtra(CameraActivity.EXTRA_FILE_NAME, pendingPhotoName);
            intent.putExtra(CameraActivity.EXTRA_VIDEO, video);
            intent.putExtra(CameraActivity.EXTRA_ALLOW_MODE_SWITCH,
                    !pendingIsDocument);
            if (!launchForResult(intent, REQ_INAPP_CAMERA)) {
                toast("SiteCam camera unavailable — using the "
                        + "system camera.");
                launchSystemCamera();
            }
        } else {
            launchSystemCamera();
        }
    }

    /**
     * System-camera capture for the pending file — the settings
     * choice, and the automatic fallback when the in-app camera
     * reports any error, so a shot is never lost to a camera bug.
     */
    private void launchSystemCamera() {
        if (pendingProjectId == null || pendingPhotoName == null) return;
        Uri uri = ProofProvider.uriFor(pendingProjectId, pendingPhotoName);
        Intent intent = new Intent(pendingIsVideo
                ? MediaStore.ACTION_VIDEO_CAPTURE
                : MediaStore.ACTION_IMAGE_CAPTURE);
        intent.putExtra(MediaStore.EXTRA_OUTPUT, uri);
        if (pendingIsVideo) {
            intent.putExtra(MediaStore.EXTRA_DURATION_LIMIT, 180);
            intent.putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1);
        }
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (intent.resolveActivity(getPackageManager()) == null) {
            toast(pendingIsVideo ? "No video camera app found on this device."
                    : "No camera app found on this device.");
            clearPendingCapture();
            stopLiveFix();
            return;
        }
        AppLock.beginExternalActivity();
        if (!launchForResult(intent, REQ_CAMERA)) {
            toast("Could not open the camera app.");
            clearPendingCapture();
            stopLiveFix();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VIEWER) {
            keepScroll = screen == 1;
            if (navSelected == 1 || navSelected == 3) navSelected = 0;
            refreshCurrent();
            return;
        }
        if (requestCode == REQ_DOCUMENT) {
            // Save and cancel both resolve the pending file in
            // DocumentActivity (cancel discards the original);
            // process death mid-document keeps it for recovery.
            clearPendingCapture();
            keepScroll = screen == 1;
            refreshCurrent();
            return;
        }
        if (requestCode == REQ_LOGO) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                boolean ok = BrandingSettings.storeLogo(this, data.getData());
                toast(ok ? "Company logo saved."
                        : "That image could not be used as a logo.");
            }
            // Cancelling the picker returns to the branding dialog
            // (edits were saved before picking), not to a rebuilt
            // screen with the dialog lost.
            if (CrewStore.isAdmin(this)) brandingDialog();
            else refreshCurrent();
            return;
        }
        if (requestCode == REQ_INAPP_CAMERA) {
            // The camera may have switched Photo/Video in place
            // (1.1.1): adopt its final pending file before any
            // fallback or save path uses the old name/kind.
            if (data != null && !pendingIsDocument) {
                String switchedName = data.getStringExtra(
                        CameraActivity.EXTRA_FILE_NAME);
                boolean switchedVideo = data.getBooleanExtra(
                        CameraActivity.EXTRA_VIDEO, pendingIsVideo);
                if (switchedName != null
                        && switchedName.matches("[A-Za-z0-9_.-]+")
                        && !switchedName.contains("..")
                        && switchedName.toLowerCase().endsWith(
                                switchedVideo ? ".mp4" : ".jpg")) {
                    pendingPhotoName = switchedName;
                    pendingIsVideo = switchedVideo;
                    if (pendingProjectId != null) {
                        persistPendingCapture();
                    }
                } else if (switchedName != null
                        && !switchedName.equals(pendingPhotoName)) {
                    // An unusable switched name must not orphan the
                    // real file: adopt the newest capture file the
                    // camera actually wrote.
                    adoptNewestCaptureFile();
                }
            }
            String cameraError = data == null ? null
                    : data.getStringExtra(CameraActivity.EXTRA_CAMERA_ERROR);
            int sessionCount = data == null ? 0
                    : data.getIntExtra(
                            CameraActivity.EXTRA_SESSION_COUNT, 0);
            // 1.8.0 camera: the project pill can switch projects
            // in-camera, and Scan mode returns a document capture
            // from a normal camera session. Adopt both, validated.
            String resultProject = data == null ? null
                    : data.getStringExtra(CameraActivity.EXTRA_PROJECT_ID);
            boolean projectSwitched = false;
            if (resultProject != null
                    && resultProject.matches("[A-Za-z0-9_-]+")
                    && loadProject(resultProject) != null
                    && !resultProject.equals(pendingProjectId)) {
                pendingProjectId = resultProject;
                projectSwitched = true;
                persistPendingCapture();
            }
            boolean resultDocument = data != null && data.getBooleanExtra(
                    CameraActivity.EXTRA_DOCUMENT, false);
            // A document result only counts when the scan file
            // was actually written. Ending a session while in
            // Scan mode (no scan taken) must fall through to
            // the session branch below, not adopt a normal
            // photo into the document screen.
            File pendingFile = pendingProjectId == null
                    || pendingPhotoName == null ? null
                    : ProjectStore.childFile(ProjectStore.projectDir(
                            this, pendingProjectId), pendingPhotoName);
            if (resultDocument && resultCode == RESULT_OK
                    && pendingFile != null && pendingFile.isFile()
                    && pendingFile.length() > 0) {
                // Scan capture: shared path below opens the
                // document screen for this file.
                pendingIsDocument = true;
                pendingIsVideo = false;
                persistPendingCapture();
            }
            if (!pendingIsDocument && sessionCount > 0) {
                // Stay-in-camera session (1.4.0): captures were
                // finalised in the background, no note prompt, no
                // "cancelled" toast. Refresh now and again shortly
                // for any finalisation still in flight.
                String doneProject = pendingProjectId;
                clearPendingCapture();
                stopLiveFix();
                toast("Saved " + sessionCount + " capture"
                        + (sessionCount == 1 ? "" : "s") + ".");
                if (doneProject != null
                        && (doneProject.equals(openProjectId)
                                || projectSwitched)) {
                    showProject(doneProject);
                    mainHandler.postDelayed(() -> {
                        if (!isFinishing() && !isDestroyed()
                                && doneProject.equals(openProjectId)
                                && !dialogShowing()) {
                            keepScroll = true;
                            showProject(doneProject);
                        }
                    }, 2000);
                } else {
                    refreshCurrent();
                }
                return;
            }
            if (resultCode != RESULT_OK && cameraError != null
                    && pendingProjectId != null && pendingPhotoName != null) {
                // In-app camera failed before any capture: same
                // pending file, system camera.
                toast("SiteCam camera unavailable (" + cameraError
                        + ") — using the system camera.");
                launchSystemCamera();
                return;
            }
            // Document success or user cancel: shared path.
        } else if (requestCode != REQ_CAMERA) {
            return;
        }
        if (pendingProjectId == null || pendingPhotoName == null) {
            return;
        }
        String projectId = pendingProjectId;
        String photoName = pendingPhotoName;
        boolean isVideo = pendingIsVideo;
        boolean isDocument = pendingIsDocument;
        if (pendingTakenAt <= 0) {
            pendingTakenAt = System.currentTimeMillis() / 1000;
        }
        File photo = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), photoName);
        if (resultCode == RESULT_OK
                && (!photo.exists() || photo.length() == 0)
                && adoptNewestCaptureFile()) {
            projectId = pendingProjectId;
            photoName = pendingPhotoName;
            isVideo = pendingIsVideo;
            photo = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), photoName);
        }
        if (resultCode != RESULT_OK || !photo.exists() || photo.length() == 0) {
            if (photo.exists()) photo.delete();
            clearPendingCapture();
            stopLiveFix();
            toast("Capture cancelled.");
            return;
        }
        // Pending is NOT cleared here: it stays persisted until
        // the note/tags prompt (or document screen) completes, so
        // process death there recovers the file instead of
        // stranding it.
        persistPendingCapture();
        if (isDocument) {
            stopLiveFix();
            Intent intent = new Intent(this, DocumentActivity.class);
            intent.putExtra(DocumentActivity.EXTRA_PROJECT_ID, projectId);
            intent.putExtra(DocumentActivity.EXTRA_FILE_NAME, photoName);
            intent.putExtra(DocumentActivity.EXTRA_TAKEN_AT, pendingTakenAt);
            if (!launchForResult(intent, REQ_DOCUMENT)) {
                toast("Document screen unavailable — the file is "
                        + "kept and will be offered for recovery.");
            }
            return;
        }
        promptNoteTags(projectId, photoName, pendingTakenAt, isVideo);
    }

    /**
     * Adopt the newest IMG_/VID_ file in the pending project when
     * the expected pending file is missing/invalid. True if one
     * was adopted.
     */
    private boolean adoptNewestCaptureFile() {
        if (pendingProjectId == null) return false;
        File dir = ProjectStore.projectDir(this, pendingProjectId);
        File[] files = dir.listFiles();
        if (files == null) return false;
        // Only a file written for this capture attempt, and not
        // one already saved in the project: adopting an older
        // capture would duplicate it and lose the real shot.
        long threshold = pendingStartedAt > 0
                ? pendingStartedAt - 5000 : 0;
        java.util.Set<String> known = new java.util.HashSet<>();
        JSONObject project = loadProject(pendingProjectId);
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures != null) {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject c = captures.optJSONObject(i);
                if (c == null) continue;
                for (String key : new String[]{"file_name",
                        "stamped_file", "markup_file", "scan_file",
                        "voice_file", "thumbnail_file"}) {
                    known.add(ProjectStore.childFile(dir,
                            c.optString(key)).getName());
                }
            }
        }
        File newest = null;
        for (File file : files) {
            String name = file.getName();
            if (!file.isFile() || file.length() == 0) continue;
            if (known.contains(name)
                    || file.lastModified() < threshold) continue;
            if (!((name.startsWith("IMG_") && name.endsWith(".jpg"))
                    || (name.startsWith("VID_") && name.endsWith(".mp4")))) {
                continue;
            }
            if (newest == null
                    || file.lastModified() > newest.lastModified()) {
                newest = file;
            }
        }
        if (newest == null) return false;
        pendingPhotoName = newest.getName();
        pendingIsVideo = newest.getName().endsWith(".mp4");
        persistPendingCapture();
        return true;
    }

    /**
     * Note + tags prompt after a capture (or a recovered capture,
     * 1.0.0); the live fix keeps running meanwhile, then the
     * metadata sidecar and stamped copy are written.
     */
    private void promptNoteTags(String projectId, String photoName,
                                long takenAt, boolean isVideo) {
        pendingProjectId = projectId;
        pendingPhotoName = photoName;
        pendingIsVideo = isVideo;
        pendingTakenAt = takenAt;
        persistPendingCapture();
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        EditText note = styleInput(new EditText(this));
        note.setHint("Note (e.g. Before: old boiler still in)");
        EditText tags = styleInput(new EditText(this));
        tags.setHint("Tags, comma separated (e.g. before, boiler)");
        form.addView(note);
        form.addView(tags);
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("Capture saved — add detail?")
                .setView(form)
                .setPositiveButton("Save", (d, w) -> awaitFixThenFinish(
                        projectId, photoName, note.getText().toString().trim(),
                        tags.getText().toString(), pendingTakenAt, isVideo))
                .setNegativeButton("Skip", (d, w) -> awaitFixThenFinish(
                        projectId, photoName, "", "", pendingTakenAt, isVideo))
                .setCancelable(false)
                .create()).show();
    }

    private void finishCapture(String projectId, String photoName, String note,
                               String tagsCsv, long takenAt, Location loc,
                               boolean isVideo) {
        // Hashing and stamping a full-size photo belong off the UI
        // thread. CaptureFinaliser is shared with the in-app
        // camera, which finalises in the background and stays open.
        new Thread(() -> {
            CaptureFinaliser.Result result = CaptureFinaliser.finalise(
                    this, projectId, photoName, note, tagsCsv, takenAt,
                    loc, isVideo);
            runOnUiThread(() -> {
                if (result.ok) clearPendingCapture();
                if (isFinishing() || isDestroyed()) return;
                toast(result.message);
                if (result.ok && projectId.equals(openProjectId)) {
                    keepScroll = true;
                    showProject(projectId);
                }
            });
        }).start();
    }

    // ---------- own-server upload ----------

    private void uploadNow(String projectId) {
        if (!requireWrite("upload")) return;
        ServerSettings settings = ServerSettings.load(this);
        if (!settings.isConfigured()) {
            if (CrewStore.isAdmin(this)) {
                toast("Configure your server first.");
                serverSettingsDialog();
            } else {
                toast("No server is configured yet. Only an admin "
                        + "can set one up; captures stay on this "
                        + "phone until then.");
            }
            return;
        }
        if (uploadEnqueueInFlight) return;
        JSONObject project = loadProject(projectId);
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures == null || captures.length() == 0) {
            toast("Nothing to upload yet — take a capture first.");
            return;
        }
        // enqueueCapture load/saves the whole queue per capture;
        // looping it on the UI thread froze large projects.
        uploadEnqueueInFlight = true;
        toast("Queueing captures for upload…");
        new Thread(() -> {
            for (int i = 0; i < captures.length(); i++) {
                JSONObject capture = captures.optJSONObject(i);
                if (capture != null) {
                    UploadQueue.enqueueCapture(this, projectId,
                            capture);
                }
            }
            UploadQueue.retryFailed(this, projectId);
            UploadQueue.process(this, true);
            runOnUiThread(() -> {
                uploadEnqueueInFlight = false;
                if (isFinishing() || isDestroyed()) return;
                toast("Uploading captures to your server… progress "
                        + "shows on each photo.");
                if (projectId.equals(openProjectId)) {
                    keepScroll = true;
                    showProject(projectId);
                }
            });
        }).start();
    }

    private void serverSettingsDialog() {
        if (!requireAdmin("change server settings")) return;
        ServerSettings current = ServerSettings.load(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));

        form.addView(text("Optional. Connect a server you own and "
                + "SiteCam backs captures up there automatically. "
                + "Without one, everything stays safely on this "
                + "phone. Most people pick the first option.",
                14, MUTED));
        Spinner typeSpinner = new Spinner(this);
        String[] labels = {
                "WebDAV — Nextcloud, ownCloud and similar",
                "S3 storage — MinIO, Backblaze, AWS",
                "HTTPS upload address (advanced)"};
        String[] types = {ServerSettings.TYPE_WEBDAV, ServerSettings.TYPE_S3,
                ServerSettings.TYPE_HTTPS};
        typeSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, labels));
        typeSpinner.setMinimumHeight(dp(48));
        for (int i = 0; i < types.length; i++) {
            if (types[i].equals(current.type)) typeSpinner.setSelection(i);
        }
        form.addView(boldText("What kind of server is it?", 14, NAVY));
        form.addView(typeSpinner);
        typeSpinner.setContentDescription("What kind of server is it?");

        EditText endpoint = field(form,
                "Server address (starts with https://)",
                current.endpoint, false);
        endpoint.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI);
        EditText username = field(form, "Username",
                current.username, false);
        TextView usernameLabel = (TextView) username.getTag();
        EditText secret = field(form,
                current.secretUnreadable
                        ? "Password (saved one can't be read — "
                                + "type it again)"
                        : "Password",
                current.secret, true);
        TextView secretLabel = (TextView) secret.getTag();
        EditText bucket = field(form,
                "Bucket — the storage folder name (e.g. sitecam-backups)",
                current.bucket, false);
        TextView bucketLabel = (TextView) bucket.getTag();
        EditText region = field(form,
                "Region (e.g. us-east-1 — leave blank if unsure)",
                current.region, false);
        TextView regionLabel = (TextView) region.getTag();

        // Bucket/region only exist for S3; username is unused for
        // HTTPS PUT. Showing them for every type invites nonsense.
        Runnable updateTypeFields = () -> {
            String type = types[typeSpinner.getSelectedItemPosition()];
            boolean s3 = ServerSettings.TYPE_S3.equals(type);
            boolean https = ServerSettings.TYPE_HTTPS.equals(type);
            bucketLabel.setVisibility(s3 ? View.VISIBLE : View.GONE);
            bucket.setVisibility(s3 ? View.VISIBLE : View.GONE);
            regionLabel.setVisibility(s3 ? View.VISIBLE : View.GONE);
            region.setVisibility(s3 ? View.VISIBLE : View.GONE);
            usernameLabel.setVisibility(https ? View.GONE : View.VISIBLE);
            username.setVisibility(https ? View.GONE : View.VISIBLE);
            usernameLabel.setText(s3 ? "Access key" : "Username");
            username.setContentDescription(
                    s3 ? "Access key" : "Username");
            secretLabel.setText(https ? "Access code"
                    : s3 ? "Secret key" : "Password");
            secret.setContentDescription(secretLabel.getText());
        };
        typeSpinner.setOnItemSelectedListener(
                new android.widget.AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(
                            android.widget.AdapterView<?> parent,
                            View view, int position, long id) {
                        updateTypeFields.run();
                    }

                    @Override
                    public void onNothingSelected(
                            android.widget.AdapterView<?> parent) {}
                });
        updateTypeFields.run();

        CheckBox autoUpload = new CheckBox(this);
        autoUpload.setText("Upload each capture automatically");
        autoUpload.setTextColor(TEXT);
        autoUpload.setMinHeight(dp(48));
        autoUpload.setChecked(current.autoUpload);
        form.addView(autoUpload);
        CheckBox wifiOnly = new CheckBox(this);
        wifiOnly.setText("Only upload on Wi-Fi (saves mobile data)");
        wifiOnly.setTextColor(TEXT);
        wifiOnly.setMinHeight(dp(48));
        wifiOnly.setChecked(current.wifiOnly);
        form.addView(wifiOnly);
        CheckBox autoSync = new CheckBox(this);
        autoSync.setText("Check for teammates' changes when I open "
                + "a project");
        autoSync.setTextColor(TEXT);
        autoSync.setMinHeight(dp(48));
        autoSync.setChecked(current.autoSync);
        form.addView(autoSync);
        CheckBox shareGps = new CheckBox(this);
        shareGps.setText("Show exact GPS coordinates on client "
                + "share pages");
        shareGps.setTextColor(TEXT);
        shareGps.setMinHeight(dp(48));
        shareGps.setChecked(current.shareGps());
        form.addView(shareGps);
        form.addView(text("Off hides coordinates from client page "
                + "captions. Stamped photos may still show them "
                + "burned into the image.", 13, MUTED));
        form.addView(text("Syncing swaps project changes and "
                + "capture files through your server folder, so "
                + "teammates see each other's work. If both sides "
                + "changed, the newer copy wins and the older one "
                + "is kept as a backup — never silently lost.",
                13, MUTED));

        TextView status = text("Your password is stored encrypted "
                + "on this phone and sent only to your server."
                + (current.secretUnreadable
                        ? " The saved password can't be read any "
                                + "more; type it again to replace it."
                        : ""), 13, MUTED);
        form.addView(status);
        TextView error = text("", 14, Color.rgb(0xB3, 0x26, 0x1E));
        form.addView(error);
        Button testButton = button("Test connection", null);
        testButton.setOnClickListener(v -> {
            ServerSettings probe = collectSettings(types, typeSpinner, endpoint,
                    username, secret, bucket, region, autoUpload, wifiOnly,
                    autoSync, shareGps);
            // Same inheritance as Save, or Test rejected the
            // unreadable-saved-password case Save accepts.
            probe.inheritStoredSecret(current);
            String problem = validateServerSettings(probe);
            if (problem != null) {
                error.setText(problem);
                return;
            }
            error.setText("");
            testButton.setEnabled(false);
            testButton.setText("Testing…");
            status.setText("Testing the connection — this can take "
                    + "a few seconds…");
            new Thread(() -> {
                String result = Uploader.testConnection(probe);
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        status.setText(result);
                        testButton.setEnabled(true);
                        testButton.setText("Test connection");
                    }
                });
            }).start();
        });
        form.addView(testButton);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Your server (optional)")
                .setView(scroll)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null)
                .create();
        trackDialog(dialog);
        dialog.setOnShowListener(d -> dialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            ServerSettings settings = collectSettings(types, typeSpinner,
                    endpoint, username, secret, bucket, region,
                    autoUpload, wifiOnly, autoSync, shareGps);
            settings.inheritStoredSecret(current);
            String problem = validateServerSettings(settings);
            if (problem != null) {
                error.setText(problem);
                return;
            }
            if (settings.usesPlainHttp()) {
                // Confirm in place; the form stays filled either way.
                trackDialog(new AlertDialog.Builder(this)
                        .setTitle("Plain http:// server?")
                        .setMessage("http:// sends your credentials "
                                + "and captures unencrypted. That is "
                                + "only sensible for a server on your "
                                + "own LAN. Prefer https:// anywhere "
                                + "else.")
                        .setPositiveButton("Save anyway", (dd, ww) ->
                                saveServerSettings(settings, dialog,
                                        error))
                        .setNegativeButton("Keep editing", null)
                        .create()).show();
                return;
            }
            saveServerSettings(settings, dialog, error);
        }));
        dialog.show();
    }

    private String validateServerSettings(ServerSettings settings) {
        if (settings.endpoint.isEmpty()) {
            return "Enter your server address first — it starts with "
                    + "https:// (for example "
                    + "https://cloud.example.com).";
        }
        if (!settings.endpoint.startsWith("https://")
                && !settings.endpoint.startsWith("http://")) {
            return "The server address must start with https:// "
                    + "(or http:// only for a server on your own "
                    + "home/office network).";
        }
        String host = settings.endpoint.substring(
                settings.endpoint.indexOf("://") + 3);
        if (host.isEmpty() || host.startsWith("/")) {
            return "That address looks incomplete — it should look "
                    + "like https://cloud.example.com";
        }
        if (settings.secret.isEmpty() && !settings.secretUnreadable) {
            return ServerSettings.TYPE_HTTPS.equals(settings.type)
                    ? "Enter the access code for this server."
                    : ServerSettings.TYPE_S3.equals(settings.type)
                            ? "Enter the secret key."
                            : "Enter the password for this server.";
        }
        if (ServerSettings.TYPE_WEBDAV.equals(settings.type)) {
            if (settings.username.isEmpty()) {
                return "Enter the username for this server.";
            }
            if (settings.username.contains(":")) {
                return "WebDAV usernames cannot contain a colon.";
            }
        }
        if (ServerSettings.TYPE_S3.equals(settings.type)) {
            if (settings.username.isEmpty()) {
                return "Enter the access key.";
            }
            if (settings.bucket.isEmpty()) {
                return "Enter the bucket (storage folder) name.";
            }
            if (!settings.bucket.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
                return "Bucket names use letters, numbers, dots, "
                        + "dashes and underscores.";
            }
        }
        return null;
    }

    private void saveServerSettings(ServerSettings settings,
                                    AlertDialog dialog, TextView error) {
        if (!settings.save(this)) {
            error.setText("Could not save server settings — the "
                    + "secret could not be encrypted or storage "
                    + "failed. Nothing was changed; try again.");
            return;
        }
        dialog.dismiss();
        toast(settings.usesPlainHttp()
                ? "Saved. Warning: http:// sends credentials "
                        + "unencrypted — prefer https://."
                : "Server settings saved.");
        if (settings.autoUpload) UploadQueue.process(this, false);
        refreshCurrent();
    }

    private EditText field(LinearLayout form, String hint, String value,
                           boolean password) {
        // Visible label above the box: a hint alone vanishes once
        // typing starts, leaving a mystery field. The label view
        // rides in the input's tag so callers can show/hide both.
        TextView label = boldText(hint, 14, NAVY);
        label.setPadding(0, dp(8), 0, 0);
        label.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        form.addView(label);
        EditText input = styleInput(new EditText(this));
        input.setHint(hint);
        input.setContentDescription(hint);
        input.setTag(label);
        input.setText(value);
        input.setSingleLine(true);
        if (password) {
            input.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        form.addView(input);
        return input;
    }

    private ServerSettings collectSettings(String[] types, Spinner typeSpinner,
            EditText endpoint, EditText username, EditText secret,
            EditText bucket, EditText region,
            CheckBox autoUpload, CheckBox wifiOnly, CheckBox autoSync,
            CheckBox shareGps) {
        ServerSettings settings = new ServerSettings();
        settings.type = types[typeSpinner.getSelectedItemPosition()];
        settings.endpoint = ServerSettings.normaliseEndpoint(
                endpoint.getText().toString());
        settings.username = username.getText().toString().trim();
        settings.secret = secret.getText().toString();
        settings.bucket = bucket.getText().toString().trim();
        settings.region = region.getText().toString().trim();
        settings.autoUpload = autoUpload.isChecked();
        settings.wifiOnly = wifiOnly.isChecked();
        settings.autoSync = autoSync.isChecked();
        settings.shareIncludeGps = shareGps.isChecked();
        return settings;
    }


    // ---------- before/after pairs (0.3.0) ----------

    private String captureLabel(JSONObject capture) {
        if (capture == null) return "(missing capture)";
        boolean hasGps = !capture.isNull("latitude")
                && !capture.isNull("longitude");
        return AppSettings.stamp(this, capture.optLong("taken_at"),
                hasGps ? capture.optDouble("latitude") : 0,
                hasGps ? capture.optDouble("longitude") : 0, hasGps)
                + (capture.optString("note").isEmpty() ? ""
                        : " · " + capture.optString("note"));
    }

    private void addPairSection(String projectId, JSONObject project) {
        JSONArray pairs = project.optJSONArray("pairs");
        JSONArray captures = project.optJSONArray("captures");
        JSONObject taggedBefore = latestTagged(captures, "before");
        JSONObject taggedAfter = latestTagged(captures, "after");
        boolean suggestion = taggedBefore != null && taggedAfter != null
                && !taggedBefore.optString("id")
                        .equals(taggedAfter.optString("id"))
                && !alreadyPaired(pairs, taggedBefore.optString("id"),
                        taggedAfter.optString("id"));
        boolean canPairManually = CrewStore.canWrite(this)
                && captures != null && captures.length() >= 2;
        if ((pairs == null || pairs.length() == 0) && !suggestion
                && !canPairManually) return;
        root.addView(sectionTitle("Before / after"));
        if (pairs != null) {
            java.util.Map<String, JSONObject> byId =
                    ProjectStore.captureIndex(project);
            for (int i = 0; i < pairs.length(); i++) {
                JSONObject pair = pairs.optJSONObject(i);
                if (pair == null) continue;
                JSONObject before = byId.get(pair.optString("before_id"));
                JSONObject after = byId.get(pair.optString("after_id"));
                if (before == null || after == null) continue;
                String beforeId = pair.optString("before_id");
                String afterId = pair.optString("after_id");
                root.addView(button("⇋ Compare\nBefore: " + captureLabel(before)
                        + "\nAfter: " + captureLabel(after), v -> {
                    Intent intent = new Intent(this, CompareActivity.class);
                    intent.putExtra(CompareActivity.EXTRA_PROJECT_ID, projectId);
                    intent.putExtra(CompareActivity.EXTRA_BEFORE_ID, beforeId);
                    intent.putExtra(CompareActivity.EXTRA_AFTER_ID, afterId);
                    launch(intent);
                }));
            }
        }
        if (canPairManually) {
            root.addView(button("⇋ Pair two captures manually…",
                    v -> manualPairDialog(projectId)));
        }
        if (suggestion && CrewStore.canWrite(this)) {
            root.addView(button("Pair latest “before” / “after” tagged photos",
                    v -> {
                        JSONObject fresh = loadProject(projectId);
                        if (fresh == null) return;
                        try {
                            JSONArray freshPairs = fresh.optJSONArray("pairs");
                            if (freshPairs == null) {
                                freshPairs = new JSONArray();
                                fresh.put("pairs", freshPairs);
                            }
                            String beforeId = taggedBefore.optString("id");
                            String afterId = taggedAfter.optString("id");
                            // Never silently delete the user's other
                            // pairs (manual pairing allows a capture
                            // in several pairs; this used to not).
                            if (alreadyPaired(freshPairs, beforeId,
                                    afterId)) {
                                toast("Those captures are already "
                                        + "paired.");
                                return;
                            }
                            JSONObject pair = new JSONObject();
                            pair.put("id", UUID.randomUUID().toString());
                            pair.put("label", "");
                            pair.put("before_id", beforeId);
                            pair.put("after_id", afterId);
                            pair.put("created_at",
                                    System.currentTimeMillis() / 1000);
                            freshPairs.put(pair);
                            if (!saveProject(fresh)) return;
                            toast("Before/after pair saved from tags.");
                            showProject(projectId);
                        } catch (Exception e) {
                            toast("Could not save pair.");
                        }
                    }));
        }
    }

    /** Manual before/after pairing: pick before, then after. */
    private void manualPairDialog(String projectId) {
        if (!requireWrite("pair captures")) return;
        JSONObject project = loadProject(projectId);
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures == null || captures.length() < 2) {
            toast("Take at least two captures first.");
            return;
        }
        List<JSONObject> list = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (int i = captures.length() - 1; i >= 0; i--) {
            JSONObject c = captures.optJSONObject(i);
            if (c == null) continue;
            list.add(c);
            labels.add(captureLabel(c) + "\n" + c.optString("file_name"));
        }
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("Before capture")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    JSONObject before = list.get(which);
                    List<JSONObject> afterList = new ArrayList<>();
                    List<String> afterLabels = new ArrayList<>();
                    for (JSONObject c : list) {
                        if (c.optString("id").equals(
                                before.optString("id"))) continue;
                        afterList.add(c);
                        afterLabels.add(captureLabel(c) + "\n"
                                + c.optString("file_name"));
                    }
                    trackDialog(new AlertDialog.Builder(this)
                            .setTitle("After capture")
                            .setItems(afterLabels.toArray(new String[0]),
                                    (dd, w2) -> savePair(projectId,
                                            before.optString("id"),
                                            afterList.get(w2)
                                                    .optString("id")))
                            .setNegativeButton("Cancel", null)
                            .create()).show();
                })
                .setNegativeButton("Cancel", null)
                .create()).show();
    }

    private void savePair(String projectId, String beforeId,
                          String afterId) {
        if (!requireWrite("pair captures")) return;
        if (beforeId == null || afterId == null
                || beforeId.equals(afterId)) {
            toast("Pick two different captures.");
            return;
        }
        JSONObject fresh = loadProject(projectId);
        if (fresh == null) return;
        try {
            JSONArray pairs = fresh.optJSONArray("pairs");
            if (pairs == null) {
                pairs = new JSONArray();
                fresh.put("pairs", pairs);
            }
            if (alreadyPaired(pairs, beforeId, afterId)) {
                toast("Those captures are already paired.");
                return;
            }
            JSONObject pair = new JSONObject();
            pair.put("id", UUID.randomUUID().toString());
            pair.put("label", "");
            pair.put("before_id", beforeId);
            pair.put("after_id", afterId);
            pair.put("created_at", System.currentTimeMillis() / 1000);
            pairs.put(pair);
            if (!saveProject(fresh)) return;
            toast("Before/after pair saved.");
            showProject(projectId);
        } catch (Exception e) {
            toast("Could not save pair.");
        }
    }

    private JSONObject latestTagged(JSONArray captures, String tag) {
        if (captures == null) return null;
        JSONObject best = null;
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c == null) continue;
            JSONArray tags = c.optJSONArray("tags");
            if (tags == null) continue;
            for (int j = 0; j < tags.length(); j++) {
                if (tag.equalsIgnoreCase(tags.optString(j).trim())
                        && (best == null
                                || c.optLong("taken_at") >= best.optLong("taken_at"))) {
                    best = c;
                }
            }
        }
        return best;
    }

    private boolean alreadyPaired(JSONArray pairs, String a, String b) {
        if (pairs == null) return false;
        for (int i = 0; i < pairs.length(); i++) {
            JSONObject pair = pairs.optJSONObject(i);
            if (pair != null && a.equals(pair.optString("before_id"))
                    && b.equals(pair.optString("after_id"))) {
                return true;
            }
        }
        return false;
    }

    // ---------- walkthrough sequences (0.3.0) ----------

    private void addWalkthroughSection(String projectId, JSONObject project) {
        JSONArray sequences = project.optJSONArray("sequences");
        JSONArray captures = project.optJSONArray("captures");
        boolean hasSequences = sequences != null
                && sequences.length() > 0;
        boolean canCreate = CrewStore.canWrite(this)
                && captures != null && captures.length() > 0;
        // No empty heading + dead "+ New walkthrough" toast on a
        // project with no captures (or for viewers with none).
        if (!hasSequences && !canCreate) return;
        root.addView(sectionTitle("Walkthroughs"));
        if (sequences != null) {
            for (int i = 0; i < sequences.length(); i++) {
                JSONObject sequence = sequences.optJSONObject(i);
                if (sequence == null) continue;
                String sequenceId = sequence.optString("id");
                int count = sequence.optJSONArray("capture_ids") == null ? 0
                        : sequence.optJSONArray("capture_ids").length();
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                Button play = button("▶ " + sequence.optString("name")
                        + " (" + count + ")", v -> {
                    Intent intent = new Intent(this, WalkthroughActivity.class);
                    intent.putExtra(WalkthroughActivity.EXTRA_PROJECT_ID,
                            projectId);
                    intent.putExtra(WalkthroughActivity.EXTRA_SEQUENCE_ID,
                            sequenceId);
                    launch(intent);
                });
                play.setLayoutParams(new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f));
                row.addView(play);
                if (CrewStore.canWrite(this)) {
                    Button order = button("Order…",
                            v -> sequenceOrderDialog(projectId, sequenceId));
                    order.setLayoutParams(new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                    row.addView(order);
                }
                root.addView(row);
            }
        }
        if (canCreate) {
            root.addView(button("+ New walkthrough",
                    v -> newWalkthroughDialog(projectId)));
        }
    }

    private void newWalkthroughDialog(String projectId) {
        if (!requireWrite("create walkthroughs")) return;
        JSONObject project = loadProject(projectId);
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures == null || captures.length() == 0) {
            toast("Take some captures first.");
            return;
        }
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        EditText name = styleInput(new EditText(this));
        name.setHint("Walkthrough name (e.g. Arrival to handover)");
        TextView error = text("", 14, Color.rgb(0xB3, 0x26, 0x1E));
        form.addView(name);
        form.addView(error);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("New walkthrough")
                .setView(form)
                .setPositiveButton("Pick captures", null)
                .setNegativeButton("Cancel", null)
                .create();
        trackDialog(dialog);
        dialog.setOnShowListener(d -> dialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String sequenceName = name.getText().toString().trim();
            if (sequenceName.isEmpty()) {
                error.setText("Give the walkthrough a name first.");
                name.requestFocus();
                return;
            }
            dialog.dismiss();
            pickWalkthroughCaptures(projectId, sequenceName);
        }));
        dialog.show();
    }

    private void pickWalkthroughCaptures(String projectId, String sequenceName) {
        if (!requireWrite("create walkthroughs")) return;
        JSONObject project = loadProject(projectId);
        JSONArray captures = project == null ? null
                : project.optJSONArray("captures");
        if (captures == null) return;
        // Chronological order is the natural walkthrough order.
        List<JSONObject> chronological = new ArrayList<>();
        for (int i = 0; i < captures.length(); i++) {
            JSONObject c = captures.optJSONObject(i);
            if (c != null) chronological.add(c);
        }
        chronological.sort((a, b) -> Long.compare(a.optLong("taken_at"),
                b.optLong("taken_at")));
        String[] labels = new String[chronological.size()];
        boolean[] checked = new boolean[chronological.size()];
        for (int i = 0; i < chronological.size(); i++) {
            labels[i] = captureLabel(chronological.get(i)) + "\n"
                    + chronological.get(i).optString("file_name");
            checked[i] = true;
        }
        AlertDialog pickDialog = new AlertDialog.Builder(this)
                .setTitle("Captures in “" + sequenceName + "”")
                .setMultiChoiceItems(labels, checked,
                        (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("Create", null)
                .setNegativeButton("Cancel", null)
                .create();
        trackDialog(pickDialog);
        pickDialog.setOnShowListener(d -> pickDialog.getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                    JSONObject fresh = loadProject(projectId);
                    if (fresh == null) return;
                    try {
                        JSONArray ids = new JSONArray();
                        for (int i = 0; i < chronological.size(); i++) {
                            if (checked[i]) {
                                ids.put(chronological.get(i).optString("id"));
                            }
                        }
                        if (ids.length() == 0) {
                            toast("Pick at least one capture.");
                            return;
                        }
                        JSONArray sequences = fresh.optJSONArray("sequences");
                        if (sequences == null) {
                            sequences = new JSONArray();
                            fresh.put("sequences", sequences);
                        }
                        JSONObject sequence = new JSONObject();
                        sequence.put("id", UUID.randomUUID().toString());
                        sequence.put("name", sequenceName);
                        sequence.put("capture_ids", ids);
                        sequence.put("created_at",
                                System.currentTimeMillis() / 1000);
                        sequences.put(sequence);
                        if (!saveProject(fresh)) return;
                        pickDialog.dismiss();
                        toast("Walkthrough created.");
                        showProject(projectId);
                    } catch (Exception e) {
                        toast("Could not create walkthrough.");
                    }
                }));
        pickDialog.show();
    }

    private void sequenceOrderDialog(String projectId, String sequenceId) {
        if (!requireWrite("reorder or delete walkthroughs")) return;
        JSONObject project = loadProject(projectId);
        JSONObject sequence = findSequence(project, sequenceId);
        if (sequence == null) return;
        JSONArray ids = sequence.optJSONArray("capture_ids");
        if (ids == null || ids.length() == 0) {
            toast("This walkthrough is empty.");
            return;
        }
        String[] labels = new String[ids.length()];
        for (int i = 0; i < ids.length(); i++) {
            JSONObject capture = ProjectStore.findCapture(project,
                    ids.optString(i));
            labels[i] = (i + 1) + ". " + captureLabel(capture);
        }
        trackDialog(new AlertDialog.Builder(this)
                .setTitle("Order: " + sequence.optString("name")
                        + "\nTap an item to move it up")
                .setItems(labels, (d, which) -> {
                    if (which == 0) {
                        sequenceOrderDialog(projectId, sequenceId);
                        return;
                    }
                    JSONObject fresh = loadProject(projectId);
                    JSONObject freshSequence = findSequence(fresh, sequenceId);
                    if (fresh == null || freshSequence == null) return;
                    try {
                        JSONArray freshIds =
                                freshSequence.optJSONArray("capture_ids");
                        String moved = freshIds.optString(which);
                        freshIds.put(which, freshIds.optString(which - 1));
                        freshIds.put(which - 1, moved);
                        if (!saveProject(fresh)) return;
                    } catch (Exception e) {
                        toast("Could not reorder.");
                    }
                    sequenceOrderDialog(projectId, sequenceId);
                })
                .setPositiveButton("Done", (d, w) -> {
                    keepScroll = true;
                    showProject(projectId);
                })
                .setNegativeButton("Delete walkthrough", (d, w) ->
                        trackDialog(new AlertDialog.Builder(this)
                                .setTitle("Delete this walkthrough?")
                                .setMessage("The walkthrough is "
                                        + "removed; its captures are "
                                        + "kept.")
                                .setPositiveButton("Delete",
                                        (dd, ww) -> {
                    JSONObject fresh = loadProject(projectId);
                    if (fresh == null) return;
                    JSONArray sequences = fresh.optJSONArray("sequences");
                    if (sequences != null) {
                        for (int i = sequences.length() - 1; i >= 0; i--) {
                            JSONObject seq = sequences.optJSONObject(i);
                            if (seq != null && sequenceId.equals(
                                    seq.optString("id"))) {
                                sequences.remove(i);
                            }
                        }
                    }
                    if (!saveProject(fresh)) return;
                    toast("Walkthrough deleted (captures kept).");
                    keepScroll = true;
                    showProject(projectId);
                                        })
                                .setNegativeButton("Keep it", null)
                                .create()).show())
                .create()).show();
    }

    private JSONObject findSequence(JSONObject project, String sequenceId) {
        JSONArray sequences = project == null ? null
                : project.optJSONArray("sequences");
        if (sequences == null) return null;
        for (int i = 0; i < sequences.length(); i++) {
            JSONObject sequence = sequences.optJSONObject(i);
            if (sequence != null
                    && sequenceId.equals(sequence.optString("id"))) {
                return sequence;
            }
        }
        return null;
    }

    // ---------- company branding (0.4.0) ----------

    private void brandingDialog() {
        if (!requireAdmin("change company branding")) return;
        BrandingSettings current = BrandingSettings.load(this);
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        EditText company = field(form, "Company name", current.companyName, false);
        String[] colourLabels = {"SiteCam orange #E08A3C", "Blue #0055AA",
                "Green #1E7A34", "Charcoal #222222", "Red #B3261E",
                "Purple #5E35B1", "Custom (hex below)"};
        String[] colourValues = {"#E08A3C", "#0055AA", "#1E7A34", "#222222",
                "#B3261E", "#5E35B1", ""};
        Spinner colourSpinner = new Spinner(this);
        colourSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, colourLabels));
        int selected = colourValues.length - 1;
        for (int i = 0; i < colourValues.length - 1; i++) {
            if (colourValues[i].equalsIgnoreCase(current.headerColour)) {
                selected = i;
            }
        }
        colourSpinner.setSelection(selected);
        form.addView(text("Report header colour", 14, MUTED));
        form.addView(colourSpinner);
        EditText customColour = field(form, "Custom colour #RRGGBB",
                current.headerColour, false);
        TextView customColourLabel = (TextView) customColour.getTag();
        Runnable updateColourFields = () -> {
            boolean custom = colourValues[colourSpinner
                    .getSelectedItemPosition()].isEmpty();
            customColourLabel.setVisibility(
                    custom ? View.VISIBLE : View.GONE);
            customColour.setVisibility(
                    custom ? View.VISIBLE : View.GONE);
        };
        colourSpinner.setOnItemSelectedListener(
                new android.widget.AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(
                            android.widget.AdapterView<?> parent,
                            View view, int position, long id) {
                        updateColourFields.run();
                    }

                    @Override
                    public void onNothingSelected(
                            android.widget.AdapterView<?> parent) {}
                });
        updateColourFields.run();
        form.addView(text(BrandingSettings.hasLogo(this)
                ? "Logo: set (pick again to replace)"
                : "Logo: none picked yet", 13, MUTED));
        TextView error = text("", 14, Color.rgb(0xB3, 0x26, 0x1E));
        form.addView(error);
        final AlertDialog[] dialogRef = new AlertDialog[1];
        form.addView(button("Pick logo image…", v -> {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("image/*");
            if (pick.resolveActivity(getPackageManager()) == null) {
                toast("No file picker found on this device.");
                return;
            }
            // Save name/colour first so picking a logo loses
            // nothing; an invalid colour keeps this dialog open.
            if (!saveBranding(company, colourSpinner, colourValues,
                    customColour, error)) {
                return;
            }
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            AppLock.beginExternalActivity();
            if (!launchForResult(pick, REQ_LOGO)) {
                brandingDialog();
            }
        }));
        if (BrandingSettings.hasLogo(this)) {
            form.addView(button("Remove logo", v -> {
                if (!saveBranding(company, colourSpinner, colourValues,
                        customColour, error)) {
                    return;
                }
                BrandingSettings.removeLogo(this);
                toast("Logo removed.");
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                brandingDialog();
            }));
        }
        form.addView(text("Branding is stored on this phone and applied "
                + "to PDF/HTML reports and invoices.", 13, MUTED));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        dialogRef[0] = new AlertDialog.Builder(this)
                .setTitle("Company branding")
                .setView(scroll)
                .setPositiveButton("Save", null)
                .setNegativeButton("Cancel", null)
                .create();
        trackDialog(dialogRef[0]);
        dialogRef[0].setOnShowListener(d -> dialogRef[0].getButton(
                AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (!saveBranding(company, colourSpinner, colourValues,
                    customColour, error)) {
                return;
            }
            dialogRef[0].dismiss();
            toast("Branding saved.");
            refreshCurrent();
        }));
        dialogRef[0].show();
    }

    private boolean saveBranding(EditText company, Spinner colourSpinner,
                                 String[] colourValues, EditText customColour,
                                 TextView error) {
        if (!requireAdmin("change company branding")) return false;
        BrandingSettings branding = BrandingSettings.load(this);
        branding.companyName = company.getText().toString().trim();
        String chosen = colourValues[colourSpinner.getSelectedItemPosition()];
        if (chosen.isEmpty()) {
            String valid = BrandingSettings.validColour(
                    customColour.getText().toString());
            if (valid == null) {
                error.setText("Custom colour must look like #RRGGBB "
                        + "(for example #E08A3C). Nothing was saved.");
                customColour.requestFocus();
                return false;
            }
            branding.headerColour = valid;
        } else {
            branding.headerColour = chosen;
        }
        if (!branding.save(this)) {
            error.setText("Could not save branding. Check storage "
                    + "and try again.");
            return false;
        }
        error.setText("");
        return true;
    }

    // ---------- reports (0.4.0) ----------

    private void reportOptionsDialog(String projectId) {
        if (!requireWrite("create, share or upload reports")) return;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        org.json.JSONArray presets = PdfReports.reportPresets();
        String[] templateLabels = new String[presets.length()];
        String[] templateValues = new String[presets.length()];
        for (int i = 0; i < presets.length(); i++) {
            JSONObject preset = presets.optJSONObject(i);
            templateLabels[i] = preset == null ? "Standard"
                    : preset.optString("name", "Standard");
            templateValues[i] = preset == null ? "standard-record"
                    : preset.optString("id", "standard-record");
        }
        Spinner templateSpinner = new Spinner(this);
        templateSpinner.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, templateLabels));
        form.addView(text("Pick a style, choose what goes in, then "
                + "share it. PDF is best for clients — the photos "
                + "are inside the file.", 14, MUTED));
        form.addView(boldText("Report style", 14, NAVY));
        form.addView(templateSpinner);
        templateSpinner.setContentDescription("Report style");
        TextView presetDescription = text("", 13, MUTED);
        form.addView(presetDescription);
        EditText from = field(form,
                "From date (optional, e.g. 2026-12-01)", "", false);
        EditText to = field(form,
                "To date (optional, e.g. 2026-12-31)", "", false);
        EditText tag = field(form,
                "Only captures with this tag (optional, e.g. after)",
                "", false);
        CheckBox checklist = checkBox(form, "Include checklist", true);
        CheckBox pairs = checkBox(form, "Include before/after pairs", true);
        CheckBox transcripts = checkBox(form,
                "Include voice notes & transcripts", true);
        CheckBox forms = checkBox(form, "Include forms", true);
        CheckBox signoff = checkBox(form, "Include sign-off", true);
        CheckBox comments = checkBox(form, "Include comments", true);
        CheckBox activity = checkBox(form,
                "Include activity (not in client update)", true);
        android.widget.AdapterView.OnItemSelectedListener presetPick =
                new android.widget.AdapterView.OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(
                            android.widget.AdapterView<?> parent,
                            View view, int position, long id) {
                        JSONObject preset = PdfReports.reportPreset(
                                templateValues[position]);
                        if (preset == null) return;
                        presetDescription.setText(
                                preset.optString("description"));
                        JSONObject o = preset.optJSONObject("options");
                        if (o == null) return;
                        checklist.setChecked(o.optBoolean(
                                "include_checklist", true));
                        pairs.setChecked(o.optBoolean(
                                "include_pairs", true));
                        transcripts.setChecked(o.optBoolean(
                                "include_transcripts", true));
                        forms.setChecked(o.optBoolean(
                                "include_forms", true));
                        signoff.setChecked(o.optBoolean(
                                "include_signoff", true));
                        comments.setChecked(o.optBoolean(
                                "include_comments", true));
                        activity.setChecked(o.optBoolean(
                                "include_activity", true));
                    }

                    @Override
                    public void onNothingSelected(
                            android.widget.AdapterView<?> parent) {}
                };
        templateSpinner.setOnItemSelectedListener(presetPick);
        presetPick.onItemSelected(null, null,
                templateSpinner.getSelectedItemPosition(), 0);
        form.addView(text("HTML reports need the capture files "
                + "alongside them for photos to show — PDF does not.",
                13, MUTED));
        if (!ServerSettings.load(this).isConfigured()) {
            form.addView(text("No server is set up yet: the Upload "
                    + "buttons below only queue the report on this "
                    + "phone until you connect one (More > Server "
                    + "settings). Sharing works without a server.",
                    13, MUTED));
        }
        final AlertDialog[] dialogRef = new AlertDialog[1];
        form.addView(primaryButton("Share PDF report", v -> {
            JSONObject options = collectReportOptions(templateSpinner,
                    templateValues, from, to, tag, checklist, pairs,
                    transcripts, forms, signoff, comments, activity, false);
            if (options == null) return;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            generateReport(projectId, options, true, false);
        }));
        form.addView(button("Share HTML report (needs capture files)", v -> {
            JSONObject options = collectReportOptions(templateSpinner,
                    templateValues, from, to, tag, checklist, pairs,
                    transcripts, forms, signoff, comments, activity, true);
            if (options == null) return;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            generateReport(projectId, options, false, false);
        }));
        form.addView(button("⬆ Upload PDF to my server", v -> {
            JSONObject options = collectReportOptions(templateSpinner,
                    templateValues, from, to, tag, checklist, pairs,
                    transcripts, forms, signoff, comments, activity, false);
            if (options == null) return;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            generateReport(projectId, options, true, true);
        }));
        form.addView(button("⬆ Upload HTML to my server", v -> {
            JSONObject options = collectReportOptions(templateSpinner,
                    templateValues, from, to, tag, checklist, pairs,
                    transcripts, forms, signoff, comments, activity, true);
            if (options == null) return;
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            generateReport(projectId, options, false, true);
        }));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        dialogRef[0] = new AlertDialog.Builder(this)
                .setTitle("Create a report")
                .setView(scroll)
                .setNegativeButton("Cancel", null)
                .create();
        trackDialog(dialogRef[0]);
        dialogRef[0].show();
    }

    private CheckBox checkBox(LinearLayout form, String label, boolean checked) {
        CheckBox box = new CheckBox(this);
        box.setText(label);
        box.setTextColor(TEXT);
        box.setMinHeight(dp(48));
        box.setChecked(checked);
        form.addView(box);
        return box;
    }

    /** Report options JSON for the core; null + toast on a bad date. */
    private JSONObject collectReportOptions(Spinner templateSpinner,
            String[] templateValues, EditText from, EditText to, EditText tag,
            CheckBox checklist, CheckBox pairs, CheckBox transcripts,
            CheckBox forms, CheckBox signoff, CheckBox comments,
            CheckBox activity, boolean embedLogo) {
        try {
            JSONObject options = new JSONObject();
            PdfReports.applyPreset(options,
                    templateValues[templateSpinner
                            .getSelectedItemPosition()]);
            String fromText = from.getText().toString().trim();
            String toText = to.getText().toString().trim();
            // Dates are the user's local days, not UTC days.
            java.time.ZoneId zone = java.time.ZoneId.systemDefault();
            Long fromAt = null;
            Long toAt = null;
            if (!fromText.isEmpty()) {
                fromAt = java.time.LocalDate.parse(fromText)
                        .atStartOfDay(zone).toEpochSecond();
                options.put("from_at", fromAt);
            }
            if (!toText.isEmpty()) {
                toAt = java.time.LocalDate.parse(toText)
                        .atTime(23, 59, 59).atZone(zone)
                        .toEpochSecond();
                options.put("to_at", toAt);
            }
            if (fromAt != null && toAt != null && fromAt > toAt) {
                toast("From date is after To date — swap them or "
                        + "clear one.");
                return null;
            }
            options.put("tag", tag.getText().toString().trim());
            options.put("include_checklist", checklist.isChecked());
            options.put("include_pairs", pairs.isChecked());
            options.put("include_transcripts", transcripts.isChecked());
            options.put("include_forms", forms.isChecked());
            options.put("include_signoff", signoff.isChecked());
            options.put("include_comments", comments.isChecked());
            options.put("include_activity", activity.isChecked());
            options.put("branding", BrandingSettings.load(this)
                    .toJson(this, embedLogo));
            return options;
        } catch (Exception e) {
            toast("Dates must look like 2026-12-01 (year-month-day), "
                    + "or leave them blank for all dates.");
            return null;
        }
    }

    private void generateReport(String projectId, JSONObject options,
                                boolean pdf, boolean upload) {
        if (!requireWrite(upload ? "upload reports" : "share reports")) {
            return;
        }
        JSONObject project = loadProject(projectId);
        if (project == null) return;
        AlertDialog progress = trackDialog(Ui.progressDialog(this,
                "Building your report",
                "Making the " + (pdf ? "PDF" : "HTML")
                        + " report — large projects can take a "
                        + "little while. Press Back to cancel."));
        java.util.concurrent.atomic.AtomicBoolean reportCancel =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        progress.setCancelable(true);
        progress.setCanceledOnTouchOutside(false);
        progress.setOnCancelListener(d -> reportCancel.set(true));
        new Thread(() -> {
            try {
                File file;
                if (pdf) {
                    file = PdfReports.writeProjectPdf(this, project,
                            options, null, reportCancel);
                } else {
                    String html = Native.reportHtmlOptions(
                            project.toString(), options.toString());
                    ShareManager.requireHtml(html, "HTML report");
                    file = new File(ProjectStore.projectDir(this, projectId),
                            "report.html");
                    ProjectStore.writeText(file, html);
                }
                if (reportCancel.get()) {
                    // Back was pressed: do not log, webhook, share
                    // or queue a report the user cancelled (the
                    // HTML path had no cancel check at all).
                    runOnUiThread(() -> {
                        progress.dismiss();
                        if (!isFinishing() && !isDestroyed()) {
                            toast("Report cancelled.");
                        }
                    });
                    return;
                }
                String fileName = file.getName();
                ActivityLog.log(this, projectId, "share",
                        (pdf ? "PDF" : "HTML") + " report generated"
                                + (upload ? " and queued for upload"
                                          : " and shared"), "");
                Integrations.fireWebhook(this,
                        Integrations.EVENT_REPORT_GENERATED,
                        projectId, project.optString("name"),
                        (pdf ? "PDF" : "HTML") + " report generated"
                                + (upload ? " and queued for upload"
                                          : " and shared"),
                        fileName);
                runOnUiThread(() -> {
                    progress.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    if (upload) {
                        UploadQueue.enqueueFile(this, projectId, fileName);
                        UploadQueue.process(this, true);
                        toast(ServerSettings.load(this).isConfigured()
                                ? "Queued for upload to your server: " + fileName
                                : "Queued: " + fileName
                                        + ". Configure your server in "
                                        + "Server settings to send it.");
                        if (projectId.equals(openProjectId)) {
                            showProject(projectId);
                        }
                    } else {
                        Uri uri = ProofProvider.uriFor(projectId, fileName);
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType(pdf ? "application/pdf" : "text/html");
                        send.putExtra(Intent.EXTRA_STREAM, uri);
                        send.putExtra(Intent.EXTRA_SUBJECT,
                                project.optString("name") + " — SiteCam report");
                        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        AppLock.beginExternalActivity();
                        try {
                            startActivity(Intent.createChooser(
                                    send, "Share report"));
                        } catch (Exception e) {
                            toast("No app found to share the report "
                                    + "with. It is saved as "
                                    + fileName + " in the project.");
                        }
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    progress.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        toast(reportCancel.get()
                                ? "Report cancelled — nothing was "
                                        + "changed."
                                : "Could not build the report: "
                                + e.getMessage()
                                + " — try again, or pick fewer "
                                + "captures with the date/tag options.");
                    }
                });
            }
        }).start();
    }

    // ---------- crew, sync & share (0.5.0) ----------

    private void syncNow(String projectId) {
        if (!requireWrite("sync")) return;
        AlertDialog progress = trackDialog(Ui.progressDialog(this,
                "Syncing with your server",
                "Swapping changes with your server…"));
        // Sync cannot be cancelled mid-flight; a dismissable
        // spinner just made the result dialog pop up later.
        progress.setCancelable(false);
        progress.setCanceledOnTouchOutside(false);
        new Thread(() -> {
            SyncEngine.Result result = SyncEngine.syncProject(this, projectId);
            runOnUiThread(() -> {
                progress.dismiss();
                if (isFinishing() || isDestroyed()) return;
                trackDialog(new AlertDialog.Builder(this)
                        .setTitle(result.conflict
                                ? "Sync conflict — copy preserved"
                                : result.ok ? "Sync finished"
                                : "Sync didn't finish")
                        .setMessage(result.message)
                        .setPositiveButton("OK", null)
                        .create()).show();
                // Deferred until OK: rebuilding under the result
                // dialog lost scroll and fought the modal.
                if (projectId.equals(openProjectId)) {
                    keepScroll = true;
                    refreshCurrent();
                }
            });
        }).start();
    }

    private void discoverShared() {
        if (!requireWrite("download shared projects")) return;
        AlertDialog progress = trackDialog(Ui.progressDialog(this,
                "Looking for shared projects",
                "Checking your server for projects shared with you…"));
        progress.setCancelable(false);
        progress.setCanceledOnTouchOutside(false);
        new Thread(() -> {
            SyncEngine.Result result = SyncEngine.discoverAndImport(this);
            runOnUiThread(() -> {
                progress.dismiss();
                if (isFinishing() || isDestroyed()) return;
                trackDialog(new AlertDialog.Builder(this)
                        .setTitle("Shared projects")
                        .setMessage(result.message)
                        .setPositiveButton("OK", null)
                        .create()).show();
                if (screen != 1) refreshCurrent();
            });
        }).start();
    }

    private interface LinkWork {
        String run() throws Exception;
    }

    private void shareLinkAsync(String title, LinkWork work) {
        if (!requireWrite("share links")) return;
        AlertDialog progress = trackDialog(Ui.progressDialog(this,
                "Creating your share link",
                "Uploading to your server…"));
        progress.setCancelable(false);
        progress.setCanceledOnTouchOutside(false);
        new Thread(() -> {
            try {
                String link = work.run();
                runOnUiThread(() -> {
                    progress.dismiss();
                    if (isFinishing() || isDestroyed()) return;
                    trackDialog(new AlertDialog.Builder(this)
                            .setTitle(title)
                            .setMessage(link + "\n\n"
                                    + ShareManager.HONESTY)
                            .setPositiveButton("Share link", (d, w) -> {
                                AppLock.beginExternalActivity();
                                try {
                                    startActivity(ShareManager
                                            .shareIntent(title, link));
                                } catch (Exception e) {
                                    toast("No app found to share "
                                            + "the link with.");
                                }
                            })
                            .setNegativeButton("Close", null)
                            .create()).show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    progress.dismiss();
                    if (!isFinishing() && !isDestroyed()) {
                        toast("Could not create the link: "
                                + e.getMessage());
                    }
                });
            }
        }).start();
    }

    private void shareDialog(String projectId) {
        if (!requireWrite("share links")) return;
        JSONObject project = loadProject(projectId);
        String name = project == null ? "Project"
                : project.optString("name");
        // Custom view: setMessage()+setItems() hid the honesty
        // text, and "no report yet" was a dead-end toast.
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(8), dp(8), dp(8), dp(8));
        form.addView(text(ShareManager.HONESTY, 13, MUTED));
        boolean serverReady = ServerSettings.load(this).isConfigured();
        if (!serverReady) {
            form.addView(text("No server is set up yet — these "
                    + "links need your server. Connect one first "
                    + "(More > Server settings), or share a report "
                    + "file from Create a report.", 13, MUTED));
        }
        final AlertDialog[] dialogRef = new AlertDialog[1];
        java.util.function.Consumer<Runnable> pick = action -> {
            if (dialogRef[0] != null) dialogRef[0].dismiss();
            action.run();
        };
        form.addView(button(
                "Client update page — upload & share link",
                v -> pick.accept(() -> shareLinkAsync(
                        name + " — client update",
                        () -> ShareManager.clientUpdateLink(
                                this, projectId)))));
        form.addView(button(
                "Project folder on my server — share link",
                v -> pick.accept(() -> shareLinkAsync(
                        name + " — project folder",
                        () -> ShareManager.projectLink(
                                this, projectId)))));
        boolean hasPdf = reportFileExists(projectId, "report.pdf");
        form.addView(button(hasPdf
                        ? "Latest PDF report — upload & share link"
                        : "PDF report — create one first…",
                v -> pick.accept(() -> {
                    if (hasPdf) {
                        shareLinkAsync(name + " — PDF report",
                                () -> ShareManager.reportLink(
                                        this, projectId,
                                        "report.pdf"));
                    } else {
                        reportOptionsDialog(projectId);
                    }
                })));
        boolean hasHtml = reportFileExists(projectId, "report.html");
        form.addView(button(hasHtml
                        ? "Latest HTML report — upload & share link"
                        : "HTML report — create one first…",
                v -> pick.accept(() -> {
                    if (hasHtml) {
                        shareLinkAsync(name + " — HTML report",
                                () -> ShareManager.reportLink(
                                        this, projectId,
                                        "report.html"));
                    } else {
                        reportOptionsDialog(projectId);
                    }
                })));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        dialogRef[0] = new AlertDialog.Builder(this)
                .setTitle("Client update & share links")
                .setView(scroll)
                .setNegativeButton("Cancel", null)
                .create();
        trackDialog(dialogRef[0]).show();
    }

    private boolean reportFileExists(String projectId, String fileName) {
        File file = ProjectStore.childFile(ProjectStore.projectDir(this, projectId), fileName);
        return file.isFile() && file.length() > 0;
    }
}
