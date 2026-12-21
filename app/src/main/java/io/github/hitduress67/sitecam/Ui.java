package io.github.hitduress67.sitecam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * Shared light design system for the programmatic-UI activities.
 *
 * Clean, job-site-readable conventions: pale grey page, white cards,
 * slate text, one blue for primary actions and selection, amber only
 * as a secondary highlight. 8dp spacing rhythm, 12-16dp corners and
 * touch targets of at least 48dp throughout.
 */
final class Ui {
    static final int BG = Color.rgb(0xF7, 0xF8, 0xFA);
    static final int CARD = Color.WHITE;
    static final int TEXT = Color.rgb(0x1D, 0x26, 0x2B);
    static final int MUTED = Color.rgb(0x66, 0x70, 0x7A);
    static final int ACCENT = Color.rgb(0x09, 0x67, 0xD2);
    static final int AMBER = Color.rgb(0xF5, 0x9E, 0x0B);
    /** Dark amber for text/icons on pale backgrounds (AMBER itself
     *  is only ~2.2:1 on white — decoration, never wording). */
    static final int AMBER_TEXT = Color.rgb(0x92, 0x40, 0x0E);
    static final int DIVIDER = Color.rgb(0xE6, 0xE8, 0xEB);
    static final int NAVY = Color.rgb(0x0F, 0x2A, 0x43);
    /** Pale blue wash behind icons, chips and selected states. */
    static final int ACCENT_SOFT = Color.rgb(0xE8, 0xF1, 0xFC);
    static final int AMBER_SOFT = Color.rgb(0xFE, 0xF3, 0xC7);
    static final int DESTRUCTIVE = Color.rgb(0xB3, 0x26, 0x1E);
    static final int DESTRUCTIVE_SOFT = Color.rgb(0xFD, 0xEC, 0xEA);
    /** Readable on the disabled grey (~4:1); the old #9AA3AD was
     *  ~2.2:1, illegible in sunlight even for a disabled label. */
    static final int DISABLED_TEXT = Color.rgb(0x6B, 0x76, 0x83);

    private Ui() {}

    static int dp(Activity a, int value) {
        return Math.round(value * a.getResources().getDisplayMetrics().density);
    }

    // ---------- backgrounds ----------

    /** Rounded rectangle, optionally stroked. Radius/stroke in dp. */
    static GradientDrawable rounded(Activity a, int fill, int radiusDp,
                                    int strokeColor, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(dp(a, radiusDp));
        if (strokeDp > 0) d.setStroke(dp(a, strokeDp), strokeColor);
        return d;
    }

    /** Rounded rectangle with no stroke. Radius in dp. */
    static GradientDrawable rounded(Activity a, int fill, int radiusDp) {
        return rounded(a, fill, radiusDp, Color.TRANSPARENT, 0);
    }

    /** Circle (or pill, if the view is wider than tall) background. */
    static GradientDrawable oval(int fill, int strokeColor, int strokePx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fill);
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    /** Pressed-state ripple clipped to a rounded shape. */
    static Drawable ripple(Activity a, int fill, int radiusDp,
                           int strokeColor, int strokeDp) {
        GradientDrawable content = rounded(a, fill, radiusDp, strokeColor, strokeDp);
        GradientDrawable mask = rounded(a, Color.WHITE, radiusDp);
        int rippleColour = fill == ACCENT
                ? Color.argb(70, 0xFF, 0xFF, 0xFF)
                : fill == DESTRUCTIVE_SOFT
                        ? Color.argb(45, 0xB3, 0x26, 0x1E)
                        : Color.argb(45, 0x09, 0x67, 0xD2);
        return new RippleDrawable(ColorStateList.valueOf(rippleColour),
                content, mask);
    }

    // ---------- text ----------

    static TextView text(Activity a, String s, float sp, int color) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(0f, 1.15f);
        t.setPadding(0, dp(a, 3), 0, dp(a, 3));
        return t;
    }

    /** Bold navy heading for a group of rows/cards on a screen. */
    static TextView sectionTitle(Activity a, String s) {
        TextView t = text(a, s, 18, NAVY);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        t.setPadding(0, dp(a, 16), 0, dp(a, 8));
        asHeading(t);
        return t;
    }

    /** TalkBack heading navigation (swipe by headings) needs the
     *  heading flag; a big bold TextView alone is not a heading. */
    static void asHeading(View v) {
        if (Build.VERSION.SDK_INT < 28) return;
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host,
                    AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setHeading(true);
            }
        });
    }

    /** A clickable TextView/LinearLayout must announce as a button,
     *  not as plain text that happens to react to taps. */
    static void asButton(View v) {
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host,
                    AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Button");
            }
        });
    }

    /** Bold navy label above a field/spinner. Hidden from TalkBack:
     *  the control itself carries the same name. */
    static TextView formLabel(Activity a, String s) {
        TextView label = text(a, s, 14, NAVY);
        label.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        label.setPadding(0, dp(a, 8), 0, 0);
        label.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return label;
    }

    // ---------- buttons ----------

    /** Secondary action: white rounded card button, slate text. */
    static Button button(Activity a, String label, View.OnClickListener onClick) {
        Button b = baseButton(a, label, onClick);
        b.setTextColor(TEXT);
        b.setBackground(ripple(a, CARD, 12, DIVIDER, 1));
        b.setElevation(dp(a, 1));
        return b;
    }

    /** Destructive action: pale red, dark-red bold text. */
    static Button destructiveButton(Activity a, String label,
                                    View.OnClickListener onClick) {
        Button b = baseButton(a, label, onClick);
        b.setTextColor(DESTRUCTIVE);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setBackground(ripple(a, DESTRUCTIVE_SOFT, 12, DESTRUCTIVE, 1));
        return b;
    }

    /** Enable/disable with a visible disabled style, not just alpha. */
    static void setButtonEnabled(Activity a, Button b, boolean enabled,
                                 boolean primary) {
        b.setEnabled(enabled);
        // No alpha fade on top of the grey style: it washed the
        // label out to ~2:1. Grey fill + muted text says disabled.
        b.setAlpha(1f);
        if (!enabled) {
            b.setTextColor(DISABLED_TEXT);
            b.setBackground(rounded(a, Color.rgb(0xEE, 0xF0, 0xF2), 12,
                    DIVIDER, 1));
        } else if (primary) {
            b.setTextColor(Color.WHITE);
            b.setBackground(ripple(a, ACCENT, 12, Color.TRANSPARENT, 0));
        } else {
            b.setTextColor(TEXT);
            b.setBackground(ripple(a, CARD, 12, DIVIDER, 1));
        }
    }

    /** Primary action: solid blue, white bold text. One per screen. */
    static Button primaryButton(Activity a, String label,
                                View.OnClickListener onClick) {
        Button b = baseButton(a, label, onClick);
        b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setBackground(ripple(a, ACCENT, 12, Color.TRANSPARENT, 0));
        b.setElevation(dp(a, 2));
        return b;
    }

    private static Button baseButton(Activity a, String label,
                                     View.OnClickListener onClick) {
        Button b = new Button(a);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinHeight(dp(a, 52));
        b.setMinimumHeight(dp(a, 52));
        b.setPadding(dp(a, 16), dp(a, 8), dp(a, 16), dp(a, 8));
        b.setContentDescription(label);
        b.setOnClickListener(onClick);
        if (onClick == null) {
            // A button with no action must look and behave disabled.
            b.setEnabled(false);
            b.setTextColor(DISABLED_TEXT);
            b.setBackground(rounded(a, Color.rgb(0xEE, 0xF0, 0xF2), 12,
                    DIVIDER, 1));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(a, 4), 0, dp(a, 4));
        b.setLayoutParams(lp);
        return b;
    }

    // ---------- containers / rows ----------

    /** White rounded card, 16dp padding; add children to it. */
    static LinearLayout card(Activity a) {
        LinearLayout card = new LinearLayout(a);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(a, CARD, 16, DIVIDER, 1));
        card.setElevation(dp(a, 1));
        card.setPadding(dp(a, 16), dp(a, 12), dp(a, 16), dp(a, 12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(a, 4), 0, dp(a, 4));
        card.setLayoutParams(lp);
        return card;
    }

    /** Small pill label; blue when selected, pale otherwise. */
    static TextView chip(Activity a, String label) {
        return chip(a, label, false, null);
    }

    static TextView chip(Activity a, String label, boolean selected) {
        return chip(a, label, selected, null);
    }

    static TextView chip(Activity a, String label, boolean selected,
                         View.OnClickListener onClick) {
        TextView t = new TextView(a);
        t.setText(label);
        t.setTextSize(14);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setTextColor(selected ? Color.WHITE : NAVY);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(a, 48));
        t.setMinWidth(dp(a, 48));
        t.setPadding(dp(a, 14), dp(a, 8), dp(a, 14), dp(a, 8));
        t.setBackground(selected
                ? ripple(a, ACCENT, 20, Color.TRANSPARENT, 0)
                : ripple(a, ACCENT_SOFT, 20, Color.TRANSPARENT, 0));
        t.setContentDescription(label + (selected ? " (selected)" : ""));
        if (onClick != null) {
            t.setClickable(true);
            t.setFocusable(true);
            asButton(t);
            t.setOnClickListener(onClick);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(a, 4), dp(a, 8), dp(a, 4));
        t.setLayoutParams(lp);
        return t;
    }

    /**
     * Tappable white row: icon in a pale circle, bold label, muted
     * subtitle (nullable) and a chevron. At least 64dp tall.
     */
    static LinearLayout listRow(Activity a, String icon, String label,
                                String subtitle,
                                View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        // Non-clickable rows get no ripple and (below) no chevron:
        // nothing should suggest a tap that does nothing.
        row.setBackground(onClick != null
                ? ripple(a, CARD, 16, DIVIDER, 1)
                : rounded(a, CARD, 16, DIVIDER, 1));
        row.setElevation(dp(a, 1));
        row.setMinimumHeight(dp(a, 64));
        row.setPadding(dp(a, 12), dp(a, 8), dp(a, 12), dp(a, 8));
        row.setContentDescription(subtitle == null || subtitle.isEmpty()
                ? label : label + ". " + subtitle);
        if (onClick != null) {
            row.setClickable(true);
            row.setFocusable(true);
            asButton(row);
            row.setOnClickListener(onClick);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(a, 4), 0, dp(a, 4));
        row.setLayoutParams(lp);

        TextView iconView = new TextView(a);
        iconView.setText(icon == null ? "" : icon);
        iconView.setTextSize(20);
        iconView.setTextColor(NAVY);
        iconView.setGravity(Gravity.CENTER);
        iconView.setBackground(oval(ACCENT_SOFT, Color.TRANSPARENT, 0));
        iconView.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                dp(a, 44), dp(a, 44));
        iconLp.setMargins(0, 0, dp(a, 12), 0);
        iconView.setLayoutParams(iconLp);
        row.addView(iconView);

        LinearLayout texts = new LinearLayout(a);
        texts.setOrientation(LinearLayout.VERTICAL);
        // The row's content description already says label +
        // subtitle; without this TalkBack reads them twice.
        texts.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        TextView labelView = text(a, label, 16, TEXT);
        labelView.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        labelView.setPadding(0, 0, 0, 0);
        texts.addView(labelView);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = text(a, subtitle, 14, MUTED);
            sub.setPadding(0, dp(a, 2), 0, 0);
            texts.addView(sub);
        }
        row.addView(texts, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (onClick != null) {
            TextView chevron = new TextView(a);
            chevron.setText("›");
            chevron.setTextSize(24);
            chevron.setTextColor(MUTED);
            chevron.setGravity(Gravity.CENTER);
            chevron.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            chevron.setLayoutParams(new LinearLayout.LayoutParams(
                    dp(a, 32), LinearLayout.LayoutParams.WRAP_CONTENT));
            row.addView(chevron);
        }
        return row;
    }

    /** Hairline separator in the divider colour. */
    static View divider(Activity a) {
        View v = new View(a);
        v.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(a, 1)));
        lp.setMargins(0, dp(a, 8), 0, dp(a, 8));
        v.setLayoutParams(lp);
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return v;
    }

    // ---------- input ----------

    static EditText field(Activity a, LinearLayout form, String hint, String value) {
        // A visible label above the field: a hint alone disappears
        // as soon as the user types, leaving the field unlabelled.
        if (hint != null && !hint.isEmpty()) {
            form.addView(formLabel(a, hint));
        }
        EditText input = new EditText(a);
        // No hint inside the box: it duplicated the label above
        // word for word. Callers that want an example inside the
        // empty field set their own hint after this returns.
        input.setHint(null);
        input.setText(value == null ? "" : value);
        input.setTextSize(16);
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setBackground(rounded(a, CARD, 12, DIVIDER, 1));
        input.setMinHeight(dp(a, 56));
        input.setPadding(dp(a, 14), dp(a, 10), dp(a, 14), dp(a, 10));
        input.setContentDescription(hint);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(a, 4), 0, dp(a, 4));
        input.setLayoutParams(lp);
        form.addView(input);
        return input;
    }

    // ---------- page scaffolding ----------

    /** Standard page padding in dp (never raw pixels, which shrink
     *  to almost nothing on dense screens and balloon on sparse
     *  ones): 16dp sides/top like the project list, extra at the
     *  bottom so the last control clears the system bar. */
    static void pagePadding(Activity a, LinearLayout root) {
        root.setPadding(dp(a, 16), dp(a, 16), dp(a, 16), dp(a, 32));
    }

    /**
     * Screen header: a 48dp "← Back" affordance at the TOP (where
     * people look for it — a Back button only at the end of a long
     * scrolling list is effectively hidden) beside the title.
     */
    static void screenHeader(Activity a, LinearLayout root, String title,
                             View.OnClickListener onBack) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text(a, "←", 24, ACCENT);
        back.setGravity(Gravity.CENTER);
        back.setMinWidth(dp(a, 48));
        back.setMinHeight(dp(a, 48));
        back.setContentDescription("Back");
        back.setClickable(true);
        back.setFocusable(true);
        asButton(back);
        back.setBackground(ripple(a, ACCENT_SOFT, 24,
                Color.TRANSPARENT, 0));
        back.setOnClickListener(onBack);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                dp(a, 48), dp(a, 48));
        backLp.setMargins(0, 0, dp(a, 12), 0);
        row.addView(back, backLp);
        TextView heading = text(a, title, 26, NAVY);
        heading.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.BOLD));
        asHeading(heading);
        row.addView(heading, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, 0, 0, dp(a, 8));
        root.addView(row, rowLp);
    }

    /** Muted explainer line under a heading or control. */
    static TextView hint(Activity a, String s) {
        return text(a, s, 14, MUTED);
    }

    /**
     * Empty state with one clear next action: glyph, heading,
     * plain-English body and (when actionLabel is non-null) the
     * primary button that fixes the emptiness. An empty screen
     * must never be a dead end.
     */
    static LinearLayout emptyState(Activity a, String glyph,
                                   String heading, String body,
                                   String actionLabel,
                                   View.OnClickListener onAction) {
        LinearLayout empty = card(a);
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.setPadding(dp(a, 24), dp(a, 32), dp(a, 24), dp(a, 32));
        if (glyph != null && !glyph.isEmpty()) {
            TextView g = text(a, glyph, 40, MUTED);
            g.setGravity(Gravity.CENTER);
            g.setImportantForAccessibility(
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            empty.addView(g);
        }
        TextView h = text(a, heading, 18, TEXT);
        h.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        h.setGravity(Gravity.CENTER);
        asHeading(h);
        empty.addView(h);
        TextView b = text(a, body, 14, MUTED);
        b.setGravity(Gravity.CENTER);
        empty.addView(b);
        if (actionLabel != null && onAction != null) {
            Button action = primaryButton(a, actionLabel, onAction);
            LinearLayout.LayoutParams lp =
                    (LinearLayout.LayoutParams) action.getLayoutParams();
            lp.setMargins(0, dp(a, 12), 0, 0);
            empty.addView(action);
        }
        return empty;
    }

    /**
     * Loading state in the same card language as emptyState: a
     * spinner plus what is being loaded, announced politely.
     * Plain "Loading…" text gave no sign anything was happening.
     */
    static LinearLayout loadingState(Activity a, String message) {
        LinearLayout card = card(a);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(a, 16), dp(a, 16), dp(a, 16), dp(a, 16));
        card.setAccessibilityLiveRegion(
                View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ProgressBar spinner = new ProgressBar(a);
        spinner.setIndeterminate(true);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        spinner.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(
                dp(a, 32), dp(a, 32));
        spinLp.setMargins(0, 0, dp(a, 12), 0);
        card.addView(spinner, spinLp);
        card.addView(text(a, message, 15, MUTED),
                new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return card;
    }

    /**
     * Indeterminate progress for work that takes seconds (sync,
     * share-link upload, report building, backup): a toast that
     * vanishes leaves the user guessing and tapping again. The
     * dialog can be dismissed with Back — the work carries on and
     * its result dialog still appears — so it never traps anyone.
     * Caller dismisses it when the work finishes.
     */
    static AlertDialog progressDialog(Activity a, String title,
                                      String message) {
        LinearLayout form = new LinearLayout(a);
        form.setOrientation(LinearLayout.HORIZONTAL);
        form.setGravity(Gravity.CENTER_VERTICAL);
        form.setPadding(dp(a, 24), dp(a, 20), dp(a, 24), dp(a, 20));
        ProgressBar spinner = new ProgressBar(a);
        spinner.setIndeterminate(true);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        // Title + message already say what is happening.
        spinner.setImportantForAccessibility(
                View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams spinLp = new LinearLayout.LayoutParams(
                dp(a, 40), dp(a, 40));
        spinLp.setMargins(0, 0, dp(a, 16), 0);
        form.addView(spinner, spinLp);
        TextView label = text(a, message, 15, TEXT);
        form.addView(label, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        AlertDialog dialog = new AlertDialog.Builder(a)
                .setTitle(title)
                .setView(form)
                .create();
        dialog.show();
        return dialog;
    }
}
